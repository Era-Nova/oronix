package today.honkai.oronix.api;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PrefsStore;

/**
 * Main-app Binder IPC client for the standalone zero-network
 * {@code today.honkai.oronix.api} companion APK.
 *
 * Zero-wake guarantee: {@code bindService()} is NEVER called unless
 * {@link PrefsStore#isApiBridgeEnabled(Context)} is {@code true} AND the companion APK is
 * installed, enabled, holds an exclusive application UID, and matches Oronix's single-signer
 * SHA-256 certificate.
 */
public final class ApiBridgeClient {
    private static final String LOG_SOURCE = "ApiBridge";
    private static final long IDLE_UNBIND_DELAY_MS = 5_000L;
    private static final int MAX_REBIND_ATTEMPTS = 3;
    private static final long REBIND_BASE_DELAY_MS = 250L;
    private static final long DEFAULT_BIND_WAIT_MS = 2_500L;

    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        DISABLED_IN_ORONIX,
        COMPANION_DISABLED,
        CONNECTING,
        CONNECTED
    }

    public interface Listener {
        void onApiBridgeUpdated();
    }

    public interface CallListener {
        void onEvent(int eventType, String jsonPayload);

        /**
         * Delivers a terminal call result. Implementations take ownership of {@code outPfd}
         * (when non-null) and MUST close it unconditionally.
         */
        void onResult(int resultCode, String jsonPayload, ParcelFileDescriptor outPfd);
    }

    public static final class StatusSnapshot {
        public final CompanionState state;
        public final boolean installed;
        public final boolean signatureValid;
        public final boolean packageDisabled;
        public final boolean enabledInOronix;
        public final boolean bound;
        public final int protocolVersion;
        public final int statusFlags;
        public final int domainPolicyPacked;
        public final int activeCalls;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean packageDisabled,
                boolean enabledInOronix,
                boolean bound,
                int protocolVersion,
                int statusFlags,
                int domainPolicyPacked,
                int activeCalls) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.packageDisabled = packageDisabled;
            this.enabledInOronix = enabledInOronix;
            this.bound = bound;
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
            this.domainPolicyPacked = domainPolicyPacked;
            this.activeCalls = activeCalls;
        }
    }

    public static final class InvokeHandle {
        public final int callId;
        public final int sessionToken;

        private final ApiBridgeClient client;
        private final ApiBridgeProtocol.ServiceProxy proxy;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        InvokeHandle(
                ApiBridgeClient client,
                ApiBridgeProtocol.ServiceProxy proxy,
                int sessionToken,
                int callId) {
            this.client = client;
            this.proxy = proxy;
            this.sessionToken = sessionToken;
            this.callId = callId;
        }

        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            client.unregisterPendingCall(sessionToken, callId);
            try {
                proxy.cancel(sessionToken, callId);
            } catch (Throwable ignored) {}
        }
    }

    private static final class ActiveSession {
        final ApiBridgeProtocol.ServiceProxy proxy;
        final IBinder binder;
        final int sessionToken;
        final int protocolVersion;
        final int companionUid;

        ActiveSession(
                ApiBridgeProtocol.ServiceProxy proxy,
                IBinder binder,
                int sessionToken,
                int protocolVersion,
                int companionUid) {
            this.proxy = proxy;
            this.binder = binder;
            this.sessionToken = sessionToken;
            this.protocolVersion = protocolVersion;
            this.companionUid = companionUid;
        }
    }

    private static final class PendingCall {
        final int sessionToken;
        final int callId;
        final ApiHostPolicy hostPolicy;
        final CallListener listener;
        final AtomicBoolean terminal = new AtomicBoolean(false);

        PendingCall(int sessionToken, int callId, ApiHostPolicy hostPolicy, CallListener listener) {
            this.sessionToken = sessionToken;
            this.callId = callId;
            this.hostPolicy = ApiHostPolicy.orFailClosed(hostPolicy);
            this.listener = listener;
        }

        void deliverEvent(int eventType, String jsonPayload) {
            if (terminal.get()) return;
            try {
                listener.onEvent(eventType, jsonPayload != null ? jsonPayload : "{}");
            } catch (Throwable ignored) {}
        }

        void deliverResult(int resultCode, String jsonPayload, ParcelFileDescriptor outPfd) {
            if (!terminal.compareAndSet(false, true)) {
                ApiBridgeProtocol.closeQuietly(outPfd);
                return;
            }
            try {
                listener.onResult(resultCode, jsonPayload != null ? jsonPayload : "", outPfd);
            } catch (Throwable ignored) {
                ApiBridgeProtocol.closeQuietly(outPfd);
            }
        }
    }

    private static final ApiBridgeClient INSTANCE = new ApiBridgeClient();

    public static ApiBridgeClient getInstance() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ipcExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Oronix-ApiBridge-IPC");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicInteger activeConsumers = new AtomicInteger(0);
    private final AtomicInteger callIdSeq = new AtomicInteger(0);

    private final Object sessionLock = new Object();
    private volatile ActiveSession activeSession;
    private volatile boolean bindTerminalFailure = false;

    private final Object stateLock = new Object();
    private volatile int lastProtocolVersion = 0;
    private volatile int lastStatusFlags = 0;
    private volatile int lastDomainPolicyPacked = 0;

    private final Object callsLock = new Object();
    private final Map<Long, PendingCall> pendingCalls = new HashMap<>();

    private volatile Context appCtx;
    private boolean bindRequested = false;
    private volatile int bindGen = 0;
    private int rebindAttempts = 0;
    private IBinder serviceBinder;
    private IBinder.DeathRecipient serviceDeathRecipient;
    private volatile int boundCompanionUid = -1;
    private volatile int verifiedCallbackUid = -1;

    private final Runnable idleUnbindTask = this::unbindIfIdleMain;
    private final Runnable rebindTask = this::rebindIfNeededMain;

    private final ApiBridgeProtocol.CallbackStub callbackStub = new ApiBridgeProtocol.CallbackStub() {
        @Override
        protected boolean isCallerAuthorized(int callingUid) {
            int expected = boundCompanionUid;
            if (!CompanionPackageVerifier.isApplicationUid(expected) || callingUid != expected) {
                return false;
            }
            if (verifiedCallbackUid == callingUid) {
                return true;
            }
            Context ctx = appCtx;
            if (ctx != null && ApiBridgeVerifier.verifyPeer(ctx, callingUid, ApiBridgeLogic.COMPANION_PACKAGE)) {
                verifiedCallbackUid = callingUid;
                return true;
            }
            return false;
        }

        @Override
        protected void onStateChanged(int tok, int statusFlags, int domainPolicyPacked) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) return;
            boolean changed;
            synchronized (stateLock) {
                changed = (lastStatusFlags != statusFlags || lastDomainPolicyPacked != domainPolicyPacked);
                lastStatusFlags = statusFlags;
                lastDomainPolicyPacked = domainPolicyPacked;
            }
            if (changed) {
                notifyListeners();
            }
        }

        @Override
        protected void onEvent(int tok, int callId, int eventType, String jsonPayload) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) return;
            PendingCall pc;
            synchronized (callsLock) {
                pc = pendingCalls.get(makeCallKey(tok, callId));
            }
            if (pc != null) {
                if (eventType == ApiBridgeLogic.EVENT_ACTION_REQUIRED) {
                    maybeLaunchActionActivity(jsonPayload, pc.hostPolicy);
                }
                pc.deliverEvent(eventType, jsonPayload);
            }
        }

        @Override
        protected void onResult(
                int tok,
                int callId,
                int resultCode,
                String jsonPayload,
                ParcelFileDescriptor outPfd) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) {
                ApiBridgeProtocol.closeQuietly(outPfd);
                return;
            }
            PendingCall pc;
            boolean emptyAfter;
            synchronized (callsLock) {
                pc = pendingCalls.remove(makeCallKey(tok, callId));
                emptyAfter = pendingCalls.isEmpty();
            }
            if (pc != null) {
                pc.deliverResult(resultCode, jsonPayload, outPfd);
            } else {
                ApiBridgeProtocol.closeQuietly(outPfd);
            }
            if (emptyAfter && activeConsumers.get() == 0 && listeners.isEmpty()) {
                mainHandler.post(ApiBridgeClient.this::scheduleIdleUnbindIfUnusedMain);
            }
        }
    };

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            onServiceConnectedMain(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            onTransportLostMain("disconnected");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            recoverFromTransportErrorMain("binding_died");
        }

        @Override
        public void onNullBinding(ComponentName name) {
            markTerminalFailure();
            onTransportLostMain("null_binding");
            unbindNowMain(false);
        }
    };

    private ApiBridgeClient() {}

    public void acquireConsumer(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        activeConsumers.incrementAndGet();
        runOnMain(() -> {
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (appCtx != null && shouldBindToCompanion(appCtx)) {
                ensureBoundMain(appCtx);
            }
        });
    }

    public void releaseConsumer() {
        int left = activeConsumers.updateAndGet(v -> v > 0 ? v - 1 : 0);
        if (left == 0) {
            runOnMain(this::scheduleIdleUnbindIfUnusedMain);
        }
    }

    public void addListener(Context ctx, Listener listener) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        runOnMain(() -> {
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (appCtx != null && shouldBindToCompanion(appCtx)) {
                ensureBoundMain(appCtx);
            }
        });
    }

    public void removeListener(Listener listener) {
        if (listener == null) return;
        listeners.remove(listener);
        runOnMain(this::scheduleIdleUnbindIfUnusedMain);
    }

    public void onConfigChanged(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            rebindAttempts = 0;
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                clearCachedState();
                notifyListeners();
                return;
            }
            ActiveSession s = activeSession;
            if (s != null) {
                scheduleRefreshInternal(bindGen, s.sessionToken);
            } else if (activeConsumers.get() > 0 || !listeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyListeners();
            }
        });
    }

    public void refreshStatus(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            rebindAttempts = 0;
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                clearCachedState();
                notifyListeners();
                return;
            }
            ActiveSession s = activeSession;
            if (s != null) {
                scheduleRefreshInternal(bindGen, s.sessionToken);
            } else if (activeConsumers.get() > 0 || !listeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyListeners();
            }
        });
    }

    /**
     * Pure read-only status snapshot: inspects local preference, companion package signature,
     * and cached session state without ever waking or binding the companion service.
     */
    public StatusSnapshot getStatusSnapshot(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appCtx;
        boolean enabledInOronix = c != null && PrefsStore.isApiBridgeEnabled(c);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false, 0, 0, 0, 0);
        }
        CompanionPackageVerifier.VerifiedPackage vp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                c, ApiBridgeLogic.COMPANION_PACKAGE, 0, false);
        boolean installed = vp.status != CompanionPackageVerifier.Status.NOT_INSTALLED
            && vp.status != CompanionPackageVerifier.Status.INVALID_ARGS;
        boolean sigValid = vp.isOk();
        boolean packageDisabled = installed && vp.applicationInfo != null
            && !CompanionPackageVerifier.isPackageEnabled(
                c.getPackageManager(), ApiBridgeLogic.COMPANION_PACKAGE, vp.applicationInfo);

        ActiveSession s = activeSession;
        boolean bound = s != null && enabledInOronix && sigValid && !packageDisabled;
        int proto;
        int sf;
        int pol;
        synchronized (stateLock) {
            proto = bound ? lastProtocolVersion : 0;
            sf = bound ? lastStatusFlags : 0;
            pol = bound ? lastDomainPolicyPacked : 0;
        }
        int activeCalls = bound ? ApiBridgeLogic.unpackActiveCalls(sf) : 0;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabledInOronix) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (packageDisabled) {
            state = CompanionState.COMPANION_DISABLED;
        } else if (bound) {
            if ((sf & ApiBridgeLogic.STATUS_GLOBAL_ENABLED) == 0) {
                state = CompanionState.COMPANION_DISABLED;
            } else if ((sf & ApiBridgeLogic.STATUS_SERVICE_READY) != 0) {
                state = CompanionState.CONNECTED;
            } else {
                state = CompanionState.CONNECTING;
            }
        } else {
            state = CompanionState.CONNECTING;
        }

        return new StatusSnapshot(
            state, installed, sigValid, packageDisabled, enabledInOronix, bound,
            proto, sf, pol, activeCalls);
    }

    /**
     * Blocking helper for off-UI callers (such as {@link ApiServer} handling {@code system.status})
     * that binds when enabled and queries fresh {@code TX_GET_STATUS} before returning a snapshot.
     */
    public StatusSnapshot refreshStatusBlocking(Context ctx, long bindTimeoutMs) {
        Context c = resolveCtx(ctx);
        if (c == null || !PrefsStore.isApiBridgeEnabled(c)) {
            return getStatusSnapshot(c);
        }
        ActiveSession s = awaitSessionBlocking(c, bindTimeoutMs > 0L ? bindTimeoutMs : DEFAULT_BIND_WAIT_MS);
        if (s != null) {
            try {
                ApiBridgeProtocol.StatusReply rep = s.proxy.getStatus();
                if (rep != null && activeSession == s) {
                    synchronized (stateLock) {
                        lastProtocolVersion = rep.protocolVersion;
                        lastStatusFlags = rep.statusFlags;
                        lastDomainPolicyPacked = rep.domainPolicyPacked;
                    }
                }
            } catch (RemoteException | RuntimeException e) {
                mainHandler.post(() -> {
                    if (activeSession == s) {
                        recoverFromTransportErrorMain("get_status_failed");
                    }
                });
            }
        }
        return getStatusSnapshot(c);
    }

    /**
     * Asynchronously invokes a companion API method.
     *
     * <p>Ownership &amp; concurrency guarantees:
     * <ul>
     *   <li>{@code inPfd} (when non-null) is unconditionally closed in {@code finally} on every
     *       path once Binder duplicates it into the transaction buffer.</li>
     *   <li>{@code listener} is registered BEFORE issuing {@code TX_INVOKE} so immediate callbacks
     *       never race, and receives at-most-once terminal {@link CallListener#onResult}.</li>
     *   <li>Must NOT be called on the main thread when binding may be needed.</li>
     * </ul>
     */
    public InvokeHandle invokeAsync(
            Context ctx,
            int invokeFlags,
            String method,
            String paramsJson,
            ParcelFileDescriptor inPfd,
            long bindWaitMs,
            ApiHostPolicy hostPolicy,
            CallListener listener) {
        try {
            if (listener == null) {
                return null;
            }
            if (!ApiBridgeLogic.isValidMethodName(method)) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid method name");
                return null;
            }
            Context c = resolveCtx(ctx);
            if (c == null || !PrefsStore.isApiBridgeEnabled(c)) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "API Bridge disabled in Oronix");
                return null;
            }
            CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(c);
            if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                    || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_SECURITY, "Companion signature verification failed");
                return null;
            }
            if (!vp.isOk()) {
                String msg = (vp.status == CompanionPackageVerifier.Status.NOT_INSTALLED)
                    ? "Oronix API companion not installed"
                    : "Oronix API companion disabled";
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, msg);
                return null;
            }

            long waitMs = bindWaitMs > 0L ? bindWaitMs : DEFAULT_BIND_WAIT_MS;
            ActiveSession s = awaitSessionBlocking(c, waitMs);
            if (s == null) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "Companion service unavailable");
                return null;
            }

            int callId = allocateCallId();
            long callKey = makeCallKey(s.sessionToken, callId);
            PendingCall pending = new PendingCall(s.sessionToken, callId, hostPolicy, listener);
            boolean registered = false;
            synchronized (callsLock) {
                if (activeSession == s) {
                    pendingCalls.put(callKey, pending);
                    registered = true;
                }
            }
            if (!registered) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "Companion session disconnected");
                return null;
            }

            int acceptCode;
            try {
                acceptCode = s.proxy.invoke(
                    s.sessionToken,
                    callId,
                    invokeFlags,
                    method,
                    paramsJson != null ? paramsJson : "{}",
                    inPfd);
            } catch (RemoteException | RuntimeException e) {
                PendingCall removed;
                synchronized (callsLock) {
                    removed = pendingCalls.remove(callKey);
                }
                mainHandler.post(() -> {
                    if (activeSession == s) {
                        recoverFromTransportErrorMain("invoke_failed");
                    }
                });
                if (removed != null) {
                    removed.deliverResult(
                        ApiBridgeLogic.ERR_DISABLED,
                        ApiBridgeLogic.buildErrorJson(ApiBridgeLogic.ERR_DISABLED, "Companion IPC failed"),
                        null);
                }
                return null;
            }

            if (acceptCode != ApiBridgeLogic.INVOKE_ACCEPTED) {
                PendingCall removed;
                synchronized (callsLock) {
                    removed = pendingCalls.remove(callKey);
                }
                if (removed != null) {
                    removed.deliverResult(
                        acceptCode,
                        ApiBridgeLogic.buildErrorJson(acceptCode, ApiBridgeLogic.resultCodeName(acceptCode)),
                        null);
                }
                return null;
            }

            return new InvokeHandle(this, s.proxy, s.sessionToken, callId);
        } finally {
            ApiBridgeProtocol.closeQuietly(inPfd);
        }
    }

    private void unregisterPendingCall(int sessionToken, int callId) {
        boolean emptyAfter;
        synchronized (callsLock) {
            pendingCalls.remove(makeCallKey(sessionToken, callId));
            emptyAfter = pendingCalls.isEmpty();
        }
        if (emptyAfter && activeConsumers.get() == 0 && listeners.isEmpty()) {
            mainHandler.post(this::scheduleIdleUnbindIfUnusedMain);
        }
    }

    private void maybeLaunchActionActivity(String eventJson, ApiHostPolicy hostPolicy) {
        String actionToken = ApiServerLogic.extractActionToken(eventJson);
        if (actionToken == null) {
            return;
        }
        if (!hostPolicy.isHostForeground()) {
            return;
        }
        Context ctx = appCtx;
        if (ctx == null || !shouldBindToCompanion(ctx)) {
            return;
        }
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                ApiBridgeLogic.COMPANION_PACKAGE,
                ApiBridgeLogic.ACTION_ACTIVITY_CLASS));
            intent.putExtra(ApiBridgeLogic.EXTRA_ACTION_TOKEN, actionToken);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable t) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to launch companion action UI: " + t.getClass().getSimpleName());
        }
    }

    private int allocateCallId() {
        int id = callIdSeq.incrementAndGet();
        if (id == 0) {
            id = callIdSeq.incrementAndGet();
        }
        return id;
    }

    private static long makeCallKey(int sessionToken, int callId) {
        return (((long) sessionToken) << 32) | (callId & 0xFFFFFFFFL);
    }

    private static void deliverImmediateError(CallListener listener, int code, String message) {
        try {
            listener.onResult(code, ApiBridgeLogic.buildErrorJson(code, message), null);
        } catch (Throwable ignored) {}
    }

    private Context resolveCtx(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            appCtx = app;
            return app;
        }
        return appCtx;
    }

    private ActiveSession awaitSessionBlocking(Context ctx, long timeoutMs) {
        if (ctx == null || !shouldBindToCompanion(ctx)) {
            return null;
        }
        ActiveSession cur = activeSession;
        if (cur != null) return cur;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null;
        }
        synchronized (sessionLock) {
            bindTerminalFailure = false;
        }
        mainHandler.post(() -> {
            appCtx = ctx;
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (shouldBindToCompanion(ctx)) {
                ensureBoundMain(ctx);
            } else {
                markTerminalFailure();
            }
        });
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMs));
        synchronized (sessionLock) {
            while (activeSession == null && !bindTerminalFailure) {
                long remNs = deadline - System.nanoTime();
                if (remNs <= 0L) break;
                long waitMs = remNs / 1_000_000L;
                int waitNs = (int) (remNs % 1_000_000L);
                try {
                    sessionLock.wait(waitMs, waitNs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return activeSession;
        }
    }

    private static CompanionPackageVerifier.VerifiedPackage verifyCompanionEnabled(Context ctx) {
        return CompanionPackageVerifier.verifySameSignaturePackage(
            ctx, ApiBridgeLogic.COMPANION_PACKAGE, 0, true);
    }

    private boolean shouldBindToCompanion(Context ctx) {
        if (ctx == null) return false;
        if (!PrefsStore.isApiBridgeEnabled(ctx)) return false;
        return verifyCompanionEnabled(ctx).isOk();
    }

    private boolean hasPendingCalls() {
        synchronized (callsLock) {
            return !pendingCalls.isEmpty();
        }
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private void ensureBoundMain(Context ctx) {
        mainHandler.removeCallbacks(rebindTask);
        if (bindRequested) return;
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
        if (!vp.isOk()) {
            markTerminalFailure();
            return;
        }
        boundCompanionUid = vp.uid;
        verifiedCallbackUid = -1;
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(
            ApiBridgeLogic.COMPANION_PACKAGE, ApiBridgeLogic.IPC_SERVICE_CLASS));
        try {
            boolean ok = ctx.bindService(intent, serviceConn, Context.BIND_AUTO_CREATE);
            bindRequested = ok;
            if (ok) {
                bindGen++;
            } else {
                boundCompanionUid = -1;
                markTerminalFailure();
            }
            notifyListeners();
        } catch (Throwable t) {
            bindRequested = false;
            boundCompanionUid = -1;
            markTerminalFailure();
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "bindService failed: " + t.getClass().getSimpleName());
        }
    }

    private void onServiceConnectedMain(IBinder service) {
        final Context ctx = appCtx;
        if (ctx == null || !bindRequested || service == null) {
            markTerminalFailure();
            unbindNowMain(false);
            return;
        }
        final int expectedUid = boundCompanionUid;
        verifiedCallbackUid = -1;
        final int gen = ++bindGen;

        ipcExec.execute(() -> {
            if (gen != bindGen) return;
            CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
            if (!vp.isOk() || vp.uid != expectedUid) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Rejected companion connection: signature verification failed");
                    markTerminalFailure();
                    unbindNowMain(false);
                    notifyListeners();
                });
                return;
            }
            if (gen != bindGen) return;

            ApiBridgeProtocol.ServiceProxy proxy = new ApiBridgeProtocol.ServiceProxy(service);
            ApiBridgeProtocol.RegisterReply rep;
            try {
                rep = proxy.registerSession(ApiBridgeLogic.PROTOCOL_VERSION, callbackStub);
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "registerSession failed: " + t.getClass().getSimpleName());
                    recoverFromTransportErrorMain("register_failed");
                });
                return;
            }

            if (rep == null || rep.protocolVersion != ApiBridgeLogic.PROTOCOL_VERSION || rep.sessionToken <= 0) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Companion rejected session registration");
                    markTerminalFailure();
                    unbindNowMain(false);
                    notifyListeners();
                });
                return;
            }

            mainHandler.post(() -> completeSessionRegistrationMain(gen, vp.uid, service, proxy, rep));
        });
    }

    private void completeSessionRegistrationMain(
            int gen,
            int uid,
            IBinder service,
            ApiBridgeProtocol.ServiceProxy proxy,
            ApiBridgeProtocol.RegisterReply rep) {
        if (gen != bindGen || !bindRequested || appCtx == null) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            return;
        }
        if (!shouldBindToCompanion(appCtx)) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            markTerminalFailure();
            unbindNowMain(false);
            notifyListeners();
            return;
        }

        unlinkServiceDeathMain();
        IBinder.DeathRecipient dr = () -> mainHandler.post(() -> {
            if (serviceBinder == service) {
                recoverFromTransportErrorMain("binder_died");
            }
        });
        try {
            service.linkToDeath(dr, 0);
        } catch (RemoteException | RuntimeException dead) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            recoverFromTransportErrorMain("dead_on_connect");
            return;
        }

        boundCompanionUid = uid;
        serviceBinder = service;
        serviceDeathRecipient = dr;
        rebindAttempts = 0;

        synchronized (stateLock) {
            lastProtocolVersion = rep.protocolVersion;
            lastStatusFlags = rep.statusFlags;
            lastDomainPolicyPacked = rep.domainPolicyPacked;
        }
        synchronized (sessionLock) {
            activeSession = new ActiveSession(proxy, service, rep.sessionToken, rep.protocolVersion, uid);
            bindTerminalFailure = false;
            sessionLock.notifyAll();
        }
        scheduleIdleUnbindIfUnusedMain();
        notifyListeners();
    }

    private void scheduleRefreshInternal(int gen, int tok) {
        ipcExec.execute(() -> {
            ActiveSession s = activeSession;
            if (s == null || gen != bindGen || tok != s.sessionToken) return;
            try {
                ApiBridgeProtocol.StatusReply rep = s.proxy.getStatus();
                if (rep == null || gen != bindGen || activeSession != s) return;
                synchronized (stateLock) {
                    lastProtocolVersion = rep.protocolVersion;
                    lastStatusFlags = rep.statusFlags;
                    lastDomainPolicyPacked = rep.domainPolicyPacked;
                }
                notifyListeners();
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (gen != bindGen || activeSession != s) return;
                    recoverFromTransportErrorMain("refresh_failed");
                });
            }
        });
    }

    private void unregisterQuietlyAsync(ApiBridgeProtocol.ServiceProxy proxy, int tok) {
        if (proxy == null || tok <= 0) return;
        ipcExec.execute(() -> {
            try {
                proxy.unregisterSession(tok);
            } catch (Throwable ignored) {}
        });
    }

    private void recoverFromTransportErrorMain(String reason) {
        onTransportLostMain(reason);
        unbindNowMain(false);
        Context ctx = appCtx;
        if ((activeConsumers.get() > 0 || !listeners.isEmpty())
                && ctx != null
                && shouldBindToCompanion(ctx)
                && rebindAttempts < MAX_REBIND_ATTEMPTS) {
            long delay = REBIND_BASE_DELAY_MS << rebindAttempts;
            rebindAttempts++;
            mainHandler.removeCallbacks(rebindTask);
            mainHandler.postDelayed(rebindTask, delay);
        } else {
            markTerminalFailure();
        }
    }

    private void rebindIfNeededMain() {
        if (bindRequested || appCtx == null) return;
        if (activeConsumers.get() == 0 && listeners.isEmpty()) return;
        if (!shouldBindToCompanion(appCtx)) {
            markTerminalFailure();
            notifyListeners();
            return;
        }
        ensureBoundMain(appCtx);
    }

    private void onTransportLostMain(String reason) {
        ActiveSession prev;
        synchronized (sessionLock) {
            prev = activeSession;
            activeSession = null;
            sessionLock.notifyAll();
        }
        unlinkServiceDeathMain();
        serviceBinder = null;
        verifiedCallbackUid = -1;
        clearCachedState();
        failAllPendingCalls("Companion session lost (" + reason + ")");
        if (prev != null) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Companion session lost (" + reason + ")");
        }
        notifyListeners();
    }

    private void scheduleIdleUnbindIfUnusedMain() {
        if (activeConsumers.get() == 0 && listeners.isEmpty() && !hasPendingCalls()) {
            scheduleIdleUnbindMain();
        }
    }

    private void scheduleIdleUnbindMain() {
        mainHandler.removeCallbacks(idleUnbindTask);
        if (bindRequested) {
            mainHandler.postDelayed(idleUnbindTask, IDLE_UNBIND_DELAY_MS);
        }
    }

    private void cancelIdleUnbindMain() {
        mainHandler.removeCallbacks(idleUnbindTask);
    }

    private void unbindIfIdleMain() {
        if (activeConsumers.get() > 0 || !listeners.isEmpty() || hasPendingCalls()) return;
        unbindNowMain(true);
    }

    private void unbindNowMain(boolean sendUnregister) {
        cancelIdleUnbindMain();
        mainHandler.removeCallbacks(rebindTask);
        bindGen++;
        ActiveSession prev;
        synchronized (sessionLock) {
            prev = activeSession;
            activeSession = null;
            sessionLock.notifyAll();
        }
        if (sendUnregister && prev != null) {
            unregisterQuietlyAsync(prev.proxy, prev.sessionToken);
        }
        unlinkServiceDeathMain();
        serviceBinder = null;
        boundCompanionUid = -1;
        verifiedCallbackUid = -1;
        clearCachedState();
        failAllPendingCalls("Companion service disconnected");
        if (bindRequested && appCtx != null) {
            bindRequested = false;
            try {
                appCtx.unbindService(serviceConn);
            } catch (Throwable ignored) {}
        } else {
            bindRequested = false;
        }
    }

    private void unlinkServiceDeathMain() {
        if (serviceBinder != null && serviceDeathRecipient != null) {
            try {
                serviceBinder.unlinkToDeath(serviceDeathRecipient, 0);
            } catch (Throwable ignored) {}
        }
        serviceDeathRecipient = null;
    }

    private void clearCachedState() {
        synchronized (stateLock) {
            lastProtocolVersion = 0;
            lastStatusFlags = 0;
            lastDomainPolicyPacked = 0;
        }
    }

    private void markTerminalFailure() {
        synchronized (sessionLock) {
            bindTerminalFailure = true;
            sessionLock.notifyAll();
        }
    }

    private void failAllPendingCalls(String message) {
        List<PendingCall> snapshot;
        synchronized (callsLock) {
            if (pendingCalls.isEmpty()) return;
            snapshot = new ArrayList<>(pendingCalls.values());
            pendingCalls.clear();
        }
        String errJson = ApiBridgeLogic.buildErrorJson(ApiBridgeLogic.ERR_DISABLED, message);
        for (PendingCall pc : snapshot) {
            pc.deliverResult(ApiBridgeLogic.ERR_DISABLED, errJson, null);
        }
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try {
                l.onApiBridgeUpdated();
            } catch (Throwable ignored) {}
        }
    }
}
