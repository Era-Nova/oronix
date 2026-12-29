package today.honkai.oronix.portal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;

/**
 * Per-instance Android notification manager serving both {@code org.freedesktop.Notifications}
 * (Desktop Notifications Spec 1.2) and {@code org.freedesktop.portal.Notification} v1.
 *
 * Handles notification replacement, bounded expiry timers, action buttons, click/dismiss callbacks
 * secured with a per-session 128-bit nonce, and flood rate-limiting.
 */
final class PortalNotification {
    private static final String TAG = "Oronix";
    static final String CHANNEL_DESKTOP_NORMAL = "oronix_desktop_notif";
    static final String CHANNEL_DESKTOP_URGENT = "oronix_desktop_notif_urgent";

    private static final String SERVER_NAME = "Oronix";
    private static final String SERVER_VENDOR = "Era-Nova";
    private static final String SERVER_VERSION = "1.0";
    private static final String SPEC_VERSION = "1.2";
    private static final List<String> CAPABILITIES = Collections.unmodifiableList(
        Arrays.asList("body", "body-markup", "actions", "persistence"));

    private static final int PENDING_REQ_BASE = 40000;
    private static final int PENDING_REQ_STRIDE = 8;
    private static final long RATE_LOG_COOLDOWN_MS = 10_000L;
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<String, PortalNotification> INSTANCES = new ConcurrentHashMap<>();
    private static final AtomicLong ENTRY_SEQ = new AtomicLong(1L);
    private static final AtomicInteger SLOT_SEQ = new AtomicInteger(0);

    private static final class ActiveEntry {
        final long entryId;
        final boolean isPortal;
        final int fdoId;
        final String sender;
        final String portalId;
        final String portalKey;
        final int slot;
        final int androidNotifId;

        int generation;
        String title = "";
        String body = "";
        int urgency = PortalNotificationLogic.URGENCY_NORMAL;
        boolean isTransient;
        boolean resident;
        String category;
        boolean hasDefaultAction;
        List<PortalNotificationLogic.ActionItem> fdoButtons = Collections.emptyList();
        String portalDefaultAction;
        DbusCodec.Variant portalDefaultTarget;
        List<PortalNotificationLogic.PortalButton> portalButtons = Collections.emptyList();
        Runnable expiryTask;

        ActiveEntry(long entryId, boolean isPortal, int fdoId, String sender,
                    String portalId, String portalKey, int slot, int androidNotifId) {
            this.entryId = entryId;
            this.isPortal = isPortal;
            this.fdoId = fdoId;
            this.sender = sender;
            this.portalId = portalId;
            this.portalKey = portalKey;
            this.slot = slot;
            this.androidNotifId = androidNotifId;
        }
    }

    private static final class PostSnapshot {
        final long entryId;
        final int generation;
        final int slot;
        final int androidNotifId;
        final String title;
        final String body;
        final int urgency;
        final boolean resident;
        final boolean isReplacement;
        final String category;
        final List<String> buttonLabels;

        PostSnapshot(ActiveEntry e, boolean isReplacement, List<String> buttonLabels) {
            this.entryId = e.entryId;
            this.generation = e.generation;
            this.slot = e.slot;
            this.androidNotifId = e.androidNotifId;
            this.title = e.title;
            this.body = e.body;
            this.urgency = e.urgency;
            this.resident = e.resident;
            this.isReplacement = isReplacement;
            this.category = e.category;
            this.buttonLabels = buttonLabels;
        }
    }

    private final PortalDbusSession dbus;
    private final String notifTag;
    private final String callbackNonce;
    private final byte[] callbackNonceBytes;
    private final PortalNotificationLogic.TokenBucket rateLimiter = new PortalNotificationLogic.TokenBucket();
    private final Object lock = new Object();
    private final LinkedHashMap<Long, ActiveEntry> entriesById = new LinkedHashMap<>();
    private final HashMap<Integer, ActiveEntry> fdoById = new HashMap<>();
    private final HashMap<String, ActiveEntry> portalByKey = new HashMap<>();
    private final ExecutorService signalExec;

    private int nextFdoId = 1;
    private long lastRateLogMs = Long.MIN_VALUE;
    private volatile boolean closed;
    private volatile boolean channelsEnsured;

    PortalNotification(PortalDbusSession dbus) {
        this.dbus = dbus;
        this.notifTag = "oronix_desktop:" + dbus.instanceId;
        this.callbackNonce = generateNonceHex();
        this.callbackNonceBytes = this.callbackNonce.getBytes(StandardCharsets.UTF_8);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
            0, 1, 15L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "PortalNotifSig-" + dbus.instanceId);
                t.setDaemon(true);
                return t;
            });
        this.signalExec = exec;
        INSTANCES.put(dbus.instanceId, this);
    }

    static PortalNotification findInstance(String instanceId) {
        return instanceId != null ? INSTANCES.get(instanceId) : null;
    }

    static void refreshNotificationChannels(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_DESKTOP_NORMAL, I18n.t(S.portal_desktop_notif_channel),
                NotificationManager.IMPORTANCE_DEFAULT));
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_DESKTOP_URGENT, I18n.t(S.portal_desktop_notif_urgent_channel),
                NotificationManager.IMPORTANCE_HIGH));
        } catch (Throwable ignored) {}
    }

    private static String generateNonceHex() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        char[] out = new char[raw.length * 2];
        for (int i = 0; i < raw.length; i++) {
            int b = raw[i] & 0xff;
            out[i * 2] = HEX_LOWER[b >>> 4];
            out[i * 2 + 1] = HEX_LOWER[b & 0xf];
        }
        return new String(out);
    }

    boolean verifyNonce(String candidate) {
        if (candidate == null || closed) return false;
        return MessageDigest.isEqual(callbackNonceBytes, candidate.getBytes(StandardCharsets.UTF_8));
    }

    /* ======================== FDO org.freedesktop.Notifications ======================== */

    void handleFdoCall(DbusCodec.Message m, String member) throws IOException {
        if ("GetCapabilities".equals(member)) {
            DbusCodec.Writer w = new DbusCodec.Writer(64);
            w.writeStringArray(CAPABILITIES);
            dbus.sendReply(m, "as", w.toByteArray());
            return;
        }
        if ("GetServerInformation".equals(member)) {
            DbusCodec.Writer w = new DbusCodec.Writer(64);
            w.writeString(SERVER_NAME);
            w.writeString(SERVER_VENDOR);
            w.writeString(SERVER_VERSION);
            w.writeString(SPEC_VERSION);
            dbus.sendReply(m, "ssss", w.toByteArray());
            return;
        }
        if ("Notify".equals(member)) {
            handleFdoNotify(m);
            return;
        }
        if ("CloseNotification".equals(member)) {
            handleFdoClose(m);
            return;
        }
        dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
    }

    private void handleFdoNotify(DbusCodec.Message m) throws IOException {
        DbusCodec.Reader r = m.bodyReader();
        String appName = r.readString();
        int replacesId = r.readUint32();
        r.readString(); /* app_icon */
        String summary = r.readString();
        String body = r.readString();
        List<String> rawActions = r.readStringArray();
        Map<String, DbusCodec.Variant> hints = r.readVarDict();
        int expireTimeout = r.readUint32();

        if (closed) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.Failed", "Portal session closed");
            return;
        }
        if (!acquireRateToken()) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.LimitsExceeded", "Notification rate limit exceeded");
            return;
        }

        int urgency = PortalNotificationLogic.normalizeUrgency(hints.get("urgency"));
        boolean isTransient = PortalDbusSession.optBool(hints, "transient");
        boolean resident = PortalDbusSession.optBool(hints, "resident");
        String desktopEntry = PortalDbusSession.optString(hints, "desktop-entry");
        String category = PortalDbusSession.optString(hints, "category");
        String effectiveApp = (appName != null && !appName.trim().isEmpty()) ? appName : desktopEntry;

        String title = PortalNotificationLogic.formatNotificationTitle(effectiveApp, summary);
        String cleanBody = PortalNotificationLogic.sanitizeText(
            PortalNotificationLogic.stripNotificationMarkup(body),
            PortalNotificationLogic.MAX_BODY_CHARS, true);
        PortalNotificationLogic.ParsedActions parsed = PortalNotificationLogic.parseFdoActions(rawActions);
        int timeoutMs = PortalNotificationLogic.clampExpireTimeoutMs(expireTimeout);

        List<String> buttonLabels = new ArrayList<>(parsed.buttons.size());
        for (PortalNotificationLogic.ActionItem item : parsed.buttons) {
            buttonLabels.add(item.label);
        }

        final int fdoId;
        final PostSnapshot snap;
        boolean replaced = false;
        Runnable oldExpiryTask = null;
        Runnable newExpiryTask = null;
        ActiveEntry evicted = null;
        Runnable evictedExpiry = null;

        synchronized (lock) {
            if (closed) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.Failed", "Portal session closed");
                return;
            }
            ActiveEntry entry = (replacesId != 0) ? fdoById.get(replacesId) : null;
            if (entry != null) {
                replaced = true;
                oldExpiryTask = entry.expiryTask;
                entry.expiryTask = null;
                entry.generation++;
                entriesById.remove(entry.entryId);
                entriesById.put(entry.entryId, entry);
                fdoId = entry.fdoId;
            } else {
                evicted = maybeEvictOldestLocked();
                if (evicted != null) {
                    evictedExpiry = evicted.expiryTask;
                    evicted.expiryTask = null;
                }
                fdoId = allocateFdoIdLocked();
                int slot = allocateSlotLocked();
                int androidId = PortalNotificationLogic.androidNotifId(slot);
                long entryId = ENTRY_SEQ.getAndIncrement();
                String sender = m.sender != null ? m.sender : "";
                entry = new ActiveEntry(entryId, false, fdoId, sender, null, null, slot, androidId);
                entriesById.put(entry.entryId, entry);
                fdoById.put(fdoId, entry);
            }
            entry.title = title;
            entry.body = cleanBody;
            entry.urgency = urgency;
            entry.isTransient = isTransient;
            entry.resident = resident;
            entry.category = category;
            entry.hasDefaultAction = parsed.hasDefaultAction;
            entry.fdoButtons = parsed.buttons;
            if (timeoutMs > 0) {
                final long eid = entry.entryId;
                final int gen = entry.generation;
                newExpiryTask = () -> handleExpiry(eid, gen);
                entry.expiryTask = newExpiryTask;
            }
            snap = new PostSnapshot(entry, replaced, buttonLabels);
        }

        if (oldExpiryTask != null) MAIN.removeCallbacks(oldExpiryTask);
        if (evicted != null) finalizeEvicted(evicted, evictedExpiry);

        dbus.sendReplyUint32(m, fdoId);
        postAndroidNotification(snap);
        if (newExpiryTask != null) {
            if (!closed) {
                MAIN.postDelayed(newExpiryTask, timeoutMs);
                if (closed) MAIN.removeCallbacks(newExpiryTask);
            }
        }
    }

    private void handleFdoClose(DbusCodec.Message m) throws IOException {
        int id = m.bodyReader().readUint32();
        ActiveEntry removed;
        Runnable expiryTask = null;
        synchronized (lock) {
            removed = fdoById.remove(id);
            if (removed != null) {
                entriesById.remove(removed.entryId);
                expiryTask = removed.expiryTask;
                removed.expiryTask = null;
            }
        }
        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        if (removed != null) {
            cancelAndroidNotif(removed.androidNotifId);
            emitFdoNotificationClosed(removed.fdoId, PortalNotificationLogic.CLOSE_REASON_CLOSED);
        }
        dbus.sendReply(m, null, null);
    }

    /* ======================== XDG org.freedesktop.portal.Notification v1 ======================== */

    void handlePortalCall(DbusCodec.Message m, String member) throws IOException {
        if ("AddNotification".equals(member)) {
            handlePortalAdd(m);
            return;
        }
        if ("RemoveNotification".equals(member)) {
            handlePortalRemove(m);
            return;
        }
        dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
    }

    private void handlePortalAdd(DbusCodec.Message m) throws IOException {
        DbusCodec.Reader r = m.bodyReader();
        String portalId = r.readString();
        Map<String, DbusCodec.Variant> dict = r.readVarDict();

        if (!PortalNotificationLogic.isValidPortalId(portalId)) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Invalid notification id");
            return;
        }
        if (closed) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.Failed", "Portal session closed");
            return;
        }
        if (!acquireRateToken()) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.LimitsExceeded", "Notification rate limit exceeded");
            return;
        }

        String rawTitle = PortalDbusSession.optString(dict, "title");
        String rawBody = PortalDbusSession.optString(dict, "body");
        String priority = PortalDbusSession.optString(dict, "priority");
        String rawDefaultAction = PortalDbusSession.optString(dict, "default-action");
        String defaultAction = (rawDefaultAction != null && rawDefaultAction.indexOf('\0') < 0)
            ? PortalNotificationLogic.sanitizeText(rawDefaultAction, PortalNotificationLogic.MAX_ID_CHARS, false)
            : null;
        if (defaultAction != null && defaultAction.isEmpty()) defaultAction = null;
        DbusCodec.Variant defaultTarget = dict.get("default-action-target");

        DbusCodec.Variant buttonsVar = dict.get("buttons");
        List<PortalNotificationLogic.PortalButton> buttons =
            (buttonsVar != null && "aa{sv}".equals(buttonsVar.sig))
                ? PortalNotificationLogic.parsePortalButtons(buttonsVar.value)
                : Collections.emptyList();

        String title = PortalNotificationLogic.sanitizeText(
            PortalNotificationLogic.stripNotificationMarkup(rawTitle),
            PortalNotificationLogic.MAX_TITLE_CHARS, false);
        String body = PortalNotificationLogic.sanitizeText(
            PortalNotificationLogic.stripNotificationMarkup(rawBody),
            PortalNotificationLogic.MAX_BODY_CHARS, true);
        int urgency = PortalNotificationLogic.mapPortalPriority(priority);

        List<String> buttonLabels = new ArrayList<>(buttons.size());
        for (PortalNotificationLogic.PortalButton b : buttons) {
            buttonLabels.add(b.label);
        }

        String sender = m.sender != null ? m.sender : "";
        String portalKey = sender + "\0" + portalId;

        final PostSnapshot snap;
        boolean replaced = false;
        Runnable oldExpiryTask = null;
        ActiveEntry evicted = null;
        Runnable evictedExpiry = null;

        synchronized (lock) {
            if (closed) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.Failed", "Portal session closed");
                return;
            }
            ActiveEntry entry = portalByKey.get(portalKey);
            if (entry != null) {
                replaced = true;
                oldExpiryTask = entry.expiryTask;
                entry.expiryTask = null;
                entry.generation++;
                entriesById.remove(entry.entryId);
                entriesById.put(entry.entryId, entry);
            } else {
                evicted = maybeEvictOldestLocked();
                if (evicted != null) {
                    evictedExpiry = evicted.expiryTask;
                    evicted.expiryTask = null;
                }
                int slot = allocateSlotLocked();
                int androidId = PortalNotificationLogic.androidNotifId(slot);
                long entryId = ENTRY_SEQ.getAndIncrement();
                entry = new ActiveEntry(entryId, true, 0, sender, portalId, portalKey, slot, androidId);
                entriesById.put(entry.entryId, entry);
                portalByKey.put(portalKey, entry);
            }
            entry.title = title;
            entry.body = body;
            entry.urgency = urgency;
            entry.isTransient = false;
            entry.resident = false;
            entry.category = null;
            entry.portalDefaultAction = defaultAction;
            entry.portalDefaultTarget = defaultTarget;
            entry.portalButtons = buttons;
            snap = new PostSnapshot(entry, replaced, buttonLabels);
        }

        if (oldExpiryTask != null) MAIN.removeCallbacks(oldExpiryTask);
        if (evicted != null) finalizeEvicted(evicted, evictedExpiry);

        dbus.sendReply(m, null, null);
        postAndroidNotification(snap);
    }

    private void handlePortalRemove(DbusCodec.Message m) throws IOException {
        String portalId = m.bodyReader().readString();
        String sender = m.sender != null ? m.sender : "";
        String portalKey = sender + "\0" + (portalId != null ? portalId : "");
        ActiveEntry removed;
        Runnable expiryTask = null;
        synchronized (lock) {
            removed = portalByKey.remove(portalKey);
            if (removed != null) {
                entriesById.remove(removed.entryId);
                expiryTask = removed.expiryTask;
                removed.expiryTask = null;
            }
        }
        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        if (removed != null) {
            cancelAndroidNotif(removed.androidNotifId);
        }
        dbus.sendReply(m, null, null);
    }

    /* ======================== Android Receiver & Expiry Callbacks ======================== */

    /** Returns true when caller should bring {@code MainActivity} forward (non-resident notification). */
    boolean handleClick(long entryId, int generation) {
        final boolean isPortal;
        final boolean resident;
        final int fdoId;
        final boolean hasDefaultAction;
        final String sender;
        final String portalId;
        final String portalDefaultAction;
        final DbusCodec.Variant portalDefaultTarget;
        final int androidNotifId;
        Runnable expiryTask = null;

        synchronized (lock) {
            if (closed) return false;
            ActiveEntry e = entriesById.get(entryId);
            if (e == null || e.generation != generation) return false;
            isPortal = e.isPortal;
            resident = e.resident;
            fdoId = e.fdoId;
            hasDefaultAction = e.hasDefaultAction;
            sender = e.sender;
            portalId = e.portalId;
            portalDefaultAction = e.portalDefaultAction;
            portalDefaultTarget = e.portalDefaultTarget;
            androidNotifId = e.androidNotifId;
            if (!resident) {
                removeEntryLocked(e);
                expiryTask = e.expiryTask;
                e.expiryTask = null;
            }
        }

        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        if (!resident) cancelAndroidNotif(androidNotifId);

        submitSignal(() -> {
            if (!isPortal) {
                if (hasDefaultAction) {
                    emitFdoActionInvoked(fdoId, "default");
                }
                if (!resident) {
                    emitFdoNotificationClosed(fdoId, PortalNotificationLogic.CLOSE_REASON_DISMISSED);
                }
            } else if (portalDefaultAction != null && !portalDefaultAction.isEmpty()) {
                emitPortalActionInvoked(sender, portalId, portalDefaultAction, portalDefaultTarget);
            }
        });
        return !resident;
    }

    void handleButton(long entryId, int generation, int buttonIndex) {
        final boolean isPortal;
        final boolean resident;
        final int fdoId;
        final String fdoActionKey;
        final String sender;
        final String portalId;
        final String portalAction;
        final DbusCodec.Variant portalTarget;
        final int androidNotifId;
        Runnable expiryTask = null;

        synchronized (lock) {
            if (closed) return;
            ActiveEntry e = entriesById.get(entryId);
            if (e == null || e.generation != generation) return;
            isPortal = e.isPortal;
            resident = e.resident;
            fdoId = e.fdoId;
            sender = e.sender;
            portalId = e.portalId;
            androidNotifId = e.androidNotifId;
            if (!isPortal) {
                if (buttonIndex < 0 || buttonIndex >= e.fdoButtons.size()) return;
                fdoActionKey = e.fdoButtons.get(buttonIndex).key;
                portalAction = null;
                portalTarget = null;
            } else {
                if (buttonIndex < 0 || buttonIndex >= e.portalButtons.size()) return;
                PortalNotificationLogic.PortalButton b = e.portalButtons.get(buttonIndex);
                fdoActionKey = null;
                portalAction = b.action;
                portalTarget = b.target;
            }
            if (!resident) {
                removeEntryLocked(e);
                expiryTask = e.expiryTask;
                e.expiryTask = null;
            }
        }

        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        if (!resident) cancelAndroidNotif(androidNotifId);

        submitSignal(() -> {
            if (!isPortal) {
                emitFdoActionInvoked(fdoId, fdoActionKey);
                if (!resident) {
                    emitFdoNotificationClosed(fdoId, PortalNotificationLogic.CLOSE_REASON_DISMISSED);
                }
            } else {
                emitPortalActionInvoked(sender, portalId, portalAction, portalTarget);
            }
        });
    }

    void handleDismiss(long entryId, int generation) {
        final boolean isPortal;
        final int fdoId;
        Runnable expiryTask;
        synchronized (lock) {
            if (closed) return;
            ActiveEntry e = entriesById.get(entryId);
            if (e == null || e.generation != generation) return;
            isPortal = e.isPortal;
            fdoId = e.fdoId;
            removeEntryLocked(e);
            expiryTask = e.expiryTask;
            e.expiryTask = null;
        }
        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        if (!isPortal) {
            submitSignal(() -> emitFdoNotificationClosed(fdoId, PortalNotificationLogic.CLOSE_REASON_DISMISSED));
        }
    }

    private void handleExpiry(long entryId, int generation) {
        final boolean isPortal;
        final int fdoId;
        final int androidNotifId;
        synchronized (lock) {
            if (closed) return;
            ActiveEntry e = entriesById.get(entryId);
            if (e == null || e.generation != generation) return;
            isPortal = e.isPortal;
            fdoId = e.fdoId;
            androidNotifId = e.androidNotifId;
            removeEntryLocked(e);
            e.expiryTask = null;
        }
        cancelAndroidNotif(androidNotifId);
        if (!isPortal) {
            submitSignal(() -> emitFdoNotificationClosed(fdoId, PortalNotificationLogic.CLOSE_REASON_EXPIRED));
        }
    }

    /* ======================== Lifecycle & Cleanup ======================== */

    void closeAll() {
        closed = true;
        INSTANCES.remove(dbus.instanceId, this);
        List<ActiveEntry> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(entriesById.values());
            entriesById.clear();
            fdoById.clear();
            portalByKey.clear();
        }
        for (ActiveEntry e : snapshot) {
            if (e.expiryTask != null) {
                MAIN.removeCallbacks(e.expiryTask);
                e.expiryTask = null;
            }
            cancelAndroidNotif(e.androidNotifId);
        }
        signalExec.shutdownNow();
    }

    /* ======================== Internal Helpers ======================== */

    private boolean acquireRateToken() {
        long nowMs = SystemClock.elapsedRealtime();
        if (rateLimiter.tryAcquire(nowMs)) return true;
        boolean shouldLog;
        synchronized (lock) {
            shouldLog = (lastRateLogMs == Long.MIN_VALUE || nowMs - lastRateLogMs >= RATE_LOG_COOLDOWN_MS);
            if (shouldLog) lastRateLogMs = nowMs;
        }
        if (shouldLog) {
            Log.w(TAG, "Desktop notification flood throttled for " + dbus.instanceId);
            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                "Desktop notification rate limit exceeded; throttling bursts");
        }
        return false;
    }

    private ActiveEntry maybeEvictOldestLocked() {
        if (entriesById.size() < PortalNotificationLogic.MAX_ACTIVE_NOTIFS_PER_INSTANCE) return null;
        ActiveEntry oldest = entriesById.values().iterator().next();
        removeEntryLocked(oldest);
        return oldest;
    }

    private void removeEntryLocked(ActiveEntry e) {
        entriesById.remove(e.entryId);
        if (!e.isPortal) {
            fdoById.remove(e.fdoId, e);
        } else if (e.portalKey != null) {
            portalByKey.remove(e.portalKey, e);
        }
    }

    private void finalizeEvicted(ActiveEntry evicted, Runnable expiryTask) {
        if (expiryTask != null) MAIN.removeCallbacks(expiryTask);
        cancelAndroidNotif(evicted.androidNotifId);
        if (!evicted.isPortal) {
            emitFdoNotificationClosed(evicted.fdoId, PortalNotificationLogic.CLOSE_REASON_UNDEFINED);
        }
    }

    private int allocateFdoIdLocked() {
        for (int tries = 0; tries < 64; tries++) {
            int id = nextFdoId++;
            if (nextFdoId <= 0) nextFdoId = 1;
            if (id > 0 && !fdoById.containsKey(id)) return id;
        }
        int id = nextFdoId++;
        if (nextFdoId <= 0) nextFdoId = 1;
        return id > 0 ? id : 1;
    }

    private int allocateSlotLocked() {
        for (int tries = 0; tries < PortalNotificationLogic.MAX_ACTIVE_NOTIFS_PER_INSTANCE + 4; tries++) {
            int slot = Math.floorMod(SLOT_SEQ.getAndIncrement(), PortalNotificationLogic.ANDROID_NOTIF_ID_COUNT);
            boolean inUse = false;
            for (ActiveEntry e : entriesById.values()) {
                if (e.slot == slot) {
                    inUse = true;
                    break;
                }
            }
            if (!inUse) return slot;
        }
        return Math.floorMod(SLOT_SEQ.getAndIncrement(), PortalNotificationLogic.ANDROID_NOTIF_ID_COUNT);
    }

    private void postAndroidNotification(PostSnapshot snap) {
        if (closed) return;
        try {
            NotificationManager nm = (NotificationManager) dbus.ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (!channelsEnsured) {
                refreshNotificationChannels(dbus.ctx);
                channelsEnsured = true;
            }
            String channelId = (snap.urgency == PortalNotificationLogic.URGENCY_CRITICAL)
                ? CHANNEL_DESKTOP_URGENT
                : CHANNEL_DESKTOP_NORMAL;
            PendingIntent clickPi = buildClickPendingIntent(
                snap.entryId, snap.generation, snap.slot);
            PendingIntent dismissPi = buildPendingIntent(
                PortalNotificationReceiver.ACTION_DISMISS, snap.entryId, snap.generation, snap.slot, 1, -1);

            Notification.Builder nb = new Notification.Builder(dbus.ctx, channelId)
                .setSmallIcon(R.drawable.ic_terminal)
                .setShowWhen(true)
                .setAutoCancel(!snap.resident)
                .setOnlyAlertOnce(snap.isReplacement || snap.urgency == PortalNotificationLogic.URGENCY_LOW)
                .setContentIntent(clickPi)
                .setDeleteIntent(dismissPi);

            String title = !snap.title.isEmpty() ? snap.title : I18n.t(S.portal_notif_channel);
            nb.setContentTitle(title);
            if (!snap.body.isEmpty()) {
                nb.setContentText(snap.body);
                if (snap.body.indexOf('\n') >= 0 || snap.body.length() > 60) {
                    nb.setStyle(new Notification.BigTextStyle().bigText(snap.body));
                }
            }
            String androidCat = mapAndroidCategory(snap.category);
            if (androidCat != null) {
                nb.setCategory(androidCat);
            }
            int btnCount = Math.min(snap.buttonLabels.size(), PortalNotificationLogic.MAX_ACTIONS);
            for (int i = 0; i < btnCount; i++) {
                PendingIntent btnPi = buildPendingIntent(
                    PortalNotificationReceiver.ACTION_BUTTON, snap.entryId, snap.generation,
                    snap.slot, 2 + i, i);
                nb.addAction(new Notification.Action.Builder(
                    (Icon) null, snap.buttonLabels.get(i), btnPi).build());
            }
            nm.notify(notifTag, snap.androidNotifId, nb.build());
            if (closed) {
                nm.cancel(notifTag, snap.androidNotifId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Desktop notification post failed: " + t.getMessage());
        }
    }

    private PendingIntent buildClickPendingIntent(long entryId, int generation, int slot) {
        Intent intent = new Intent(dbus.ctx, PortalActivity.class);
        intent.setAction(PortalNotificationReceiver.ACTION_CLICK);
        intent.setData(Uri.fromParts("oronix-notif", dbus.instanceId + "/" + slot + "/0", null));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(PortalNotificationReceiver.EXTRA_INSTANCE_ID, dbus.instanceId);
        intent.putExtra(PortalNotificationReceiver.EXTRA_NONCE, callbackNonce);
        intent.putExtra(PortalNotificationReceiver.EXTRA_ENTRY_KEY, entryId);
        intent.putExtra(PortalNotificationReceiver.EXTRA_GENERATION, generation);
        int reqCode = PENDING_REQ_BASE + slot * PENDING_REQ_STRIDE;
        return PendingIntent.getActivity(
            dbus.ctx, reqCode, intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent buildPendingIntent(String action, long entryId, int generation,
                                             int slot, int subIdx, int buttonIndex) {
        Intent intent = new Intent(dbus.ctx, PortalNotificationReceiver.class);
        intent.setAction(action);
        intent.setData(Uri.fromParts("oronix-notif", dbus.instanceId + "/" + slot + "/" + subIdx, null));
        intent.putExtra(PortalNotificationReceiver.EXTRA_INSTANCE_ID, dbus.instanceId);
        intent.putExtra(PortalNotificationReceiver.EXTRA_NONCE, callbackNonce);
        intent.putExtra(PortalNotificationReceiver.EXTRA_ENTRY_KEY, entryId);
        intent.putExtra(PortalNotificationReceiver.EXTRA_GENERATION, generation);
        if (buttonIndex >= 0) {
            intent.putExtra(PortalNotificationReceiver.EXTRA_BUTTON_INDEX, buttonIndex);
        }
        int reqCode = PENDING_REQ_BASE + slot * PENDING_REQ_STRIDE + subIdx;
        return PendingIntent.getBroadcast(
            dbus.ctx, reqCode, intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void cancelAndroidNotif(int androidNotifId) {
        if (androidNotifId <= 0) return;
        try {
            NotificationManager nm = (NotificationManager) dbus.ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(notifTag, androidNotifId);
        } catch (Throwable ignored) {}
    }

    private void submitSignal(Runnable task) {
        if (closed) return;
        try {
            signalExec.execute(task);
        } catch (RejectedExecutionException ignored) {}
    }

    private void emitFdoNotificationClosed(int fdoId, int reason) {
        if (fdoId == 0 || dbus.isClosed()) return;
        DbusCodec.Writer w = new DbusCodec.Writer(16);
        w.writeUint32(fdoId);
        w.writeUint32(reason);
        dbus.sendSignal(DbusCodec.NOTIFICATIONS_PATH, DbusCodec.IFACE_FDO_NOTIFICATIONS,
            "NotificationClosed", null, "uu", w.toByteArray());
    }

    private void emitFdoActionInvoked(int fdoId, String actionKey) {
        if (fdoId == 0 || actionKey == null || actionKey.isEmpty() || dbus.isClosed()) return;
        DbusCodec.Writer w = new DbusCodec.Writer(64);
        w.writeUint32(fdoId);
        w.writeString(actionKey);
        dbus.sendSignal(DbusCodec.NOTIFICATIONS_PATH, DbusCodec.IFACE_FDO_NOTIFICATIONS,
            "ActionInvoked", null, "us", w.toByteArray());
    }

    private void emitPortalActionInvoked(String dest, String portalId, String action, DbusCodec.Variant target) {
        if (portalId == null || action == null || action.isEmpty() || dbus.isClosed()) return;
        DbusCodec.Writer w = new DbusCodec.Writer(96);
        w.writeString(portalId);
        w.writeString(action);
        if (target != null) {
            try {
                DbusCodec.Writer probe = new DbusCodec.Writer(32);
                probe.writeVariant(target);
                w.writeVariantArray(Collections.singletonList(target));
            } catch (RuntimeException e) {
                Log.w(TAG, "Dropping unserializable portal action target (" + target.sig + "): " + e.getMessage());
                w.writeVariantArray(Collections.emptyList());
            }
        } else {
            w.writeVariantArray(Collections.emptyList());
        }
        String targetDest = (dest != null && !dest.isEmpty()) ? dest : null;
        dbus.sendSignal(DbusCodec.PORTAL_PATH, DbusCodec.IFACE_NOTIFICATION,
            "ActionInvoked", targetDest, "ssav", w.toByteArray());
    }

    private static String mapAndroidCategory(String fdoCategory) {
        if (fdoCategory == null || fdoCategory.isEmpty()) return null;
        String c = fdoCategory.trim().toLowerCase(Locale.US);
        if (c.equals("im") || c.startsWith("im.")) return Notification.CATEGORY_MESSAGE;
        if (c.equals("email") || c.startsWith("email.")) return Notification.CATEGORY_EMAIL;
        if (c.equals("call") || c.startsWith("call.")) return Notification.CATEGORY_CALL;
        if (c.equals("transfer") || c.startsWith("transfer.")) return Notification.CATEGORY_PROGRESS;
        if (c.equals("device") || c.startsWith("device.")) return Notification.CATEGORY_SYSTEM;
        if (c.equals("presence") || c.startsWith("presence.")) return Notification.CATEGORY_SOCIAL;
        return null;
    }
}
