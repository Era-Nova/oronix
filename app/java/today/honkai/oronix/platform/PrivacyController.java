package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.PrivacyModeLogic;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.ui.PrivacyLockActivity;
import today.honkai.oronix.widget.SecureWindows;

/**
 * Process-wide Privacy Mode runtime controller (zero AndroidX).
 *
 * Manages Activity lifecycle lock gating across all Oronix Activities via
 * {@link Application.ActivityLifecycleCallbacks}, pre-frame {@code FLAG_SECURE} synchronization,
 * dynamic {@code ACTION_SCREEN_OFF} locking, platform-native {@link BiometricPrompt} authentication
 * (API 30+ {@code BIOMETRIC_WEAK | DEVICE_CREDENTIAL} and API 29 biometric + Keyguard fallback),
 * external-intent grace windows, and fail-closed listener notifications.
 */
public final class PrivacyController {
    private static final String TAG = "OronixPrivacy";
    private static final long DEFERRED_GRACE_CLEAR_MS = 1000L;

    public interface Listener {
        void onPrivacyStateChanged(boolean locked);
    }

    private static final class PendingAuth {
        final Runnable onAuthed;
        final Runnable onCanceled;

        PendingAuth(Runnable onAuthed, Runnable onCanceled) {
            this.onAuthed = onAuthed;
            this.onCanceled = onCanceled;
        }
    }

    private static final Object LOCK = new Object();
    private static final Object RECEIVER_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final PrivacyModeLogic.State STATE = new PrivacyModeLogic.State();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    /* Main-thread owned Activity registries (identity-keyed, zero leaks). */
    private static final IdentityHashMap<Activity, Boolean> STARTED_ACTIVITIES = new IdentityHashMap<>();
    private static final IdentityHashMap<Activity, Boolean> LIVE_ACTIVITIES = new IdentityHashMap<>();
    private static final IdentityHashMap<PrivacyLockActivity, Boolean> LOCK_ACTIVITIES = new IdentityHashMap<>();

    private static final AtomicInteger AUTH_REQ_SEQ = new AtomicInteger(1);
    private static final ConcurrentHashMap<Integer, PendingAuth> PENDING_AUTH_REQUESTS = new ConcurrentHashMap<>();

    private static volatile Context appCtx;
    private static volatile boolean prefsInitialized;
    private static volatile boolean callbacksRegistered;
    private static boolean screenOffReceiverRegistered;

    private static volatile boolean appLockEnabled;
    private static volatile long relockTimeoutMs = PrivacyModeLogic.DEFAULT_RELOCK_TIMEOUT_MS;
    private static volatile boolean lockOnScreenOffEnabled = true;
    private static volatile boolean hideNotificationsEnabled;
    private static volatile boolean protectExportsEnabled = true;
    private static volatile boolean lockedSnapshot;
    private static volatile boolean hostForeground;
    private static long graceSeq;

    private static final BroadcastReceiver SCREEN_OFF_RECEIVER = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                onScreenOff(context);
            }
        }
    };

    private static final Application.ActivityLifecycleCallbacks LIFECYCLE_CALLBACKS =
        new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityPreCreated(Activity activity, Bundle savedInstanceState) {
                applyWindowSecureFlag(activity);
            }

            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                LIVE_ACTIVITIES.put(activity, Boolean.TRUE);
                if (activity instanceof PrivacyLockActivity) {
                    LOCK_ACTIVITIES.put((PrivacyLockActivity) activity, Boolean.TRUE);
                }
                applyWindowSecureFlag(activity);
            }

            @Override
            public void onActivityStarted(Activity activity) {
                LIVE_ACTIVITIES.put(activity, Boolean.TRUE);
                if (STARTED_ACTIVITIES.put(activity, Boolean.TRUE) != null) return;
                boolean deviceSecure = isDeviceSecure(activity);
                boolean changed;
                boolean nowLocked;
                synchronized (LOCK) {
                    changed = STATE.onActivityStarted(
                        SystemClock.elapsedRealtime(), appLockEnabled, relockTimeoutMs, deviceSecure);
                    nowLocked = STATE.locked;
                    lockedSnapshot = nowLocked;
                    hostForeground = STATE.startedActivities > 0;
                }
                if (changed) {
                    onLockStateTransition(nowLocked);
                }
            }

            @Override
            public void onActivityResumed(Activity activity) {
                applyWindowSecureFlag(activity);
                if (activity instanceof PrivacyLockActivity
                        || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (isLocked()) {
                    launchLockScreenOn(activity);
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {}

            @Override
            public void onActivityStopped(Activity activity) {
                if (STARTED_ACTIVITIES.remove(activity) == null) return;
                handleTrackedActivityStopped(activity, activity.isChangingConfigurations());
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

            @Override
            public void onActivityDestroyed(Activity activity) {
                LIVE_ACTIVITIES.remove(activity);
                if (activity instanceof PrivacyLockActivity) {
                    LOCK_ACTIVITIES.remove(activity);
                }
                if (STARTED_ACTIVITIES.remove(activity) != null) {
                    handleTrackedActivityStopped(activity, activity.isChangingConfigurations());
                }
            }
        };

    private PrivacyController() {}

    /* ======================== INITIALIZATION & POLICY ======================== */

    /** Initializes Privacy Mode at process startup from {@code OronixApp.onCreate()}. */
    public static void init(Application app) {
        if (app == null) return;
        Context ctx = app.getApplicationContext();
        ensureInitialized(ctx);
        synchronized (LOCK) {
            if (!callbacksRegistered) {
                app.registerActivityLifecycleCallbacks(LIFECYCLE_CALLBACKS);
                callbacksRegistered = true;
            }
        }
    }

    private static void ensureInitialized(Context ctx) {
        if (prefsInitialized) return;
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (prefsInitialized) return;
            appCtx = app;
            loadPrefsIntoCacheLocked(app);
            boolean deviceSecure = isDeviceSecure(app);
            STATE.initColdStart(appLockEnabled, deviceSecure);
            lockedSnapshot = STATE.locked;
            hostForeground = STATE.startedActivities > 0;
            prefsInitialized = true;
        }
        syncScreenOffReceiver(app);
    }

    private static void loadPrefsIntoCacheLocked(Context app) {
        appLockEnabled = PrefsStore.isPrivacyAppLockEnabled(app);
        relockTimeoutMs = PrefsStore.getPrivacyRelockTimeoutMs(app);
        lockOnScreenOffEnabled = PrefsStore.isPrivacyLockOnScreenOffEnabled(app);
        SecureWindows.setEnabled(PrefsStore.isPrivacyScreenSecureEnabled(app));
        hideNotificationsEnabled = PrefsStore.isPrivacyHideNotificationsEnabled(app);
        protectExportsEnabled = PrefsStore.isPrivacyProtectExportsEnabled(app);
    }

    /** Reloads all {@code privacy_*} preferences and propagates window/receiver/listener updates. */
    public static void refreshPolicyFromPrefs(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : appCtx;
        if (app == null) return;
        ensureInitialized(app);
        boolean nowLocked;
        synchronized (LOCK) {
            appCtx = app;
            loadPrefsIntoCacheLocked(app);
            STATE.onPolicyChanged(appLockEnabled, isDeviceSecure(app));
            nowLocked = STATE.locked;
            lockedSnapshot = nowLocked;
        }
        syncScreenOffReceiver(app);
        syncActiveWindowsSecureFlag();
        OronixDocumentsProvider.notifyRootsChanged(app);
        dispatchPrivacyStateToListeners(nowLocked);
    }

    /* ======================== PUBLIC STATE & POLICY GETTERS ======================== */

    public static boolean isAppLockEnabled() {
        return appLockEnabled;
    }

    public static boolean isHideNotificationDetailsEnabled() {
        return hideNotificationsEnabled;
    }

    public static boolean isProtectExportsEnabled() {
        return protectExportsEnabled;
    }

    public static long getRelockTimeoutMs() {
        return relockTimeoutMs;
    }

    public static boolean isLockOnScreenOffEnabled() {
        return lockOnScreenOffEnabled;
    }

    /** Returns true iff at least one tracked Oronix Activity is currently started (foreground). */
    public static boolean isHostForeground() {
        return hostForeground;
    }

    /** Returns true iff App Lock is currently locked (evaluates background timeout & device security). */
    public static boolean isLocked() {
        if (!appLockEnabled && !lockedSnapshot) return false;
        Context ctx = appCtx;
        if (ctx == null) return lockedSnapshot;
        boolean deviceSecure = isDeviceSecure(ctx);
        boolean changed;
        boolean nowLocked;
        synchronized (LOCK) {
            changed = STATE.evaluateLocked(
                SystemClock.elapsedRealtime(), appLockEnabled, relockTimeoutMs, deviceSecure);
            nowLocked = STATE.locked;
            lockedSnapshot = nowLocked;
        }
        if (changed) {
            onLockStateTransition(nowLocked);
        }
        return nowLocked;
    }

    public static boolean shouldRedactNotifications() {
        return PrivacyModeLogic.shouldRedactNotifications(hideNotificationsEnabled, isLocked());
    }

    public static boolean shouldBlockDocumentsProvider(Context ctx) {
        ensureInitialized(ctx);
        if (!appLockEnabled) return false;
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        return PrivacyModeLogic.shouldBlockDocumentsProvider(
            appLockEnabled, isLocked(), isDeviceSecure(effective));
    }

    public static boolean shouldGateExports(Context ctx) {
        ensureInitialized(ctx);
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        return PrivacyModeLogic.shouldGateExports(
            appLockEnabled, protectExportsEnabled, isDeviceSecure(effective));
    }

    /* ======================== DEVICE SECURITY & AUTH STRATEGY ======================== */

    public static boolean isDeviceSecure(Context ctx) {
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        if (effective == null) return false;
        try {
            KeyguardManager km = (KeyguardManager) effective.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isDeviceSecure();
        } catch (Throwable t) {
            Log.w(TAG, "isDeviceSecure failed: " + t.getMessage());
            return false;
        }
    }

    public static PrivacyModeLogic.AuthStrategy selectAuthStrategy(Context ctx) {
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        if (effective == null) return PrivacyModeLogic.AuthStrategy.UNAVAILABLE;
        boolean deviceSecure = isDeviceSecure(effective);
        if (!deviceSecure) return PrivacyModeLogic.AuthStrategy.UNAVAILABLE;
        int bioStatus = queryBiometricStatus(effective);
        return PrivacyModeLogic.selectAuthStrategy(Build.VERSION.SDK_INT, bioStatus, deviceSecure);
    }

    public static boolean canAuthenticate(Context ctx) {
        return selectAuthStrategy(ctx) != PrivacyModeLogic.AuthStrategy.UNAVAILABLE;
    }

    private static int queryBiometricStatus(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Api30.canAuthenticate(ctx);
            }
            return Api29.canAuthenticate(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "canAuthenticate failed: " + t.getMessage());
            return PrivacyModeLogic.BIO_ERROR_HW_UNAVAILABLE;
        }
    }

    /* ======================== WINDOW FLAG_SECURE SYNC ======================== */

    private static void applyWindowSecureFlag(Activity act) {
        if (act == null || act.isDestroyed()) return;
        SecureWindows.apply(act.getWindow(), act instanceof PrivacyLockActivity);
    }

    /** Immediately updates {@code FLAG_SECURE} across all live Activity windows without recreating them. */
    public static void syncActiveWindowsSecureFlag() {
        runOnMain(() -> {
            for (Activity act : new ArrayList<>(LIVE_ACTIVITIES.keySet())) {
                applyWindowSecureFlag(act);
            }
        });
    }

    /* ======================== LOCK / UNLOCK & GRACE ======================== */

    public static void addListener(Listener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static void beginExternalIntentGrace() {
        beginExternalIntentGrace(PrivacyModeLogic.MAX_EXTERNAL_INTENT_GRACE_MS);
    }

    public static void beginExternalIntentGrace(long durationMs) {
        synchronized (LOCK) {
            graceSeq++;
            STATE.beginExternalIntentGrace(SystemClock.elapsedRealtime(), durationMs);
        }
    }

    public static void clearExternalIntentGrace() {
        synchronized (LOCK) {
            graceSeq++;
            STATE.clearExternalIntentGrace();
        }
    }

    /**
     * Releases external-intent grace after an Activity result returns.
     * On Android 9+, {@code onActivityResult} can execute before {@code onStart}, so when no
     * Activity is started yet, defers cleanup briefly so the returning {@code onStart} consumes
     * the grace window first while still cleaning up if no Oronix Activity resumes.
     */
    public static void finishExternalIntentGrace() {
        final long seq;
        synchronized (LOCK) {
            if (STATE.startedActivities > 0) {
                graceSeq++;
                STATE.clearExternalIntentGrace();
                return;
            }
            seq = graceSeq;
        }
        MAIN.postDelayed(() -> {
            synchronized (LOCK) {
                if (graceSeq == seq) {
                    STATE.clearExternalIntentGrace();
                }
            }
        }, DEFERRED_GRACE_CLEAR_MS);
    }

    /** Locks immediately (when App Lock is enabled and device security exists) and shows lock screen if foreground. */
    public static void lockNow(Context ctx) {
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        ensureInitialized(effective);
        boolean deviceSecure = isDeviceSecure(effective);
        boolean changed;
        boolean nowLocked;
        synchronized (LOCK) {
            changed = STATE.lockNow(appLockEnabled, deviceSecure);
            nowLocked = STATE.locked;
            lockedSnapshot = nowLocked;
        }
        if (!nowLocked) return;
        if (changed) {
            onLockStateTransition(true);
        }
        Activity preferred = (ctx instanceof Activity) ? (Activity) ctx : null;
        runOnMain(() -> {
            if (!isLocked()) return;
            Activity target = null;
            if (preferred != null && !(preferred instanceof PrivacyLockActivity)
                    && !preferred.isFinishing() && !preferred.isDestroyed()) {
                target = preferred;
            } else {
                for (Activity a : STARTED_ACTIVITIES.keySet()) {
                    if (a != null && !(a instanceof PrivacyLockActivity)
                            && !a.isFinishing() && !a.isDestroyed()) {
                        target = a;
                        break;
                    }
                }
            }
            if (target != null) {
                launchLockScreenOn(target);
            }
        });
    }

    /** Called by {@link PrivacyLockActivity} upon verified unlock. */
    public static void onLockScreenUnlocked(PrivacyLockActivity source) {
        boolean changed;
        synchronized (LOCK) {
            changed = STATE.onUnlocked();
            lockedSnapshot = false;
        }
        if (changed) {
            onLockStateTransition(false, source);
        } else {
            finishResidualLockActivities(source);
        }
    }

    /* ======================== SENSITIVE AUTH & EXPORT GATING ======================== */

    /**
     * Prompts native biometric/device-credential verification before sensitive actions
     * (e.g., disabling App Lock or exporting data).
     * Automatically degrades to {@code onAuthed} when device security is absent to prevent deadlock.
     */
    public static void requireSensitiveAuth(Activity act, String title, String subtitle, Runnable onAuthed) {
        requireSensitiveAuth(act, title, subtitle, onAuthed, null);
    }

    public static void requireSensitiveAuth(Activity act, String title, String subtitle,
                                            Runnable onAuthed, Runnable onCanceled) {
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            if (onCanceled != null) runOnMain(onCanceled);
            return;
        }
        ensureInitialized(act);
        PrivacyModeLogic.AuthStrategy strategy = selectAuthStrategy(act);
        if (strategy == PrivacyModeLogic.AuthStrategy.UNAVAILABLE) {
            if (onAuthed != null) runOnMain(onAuthed);
            return;
        }
        if (strategy == PrivacyModeLogic.AuthStrategy.API29_KEYGUARD_FALLBACK) {
            launchApi29SensitiveAuthBridge(act, title, subtitle, onAuthed, onCanceled);
            return;
        }
        BiometricPrompt.AuthenticationCallback cb = new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (!act.isFinishing() && !act.isDestroyed() && onAuthed != null) {
                    onAuthed.run();
                }
            }

            @Override
            public void onAuthenticationError(int errorCode, CharSequence errString) {
                if (Build.VERSION.SDK_INT < 30 && isBiometricFallbackError(errorCode)
                        && isDeviceSecure(act) && !act.isFinishing() && !act.isDestroyed()) {
                    launchApi29SensitiveAuthBridge(act, title, subtitle, onAuthed, onCanceled);
                    return;
                }
                if (onCanceled != null) onCanceled.run();
            }
        };
        try {
            if (strategy == PrivacyModeLogic.AuthStrategy.API30_BIOMETRIC_OR_CRED && Build.VERSION.SDK_INT >= 30) {
                Api30.authenticate(act, title, subtitle, cb);
            } else {
                Api29.authenticateBiometricOrCred(act, title, subtitle, cb);
            }
        } catch (Throwable t) {
            Log.w(TAG, "requireSensitiveAuth prompt failed: " + t.getMessage());
            if (Build.VERSION.SDK_INT < 30 && isDeviceSecure(act)) {
                launchApi29SensitiveAuthBridge(act, title, subtitle, onAuthed, onCanceled);
            } else if (onCanceled != null) {
                runOnMain(onCanceled);
            }
        }
    }

    /** Gates export/diagnostics actions only when App Lock + export protection + device security are active. */
    public static void requireExportAuth(Activity act, String title, String subtitle, Runnable onAuthed) {
        requireExportAuth(act, title, subtitle, onAuthed, null);
    }

    public static void requireExportAuth(Activity act, String title, String subtitle,
                                         Runnable onAuthed, Runnable onCanceled) {
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            if (onCanceled != null) runOnMain(onCanceled);
            return;
        }
        if (!shouldGateExports(act)) {
            if (onAuthed != null) onAuthed.run();
            return;
        }
        requireSensitiveAuth(act, title, subtitle, onAuthed, onCanceled);
    }

    /** Starts native biometric/credential prompt for {@link PrivacyLockActivity}; returns null if Keyguard fallback is needed. */
    public static CancellationSignal startLockPrompt(Activity act, String title, String subtitle,
                                                     BiometricPrompt.AuthenticationCallback cb) {
        PrivacyModeLogic.AuthStrategy strategy = selectAuthStrategy(act);
        if (strategy == PrivacyModeLogic.AuthStrategy.API30_BIOMETRIC_OR_CRED && Build.VERSION.SDK_INT >= 30) {
            return Api30.authenticate(act, title, subtitle, cb);
        }
        if (strategy == PrivacyModeLogic.AuthStrategy.API29_BIOMETRIC_OR_CRED) {
            return Api29.authenticateBiometricOrCred(act, title, subtitle, cb);
        }
        return null;
    }

    /** Builds the API 29 PIN/pattern/password fallback confirmation Intent (returns null if unavailable). */
    public static Intent createApi29CredentialIntent(Context ctx, String title, String subtitle) {
        if (ctx == null) return null;
        try {
            return Api29.createConfirmCredentialIntent(ctx, title, subtitle);
        } catch (Throwable t) {
            Log.w(TAG, "createConfirmDeviceCredentialIntent failed: " + t.getMessage());
            return null;
        }
    }

    /** Completes a bridged API 29 {@link #requireSensitiveAuth} request hosted by {@link PrivacyLockActivity}. */
    public static void completePendingSensitiveAuth(int requestId, boolean success) {
        finishExternalIntentGrace();
        if (requestId <= 0) return;
        PendingAuth pending = PENDING_AUTH_REQUESTS.remove(requestId);
        if (pending == null) return;
        Runnable target = success ? pending.onAuthed : pending.onCanceled;
        if (target != null) {
            runOnMain(target);
        }
    }

    public static boolean isBiometricFallbackError(int errorCode) {
        return errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS
            || errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
            || errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE;
    }

    /* ======================== INTERNAL HELPERS ======================== */

    private static void launchApi29SensitiveAuthBridge(Activity act, String title, String subtitle,
                                                       Runnable onAuthed, Runnable onCanceled) {
        int reqId = AUTH_REQ_SEQ.getAndIncrement();
        PENDING_AUTH_REQUESTS.put(reqId, new PendingAuth(onAuthed, onCanceled));
        beginExternalIntentGrace();
        Intent i = new Intent(act, PrivacyLockActivity.class);
        i.putExtra(PrivacyLockActivity.EXTRA_AUTH_REQUEST_ID, reqId);
        i.putExtra(PrivacyLockActivity.EXTRA_AUTH_TITLE, title);
        i.putExtra(PrivacyLockActivity.EXTRA_AUTH_SUBTITLE, subtitle);
        try {
            act.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to launch API 29 auth bridge: " + t.getMessage());
            PENDING_AUTH_REQUESTS.remove(reqId);
            clearExternalIntentGrace();
            if (onCanceled != null) runOnMain(onCanceled);
        }
    }

    private static void handleTrackedActivityStopped(Activity act, boolean changingConfigurations) {
        boolean deviceSecure = isDeviceSecure(act);
        boolean changed;
        boolean nowLocked;
        synchronized (LOCK) {
            changed = STATE.onActivityStopped(
                SystemClock.elapsedRealtime(), appLockEnabled, relockTimeoutMs,
                deviceSecure, changingConfigurations);
            nowLocked = STATE.locked;
            lockedSnapshot = nowLocked;
            hostForeground = STATE.startedActivities > 0;
        }
        if (changed) {
            onLockStateTransition(nowLocked);
        }
    }

    private static void onScreenOff(Context ctx) {
        Context effective = ctx != null ? ctx.getApplicationContext() : appCtx;
        boolean deviceSecure = isDeviceSecure(effective);
        boolean changed;
        boolean nowLocked;
        synchronized (LOCK) {
            changed = STATE.onScreenOff(appLockEnabled, lockOnScreenOffEnabled, deviceSecure);
            nowLocked = STATE.locked;
            lockedSnapshot = nowLocked;
        }
        if (changed) {
            onLockStateTransition(nowLocked);
        }
    }

    private static void onLockStateTransition(boolean nowLocked) {
        onLockStateTransition(nowLocked, null);
    }

    private static void onLockStateTransition(boolean nowLocked, PrivacyLockActivity excludeFinish) {
        Context ctx = appCtx;
        if (ctx != null) {
            OronixDocumentsProvider.notifyRootsChanged(ctx);
        }
        if (!nowLocked) {
            finishResidualLockActivities(excludeFinish);
        }
        dispatchPrivacyStateToListeners(nowLocked);
    }

    private static void finishResidualLockActivities(PrivacyLockActivity exclude) {
        runOnMain(() -> {
            List<PrivacyLockActivity> list = new ArrayList<>(LOCK_ACTIVITIES.keySet());
            for (PrivacyLockActivity act : list) {
                if (act != null && act != exclude && !act.isFinishing() && !act.isDestroyed()) {
                    act.finishOnExternalUnlock();
                }
            }
        });
    }

    private static void dispatchPrivacyStateToListeners(boolean locked) {
        runOnMain(() -> {
            WaylandTaskController.refreshBalNotifications();
            for (Listener l : LISTENERS) {
                try {
                    l.onPrivacyStateChanged(locked);
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void launchLockScreenOn(Activity host) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return;
        try {
            Intent i = new Intent(host, PrivacyLockActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            host.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to launch PrivacyLockActivity: " + t.getMessage());
        }
    }

    private static void syncScreenOffReceiver(Context ctx) {
        synchronized (RECEIVER_LOCK) {
            if (appLockEnabled) {
                registerScreenOffReceiverLocked(ctx);
            } else {
                unregisterScreenOffReceiverLocked();
            }
        }
    }

    private static void registerScreenOffReceiverLocked(Context ctx) {
        if (screenOffReceiverRegistered || ctx == null) return;
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(SCREEN_OFF_RECEIVER, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiverLegacy(ctx, SCREEN_OFF_RECEIVER, filter);
            }
            screenOffReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "registerScreenOffReceiver failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private static void registerReceiverLegacy(Context ctx, BroadcastReceiver r, IntentFilter f) {
        ctx.registerReceiver(r, f);
    }

    private static void unregisterScreenOffReceiverLocked() {
        if (!screenOffReceiverRegistered || appCtx == null) return;
        screenOffReceiverRegistered = false;
        try {
            appCtx.unregisterReceiver(SCREEN_OFF_RECEIVER);
        } catch (Throwable ignored) {}
    }

    private static void runOnMain(Runnable r) {
        if (r == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            MAIN.post(r);
        }
    }

    /* ======================== API-SCOPED PLATFORM BIOMETRIC BRIDGES ======================== */

    private static final class Api30 {
        private static final int AUTH_MASK =
            BiometricManager.Authenticators.BIOMETRIC_WEAK
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

        static int canAuthenticate(Context ctx) {
            BiometricManager bm = ctx.getSystemService(BiometricManager.class);
            return bm != null ? bm.canAuthenticate(AUTH_MASK) : PrivacyModeLogic.BIO_ERROR_NO_HARDWARE;
        }

        static CancellationSignal authenticate(Activity act, String title, String subtitle,
                                               BiometricPrompt.AuthenticationCallback cb) {
            CancellationSignal cancel = new CancellationSignal();
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(act)
                .setTitle(title != null ? title : "")
                .setAllowedAuthenticators(AUTH_MASK);
            if (subtitle != null && !subtitle.isEmpty()) {
                b.setSubtitle(subtitle);
            }
            b.build().authenticate(cancel, act.getMainExecutor(), cb);
            return cancel;
        }
    }

    private static final class Api29 {
        @SuppressWarnings("deprecation")
        static int canAuthenticate(Context ctx) {
            BiometricManager bm = ctx.getSystemService(BiometricManager.class);
            return bm != null ? bm.canAuthenticate() : PrivacyModeLogic.BIO_ERROR_NO_HARDWARE;
        }

        @SuppressWarnings("deprecation")
        static CancellationSignal authenticateBiometricOrCred(Activity act, String title, String subtitle,
                                                              BiometricPrompt.AuthenticationCallback cb) {
            CancellationSignal cancel = new CancellationSignal();
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(act)
                .setTitle(title != null ? title : "")
                .setDeviceCredentialAllowed(true);
            if (subtitle != null && !subtitle.isEmpty()) {
                b.setSubtitle(subtitle);
            }
            b.build().authenticate(cancel, act.getMainExecutor(), cb);
            return cancel;
        }

        @SuppressWarnings("deprecation")
        static Intent createConfirmCredentialIntent(Context ctx, String title, String subtitle) {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null ? km.createConfirmDeviceCredentialIntent(title, subtitle) : null;
        }
    }
}
