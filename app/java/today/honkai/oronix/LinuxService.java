package today.honkai.oronix;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import today.honkai.oronix.api.ApiBridgeClient;
import today.honkai.oronix.api.ApiServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.AudioFocusController;
import today.honkai.oronix.platform.AudioFocusLogic;
import today.honkai.oronix.platform.PlatformPrefs;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.TerminalSessionManager;
import today.honkai.oronix.platform.WakeLockController;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.usb.UsbBridgeClient;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageManager;

/**
 * Android foreground {@link Service} that serializes instance commands and coordinates
 * notifications, audio, wake locks and companion bridge policies.
 */
public final class LinuxService extends Service {
    private static final String TAG = "Oronix";

    private static final String ACTION_START = "today.honkai.oronix.START_INSTANCE";
    private static final String ACTION_STOP = "today.honkai.oronix.STOP_INSTANCE";
    private static final String ACTION_RESTART = "today.honkai.oronix.RESTART_INSTANCE";
    private static final String ACTION_STOP_ALL = "today.honkai.oronix.STOP_ALL";
    private static final String ACTION_LAUNCH_APP = "today.honkai.oronix.LAUNCH_APP";
    private static final String ACTION_RESTORE_AUDIO = "today.honkai.oronix.RESTORE_AUDIO";
    private static final String ACTION_DISABLE_MIC = "today.honkai.oronix.DISABLE_MIC";
    private static final String ACTION_DISABLE_USB = "today.honkai.oronix.DISABLE_USB";
    private static final String ACTION_DISABLE_API = "today.honkai.oronix.DISABLE_API";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_APP_KEY = "app_key";
    private static final String EXTRA_LAUNCH_TOKEN = "launch_token";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile LinuxService instance;
    private static volatile boolean micFgsDeferred;

    private final WakeLockController wakeLocks = new WakeLockController();
    private final AudioFocusController audioFocus = new AudioFocusController();
    private final PrivacyController.Listener privacyListener = this::onPrivacyStateChanged;
    private final PulseServer.ActiveStreamsListener recordStreamsListener = this::onRecordStreamsChanged;
    private final UsbServer.StatusListener usbStatusListener = this::onUsbStatusChanged;
    private final ApiServer.StatusListener apiStatusListener = this::onApiStatusChanged;
    private ExecutorService worker;
    private volatile boolean destroyed;
    private int inFlightCommands;
    private int latestStartId;

    /* ---------------- Service runtime controllers ---------------- */

    public static void setAudioFocusPolicy(Context ctx, String policy) {
        PlatformPrefs.setAudioFocusPolicy(ctx, policy);
        LinuxService svc = instance;
        if (svc != null && !svc.destroyed) svc.audioFocus.onPolicyChanged();
    }

    public static void setMicEnabled(Context ctx, boolean enabled) {
        PrefsStore.setMicEnabled(ctx, enabled);
        syncMicPolicy(ctx);
    }

    public static void setMicPreset(Context ctx, String preset) {
        PlatformPrefs.setMicPreset(ctx, preset);
        syncMicPolicy(ctx);
    }

    public static boolean isMicFgsDeferred() {
        return micFgsDeferred;
    }

    /** Serialize permission changes, foreground transitions and Pulse publication on main. */
    public static void syncMicPolicy(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> syncMicPolicy(app));
            return;
        }
        LinuxService svc = instance;
        if (svc == null || svc.destroyed || (SessionManager.runningCount() == 0 && svc.inFlightCommands == 0)) {
            applyMicPolicy(app, PrefsStore.isMicEnabled(app), SystemSettingsIntents.hasRecordAudioPermission(app),
                false, false);
            return;
        }
        try {
            svc.updateForegroundNotif(false);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to update microphone FGS: " + t.getMessage());
        }
    }

    private static void applyMicPolicy(Context ctx, boolean userEnabled, boolean hasPermission,
                                       boolean serviceActive, boolean micFgsGranted) {
        AudioFocusLogic.EffectiveMicState state = AudioFocusLogic.resolveEffectiveMicState(
            userEnabled, hasPermission, serviceActive, micFgsGranted);
        micFgsDeferred = state.fgsDeferred;
        PulseServer.setMicConfig(state.pulseMicEnabled,
            AudioFocusLogic.micPresetNativeCode(PlatformPrefs.getMicPreset(ctx)));
    }

    public static void setKeepCpuAwakeEnabled(Context ctx, boolean enabled) {
        PrefsStore.setKeepCpuAwakeEnabled(ctx, enabled);
        LinuxService svc = instance;
        if (svc == null) {
            WakeLockController.clearHeldWhenNoService();
            SessionManager.notifyStateChanged();
            return;
        }
        svc.wakeLocks.sync(svc, SessionManager.runningCount() > 0);
        MAIN.post(() -> {
            try {
                if (instance == svc && SessionManager.runningCount() > 0) svc.updateForegroundNotif(false);
            } catch (Throwable t) {
                Log.w(TAG, "Wake lock notification update failed: " + t.getMessage());
            }
        });
        SessionManager.notifyStateChanged();
    }

    public static void syncUsbNotifState() {
        LinuxService svc = instance;
        if (svc != null && !svc.destroyed) {
            svc.onUsbStatusChanged();
        }
    }

    /**
     * Canonical global USB Bridge ON/OFF transition used by both Global/Instance Settings and the
     * foreground notification kill-switch, invoking {@link SessionManager#onUsbBridgeDisabled()} or
     * {@link SessionManager#onUsbBridgeReenabled(Context)} exactly once per transition.
     */
    public static void setUsbBridgeEnabled(Context ctx, boolean enabled) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        PrefsStore.setUsbBridgeEnabled(app, enabled);
        UsbBridgeClient.getInstance().onConfigChanged(app);
        if (enabled) {
            UsbServer.onUsbBridgeEnabledChanged(app, true);
            SessionManager.onUsbBridgeReenabled(app);
            if (PrefsStore.isUsbStorageMountEnabled(app) && UsbStorageManager.hasStoragePermission(app)) {
                UsbStorageManager.reconnectAllSessions(app);
                UsbStorageManager.refreshAsync(app);
            }
            UsbBridgeClient.getInstance().refreshDevices(app);
        } else {
            SessionManager.onUsbBridgeDisabled();
            UsbServer.disconnectAllSessions();
            UsbStorageManager.disconnectAllSessions();
        }
        SessionManager.syncUsbSdlHidMarkerAll(app);
        syncUsbNotifState();
    }

    public static void disableUsbNow(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        setUsbBridgeEnabled(app, false);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "UsbServer",
            "USB Bridge disconnected via notification kill-switch");
    }

    public static void syncApiNotifState() {
        LinuxService svc = instance;
        if (svc != null && !svc.destroyed) {
            svc.onApiStatusChanged();
        }
    }

    /**
     * Canonical global API Bridge ON/OFF transition used by both Global/Instance Settings and the
     * foreground notification kill-switch.
     */
    public static void setApiBridgeEnabled(Context ctx, boolean enabled) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        PrefsStore.setApiBridgeEnabled(app, enabled);
        ApiBridgeClient.getInstance().onConfigChanged(app);
        ApiServer.onApiBridgeEnabledChanged(app, enabled);
        if (enabled) {
            ApiBridgeClient.getInstance().refreshStatus(app);
        }
        syncApiNotifState();
    }

    public static void disableApiNow(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        setApiBridgeEnabled(app, false);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "ApiServer",
            "API Bridge disconnected via notification kill-switch");
    }

    private static void dispatchAction(Context ctx, String action, String instanceId, boolean foreground) {
        Intent i = new Intent(ctx, LinuxService.class).setAction(action);
        if (instanceId != null) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        if (foreground) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void startInstance(Context ctx, String instanceId) { dispatchAction(ctx, ACTION_START, instanceId, true); }
    public static void stopInstance(Context ctx, String instanceId) { if (instance != null) dispatchAction(ctx, ACTION_STOP, instanceId, false); }
    public static void restartInstance(Context ctx, String instanceId) { dispatchAction(ctx, ACTION_RESTART, instanceId, true); }
    static void stopAll(Context ctx) { if (instance != null) dispatchAction(ctx, ACTION_STOP_ALL, null, false); }

    public static void launchApp(Context ctx, String instanceId, String appKey, int token) {
        Intent i = new Intent(ctx, LinuxService.class)
            .setAction(ACTION_LAUNCH_APP)
            .putExtra(EXTRA_INSTANCE_ID, instanceId)
            .putExtra(EXTRA_APP_KEY, appKey)
            .putExtra(EXTRA_LAUNCH_TOKEN, token);
        ctx.startForegroundService(i);
    }

    public static void ensureTerminal(Context ctx, String instanceId, Consumer<String> onUrl) {
        Context appCtx = ctx.getApplicationContext();
        if (instance != null && SessionManager.isRunning(instanceId)) {
            MAIN.post(() -> {
                LinuxService cur = instance;
                if (cur != null && !cur.destroyed && SessionManager.isRunning(instanceId)) {
                    boolean queued = cur.enqueueWorkerTask(() -> {
                        SessionManager.InstanceSession sess = SessionManager.getRunningSession(instanceId);
                        if (sess != null) {
                            String url = TerminalSessionManager.ensureSharedTerminal(cur, sess);
                            MAIN.post(() -> onUrl.accept(url));
                        } else {
                            SessionManager.addPendingTerm(instanceId, onUrl);
                            MAIN.post(() -> startInstance(appCtx, instanceId));
                        }
                    }, () -> MAIN.post(() -> onUrl.accept(null)));
                    if (queued) return;
                }
                SessionManager.addPendingTerm(instanceId, onUrl);
                startInstance(appCtx, instanceId);
            });
            return;
        }
        SessionManager.addPendingTerm(instanceId, onUrl);
        startInstance(ctx, instanceId);
    }

    public static void ensureInstanceRunning(Context ctx, String instanceId, Consumer<Boolean> onReady) {
        if (instance != null && SessionManager.isRunning(instanceId)) {
            MAIN.post(() -> onReady.accept(true));
            return;
        }
        SessionManager.addPendingStart(instanceId, onReady);
        startInstance(ctx, instanceId);
    }

    static void refreshLocale(Context ctx) {
        WakeLockController.refreshChannel(ctx);
        LinuxService svc = instance;
        if (svc != null) {
            MAIN.post(() -> {
                try {
                    if (instance == svc) {
                        svc.updateForegroundNotif(false);
                        svc.audioFocus.refreshLocale();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "refreshLocale failed: " + t.getMessage());
                }
            });
        }
    }

    /* ---------------- Service Lifecycle & Command Queue ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        audioFocus.attach(this, ACTION_RESTORE_AUDIO);
        PulseServer.addActiveRecordStreamsListener(recordStreamsListener);
        UsbServer.addStatusListener(usbStatusListener);
        ApiServer.addStatusListener(apiStatusListener);
        syncMicPolicy(this);
        PrivacyController.addListener(privacyListener);
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OronixSvcWorker");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    /** Must be called on the main thread. Returns false without invoking onAbort if shutting down. */
    private boolean enqueueWorkerTask(Runnable task, Runnable onAbort) {
        ExecutorService exec = worker;
        if (destroyed || exec == null || exec.isShutdown()) return false;
        inFlightCommands++;
        Runnable wrapped = () -> {
            try {
                if (!destroyed && instance == this) task.run();
                else if (onAbort != null) onAbort.run();
            } catch (Throwable t) {
                Log.e(TAG, "Service worker command failed", t);
                if (onAbort != null) onAbort.run();
            } finally {
                MAIN.post(this::onCommandFinished);
            }
        };
        try {
            exec.execute(wrapped);
            return true;
        } catch (RejectedExecutionException e) {
            inFlightCommands--;
            return false;
        }
    }

    private void enqueueOrAbort(Runnable task, Runnable onAbort) {
        if (!enqueueWorkerTask(task, onAbort)) {
            if (onAbort != null) onAbort.run();
            maybeStopOrRefreshNotif();
        }
    }

    private void onCommandFinished() {
        if (inFlightCommands > 0) inFlightCommands--;
        maybeStopOrRefreshNotif();
    }

    private void maybeStopOrRefreshNotif() {
        if (destroyed || instance != this) return;
        if (SessionManager.runningCount() == 0) {
            if (inFlightCommands == 0 && latestStartId != 0) stopSelfResult(latestStartId);
        } else {
            updateForegroundNotif(false);
        }
    }

    private void syncRuntimeControllers() {
        wakeLocks.sync(this, SessionManager.runningCount() > 0);
        WakeLockController.syncTelemetrySampler(() -> instance, SessionManager::runningCount);
    }

    private void updateForegroundNotif(boolean forceStartForeground) {
        if (destroyed || instance != this) return;
        boolean userEnabled = PrefsStore.isMicEnabled(this);
        boolean hasPermission = SystemSettingsIntents.hasRecordAudioPermission(this);
        boolean wantMic = AudioFocusLogic.isEffectiveMicEnabled(userEnabled, hasPermission);
        // Disable before demotion. Only publish an enabled source after the FGS call succeeds.
        if (!wantMic) applyMicPolicy(this, userEnabled, hasPermission, true, false);
        boolean granted = false;
        try {
            boolean recording = wantMic && PulseServer.hasActiveRecordStreams();
            List<String> labels = SessionManager.snapshotRunningLabels();
            boolean showUsb = !labels.isEmpty() && PrefsStore.isUsbBridgeEnabled(this)
                && UsbServer.activeInstanceCount() > 0;
            int usbAuthCount = showUsb ? UsbServer.authorizedDeviceCount() : 0;
            boolean showApi = !labels.isEmpty() && PrefsStore.isApiBridgeEnabled(this)
                && ApiServer.activeInstanceCount() > 0;
            int apiCalls = showApi ? ApiServer.activeCallCount() : 0;
            granted = WakeLockController.updateForegroundNotification(
                this, labels, ACTION_STOP_ALL, ACTION_DISABLE_MIC, wantMic, recording,
                ACTION_DISABLE_USB, showUsb, usbAuthCount,
                ACTION_DISABLE_API, showApi, apiCalls, forceStartForeground);
        } finally {
            if (wantMic) applyMicPolicy(this, userEnabled, hasPermission, true, granted);
        }
    }

    private void onRecordStreamsChanged(boolean active) {
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed && SessionManager.runningCount() > 0) {
                    updateForegroundNotif(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onRecordStreamsChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private void onUsbStatusChanged() {
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed && SessionManager.runningCount() > 0) {
                    updateForegroundNotif(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onUsbStatusChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private void onApiStatusChanged() {
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed && SessionManager.runningCount() > 0) {
                    updateForegroundNotif(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onApiStatusChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private void onPrivacyStateChanged(boolean locked) {
        if (destroyed || instance != this) return;
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed) {
                    if (SessionManager.runningCount() > 0 || inFlightCommands > 0) {
                        updateForegroundNotif(false);
                    }
                    audioFocus.refreshLocale();
                }
            } catch (Throwable t) {
                Log.w(TAG, "onPrivacyStateChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private SessionManager.InstanceSession startSessionFor(Instance inst) {
        if (!SharedNixStore.isCoreInstalled(this)) {
            try {
                InstanceProvisioner.ensureCoreEnv(this, inst, null, (text, pct) -> {});
            } catch (IOException e) {
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro",
                    "Core environment install failed: " + e.getMessage());
            }
        }
        SessionManager.InstanceSession sess =
            SessionManager.startInstance(this, inst, () -> !destroyed && instance == this);
        if (destroyed || instance != this) return null;
        if (sess != null) syncRuntimeControllers();
        return sess;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        latestStartId = startId;
        String action = intent != null ? intent.getAction() : ACTION_STOP_ALL;
        String instId = intent != null ? intent.getStringExtra(EXTRA_INSTANCE_ID) : null;

        if (ACTION_START.equals(action) || ACTION_RESTART.equals(action)
                || ACTION_LAUNCH_APP.equals(action)) {
            updateForegroundNotif(true);
        }

        if (ACTION_DISABLE_MIC.equals(action)) {
            setMicEnabled(this, false);
            Toast.makeText(this, I18n.t(S.svc_notif_mic_disabled_toast), Toast.LENGTH_SHORT).show();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_DISABLE_USB.equals(action)) {
            disableUsbNow(this);
            Toast.makeText(this, I18n.t(S.svc_notif_usb_disabled_toast), Toast.LENGTH_SHORT).show();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_DISABLE_API.equals(action)) {
            disableApiNow(this);
            Toast.makeText(this, I18n.t(S.svc_notif_api_disabled_toast), Toast.LENGTH_SHORT).show();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTORE_AUDIO.equals(action)) {
            audioFocus.onUserRestoreAudio();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_ALL.equals(action)) {
            enqueueOrAbort(() -> { SessionManager.stopAll(); syncRuntimeControllers(); }, null);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            if (instId == null || instId.isEmpty()) maybeStopOrRefreshNotif();
            else enqueueOrAbort(() -> { SessionManager.stopInstance(instId); syncRuntimeControllers(); }, null);
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                SessionManager.flushPendingStartFailed(instId);
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(
                    () -> SessionManager.startAndFlushWaiters(this, instId, () -> !destroyed && instance == this, this::startSessionFor),
                    () -> SessionManager.flushPendingStartFailed(instId));
            }
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(() -> {
                    SessionManager.stopInstance(instId);
                    syncRuntimeControllers();
                    if (destroyed || instance != this) return;
                    Instance inst = InstanceStore.find(this, instId);
                    if (inst != null) startSessionFor(inst);
                }, null);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_LAUNCH_APP.equals(action)) {
            String appKey = intent != null ? intent.getStringExtra(EXTRA_APP_KEY) : null;
            int token = intent != null ? intent.getIntExtra(EXTRA_LAUNCH_TOKEN, 0) : 0;
            if (instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) {
                AppProcessRunner.notifyLaunchError(token, I18n.t(S.svc_err_inst_not_found, instId != null ? instId : ""));
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(
                    () -> AppProcessRunner.launchAppByKey(this, instId, appKey, token, this::startSessionFor),
                    () -> AppProcessRunner.notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed)));
            }
            return START_NOT_STICKY;
        }
        maybeStopOrRefreshNotif();
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        PortalBridge.notifyThemeChanged(this, newConfig);
    }

    @Override
    public void onDestroy() {
        PulseServer.removeActiveRecordStreamsListener(recordStreamsListener);
        UsbServer.removeStatusListener(usbStatusListener);
        ApiServer.removeStatusListener(apiStatusListener);
        PrivacyController.removeListener(privacyListener);
        List<SessionManager.InstanceSession> leftover = SessionManager.detachAllForDestroy(() -> {
            destroyed = true;
            if (instance == this) { instance = null; return true; }
            return false;
        });
        if (instance == null) {
            syncMicPolicy(this);
            WakeLockController.resetForegroundState();
        }
        // Pending commands see destroyed and abort. Drain the active command before cleanup,
        // including a stop already in progress, without interrupting its process reaping.
        ExecutorService exec = worker;
        worker = null;
        if (exec != null) {
            SessionManager.closeLeftoverAsync(leftover, exec);
            exec.shutdown();
        }
        audioFocus.detach();
        wakeLocks.releaseAndClear();
        WakeLockController.syncTelemetrySampler(() -> instance, SessionManager::runningCount);
        SessionManager.notifyStateChanged();
        super.onDestroy();
    }
}
