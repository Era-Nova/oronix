package today.honkai.oronix.platform;

import static today.honkai.oronix.platform.SessionManager.SESSIONS;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Launches GUI guest applications, tracks active {@link RunningAppInfo} entries,
 * streams stdout/stderr logs to {@link AppLogStore}, and coordinates cancellation and teardown.
 */
public final class AppProcessRunner {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<LaunchListener> LAUNCH_LISTENERS =
        new CopyOnWriteArrayList<>();

    public interface LaunchListener {
        void onLaunchWindow(int token);
        void onAppExited(int token, int exitCode, String tail);
        void onLaunchError(int token, String error);
    }

    public static final class RunningAppInfo {
        public final int token, pid;
        public final String instanceId, instanceName, appKey, name, wmClass, execBase;
        public final long startTimeMs;

        private RunningAppInfo(int token, int pid, Instance inst, AppCatalog.LinuxApp app) {
            this.token = token;
            this.pid = pid;
            instanceId = inst.id;
            instanceName = inst.name;
            appKey = app.key;
            name = app.name;
            wmClass = app.wmClass;
            execBase = app.execBase;
            startTimeMs = System.currentTimeMillis();
        }
    }

    private static final class RunningApp {
        final GuestProcess process;
        final RunningAppInfo info;
        final long started = SystemClock.elapsedRealtime();

        RunningApp(GuestProcess process, int token, Instance inst, AppCatalog.LinuxApp app) {
            this.process = process;
            info = new RunningAppInfo(token, process.pid(), inst, app);
        }
    }

    private AppProcessRunner() {}

    public static final class RunningAppMatch {
        public final int token;
        public final String instanceId, appKey, name;

        private RunningAppMatch(RunningAppInfo app) {
            token = app.token;
            instanceId = app.instanceId;
            appKey = app.appKey;
            name = app.name;
        }
    }

    /** A native client may be the launcher itself, a group member or a session descendant. */
    public static RunningAppMatch findRunningAppForProcess(int pid, int pgid, int sid) {
        RunningAppInfo group = null, session = null;
        for (RunningApp app : running(null)) {
            if (app.process.hasExited()) continue;
            RunningAppInfo info = app.info;
            if (info.pid == pid) return new RunningAppMatch(info);
            if (info.pid == pgid) group = info;
            if (info.pid == sid) session = info;
        }
        RunningAppInfo best = group != null ? group : session;
        return best == null ? null : new RunningAppMatch(best);
    }

    /** The initiating UI can cancel even while waiting for a background window. */
    public static final class Launch extends AppLaunchLifecycle<RunningApp> {
        private Launch(String id, String key) {
            super(SESSIONS, id, key, app -> {
                if (app.process.requestStop()) ReliabilityMonitor.markUserKilledPid(app.info.pid);
                else if (app.process.hasExited()) app.process.cancelOutput();
            }, token -> notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed)));
        }

        public int token() { return token; }
        public void cancel() { cancelRequest(); }

        private void failed(String error) {
            if (fail()) notifyLaunchError(token, error);
        }
    }

    public static Launch submitLaunch(String instanceId, String appKey) {
        return SESSIONS.submit(new Launch(instanceId, appKey));
    }

    private static List<RunningApp> running(String filter) {
        List<RunningApp> out = new ArrayList<>();
        for (SessionManager.InstanceSession session : SESSIONS.snapshotRunning()) {
            if (filter != null && !filter.isEmpty() && !filter.equals(session.id)) continue;
            for (Launch launch : session.tasks.snapshot(Launch.class)) {
                RunningApp app = launch.running();
                if (app != null) out.add(app);
            }
        }
        return out;
    }

    public static void addLaunchListener(LaunchListener l) {
        if (l != null) LAUNCH_LISTENERS.addIfAbsent(l);
    }

    public static void removeLaunchListener(LaunchListener l) {
        if (l != null) LAUNCH_LISTENERS.remove(l);
    }

    public static List<RunningAppInfo> listRunningApps(String instIdFilter) {
        List<RunningAppInfo> out = new ArrayList<>();
        for (RunningApp app : running(instIdFilter)) {
            if (!app.process.hasExited()) out.add(app.info);
        }
        return out;
    }

    public static boolean stopApp(int token) {
        Launch queued = SESSIONS.pending(token, Launch.class);
        if (queued != null) return queued.cancelRequest();
        for (SessionManager.InstanceSession session : SESSIONS.snapshotRunning()) {
            for (Launch launch : session.tasks.snapshot(Launch.class)) {
                if (launch.token == token) return launch.cancelRequest();
            }
        }
        return false;
    }

    public static void failLaunch(int token, String err) {
        Launch launch = SESSIONS.pending(token, Launch.class);
        if (launch != null && launch.reject()) notifyLaunchError(token, err);
    }

    /** MAIN, after routing the window while the launching activity is still in front. */
    private static void notifyLaunchWindow(int token) {
        for (LaunchListener l : LAUNCH_LISTENERS) {
            try { l.onLaunchWindow(token); } catch (Throwable ignored) {}
        }
    }

    private static void notifyLaunchError(int token, String err) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, "launch", "Launch failed: " + err);
        for (LaunchListener l : LAUNCH_LISTENERS) {
            MAIN.post(() -> { try { l.onLaunchError(token, err); } catch (Throwable ignored) {} });
        }
    }

    public static void launchAppByKey(Context ctx, int token,
                                      Function<Instance, SessionManager.InstanceSession> starter) {
        Launch request = SESSIONS.pending(token, Launch.class);
        if (request == null || !request.claim()) return;
        try {
            launch(ctx, request, starter);
        } finally {
            // Any early return or exception before reader handoff ends startup ownership.
            request.failed(I18n.t(S.svc_err_inst_start_failed));
        }
    }

    private static void launch(Context ctx, Launch request,
                               Function<Instance, SessionManager.InstanceSession> starter) {
        String instId = request.instanceId, appKey = request.appKey;
        Instance inst = InstanceStore.find(ctx, instId);
        if (inst == null) {
            request.failed(I18n.t(S.svc_err_inst_not_found, instId));
            return;
        }
        AppCatalog.LinuxApp app = AppCatalog.findApp(inst, appKey);
        if (app == null || app.desktopWm) {
            request.failed(I18n.t(S.svc_err_app_not_found, appKey));
            return;
        }
        if (!request.active()) return;
        SessionManager.InstanceSession sess = starter.apply(inst);
        if (sess == null) {
            request.failed(I18n.t(S.svc_err_inst_start_failed));
            return;
        }
        if (!request.bind(sess.tasks)) return;
        Instance.AppOverride override = inst.appOverrides.get(app.key);
        WaylandSession.Launch launch = sess.resources.display().prepareApp(inst.extraEnv,
            override == null ? null : override.extraEnv);
        if (!request.active()) return;
        if (launch == null) {
            request.failed(I18n.t(S.svc_err_wayland));
            return;
        }
        GuestLaunchSpec spec = sess.captureLaunchSpec(ctx);
        if (!request.active()) return;
        if (spec == null) {
            request.failed(I18n.t(S.svc_err_spawn_guest));
            return;
        }
        GuestFsSync.syncGuestTimezone(ctx, new File(spec.rootfsPath));

        String script = AppCatalog.buildLaunchScript(ctx, inst, app);
        Bitmap icon = AppCatalog.getCachedIcon(ctx, inst, app);
        if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);

        String tag = !app.execBase.isEmpty() ? app.execBase : app.name;
        String launchCmd = DesktopEntryLogic.extractExecLine(script, app.execClean);
        if (!request.active()) return;

        Supplier<GuestProcess> prepared = GuestProcessLauncher.preparePipe(ctx, spec, script);
        if (!request.active()) return;
        if (prepared == null) {
            request.failed(I18n.t(S.svc_err_spawn_guest));
            return;
        }
        if (!launch.valid()) {
            request.failed(I18n.t(S.svc_err_wayland));
            return;
        }
        Context appCtx = ctx.getApplicationContext();
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag,
            "Launching app: " + app.name + " (" + app.execClean + ")");
        AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag, "$ " + launchCmd);

        Bitmap launchIcon = icon;
        if (!request.beginSpawn(() -> WaylandWindowRegistry.registerPendingLaunch(
                launch.generation, sess, request.token, app.key, app.wmClass, app.execBase,
                app.name, launchIcon, AppProcessRunner::notifyLaunchWindow)::revoke)) return;
        if (!launch.valid() || !request.active()) {
            request.failed(I18n.t(S.svc_err_wayland));
            return;
        }

        GuestProcess proc = prepared.get();
        if (proc == null) {
            request.failed(I18n.t(S.svc_err_spawn_guest));
            return;
        }
        try {
            RunningApp running = new RunningApp(proc, request.token, inst, app);
            Thread reader = new Thread(() -> readApp(appCtx, sess, request, running, tag, launchCmd),
                "AppLog-" + tag);
            reader.setDaemon(true);
            if (!request.publish(running, reader::start)) {
                proc.close();
                return;
            }
        } catch (Throwable error) {
            proc.close();
            request.failed(I18n.t(S.svc_err_spawn_guest));
            android.util.Log.e("Oronix", "App launch failed", error);
            return;
        }
        SessionManager.notifyStateChanged();
        ReliabilityUi.maybeWarnHeavyWorkload(ctx);
    }

    private static void readApp(Context ctx, SessionManager.InstanceSession owner,
                                Launch request, RunningApp running, String tag, String command) {
        GuestProcess proc = running.process;
        RunningAppInfo app = running.info;
        StringBuilder tail = new StringBuilder();
        StringBuilder lines = new StringBuilder();
        byte[] buf = new byte[4096];
        try {
            try {
                int n;
                while ((n = proc.read(buf)) > 0) {
                    ReliabilityMonitor.sampleIfStale(ctx);
                    String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                    tail.append(chunk);
                    if (tail.length() > 6000) tail.delete(0, tail.length() - 4096);
                    appendOutput(app, tag, lines, chunk);
                }
            } catch (Throwable error) {
                proc.requestStop();
                android.util.Log.e("Oronix", "App output failed", error);
            }
            long detailed = proc.awaitExit();
            boolean stopped = !owner.current() || ReliabilityMonitor.wasRecentlyUserKilled(app.pid);
            if (!request.exited(detailed == 0 && !stopped)) stopped = true;
            recordExit(ctx, running, tag, command, detailed, stopped, tail.toString().trim());
            if (detailed == 0 && !stopped) {
                proc.drainInherited(buf, n -> appendOutput(app, tag, lines,
                    new String(buf, 0, n, StandardCharsets.UTF_8)));
            }
        } finally {
            try {
                proc.finishOutput();
                if (lines.length() > 0) AppLogStore.append(app.instanceId, AppLogStore.CAT_APP, tag, lines.toString());
            } finally {
                request.finish();
            }
        }
    }

    private static void appendOutput(RunningAppInfo app, String tag, StringBuilder lines, String chunk) {
        lines.append(chunk);
        int nl;
        while ((nl = lines.indexOf("\n")) >= 0) {
            AppLogStore.append(app.instanceId, AppLogStore.CAT_APP, tag, lines.substring(0, nl));
            lines.delete(0, nl + 1);
        }
    }

    private static void recordExit(Context ctx, RunningApp running, String tag, String command,
                                   long detailed, boolean userStop, String output) {
        RunningAppInfo app = running.info;
        int rc = PtyBridge.exitCodeOf(detailed);
        boolean signaled = PtyBridge.wasSignaled(detailed);
        int sig = AppLogStore.signalNumberOf(rc, signaled);
        long uptime = Math.max(0L, SystemClock.elapsedRealtime() - running.started);
        AppLogStore.append(app.instanceId, AppLogStore.CAT_EVENT, tag,
            "App exited: " + app.name + " ("
            + AppLogStore.formatExitDetails(app.pid, rc, signaled, sig, uptime, userStop) + ")");
        if (rc != 0 && !userStop) {
            List<String> lines = DiagnosticsLogic.extractBoundedTailLines(output,
                AppLogStore.MAX_ABNORMAL_EXIT_TAIL_LINES, AppLogStore.MAX_ABNORMAL_EXIT_LINE_CHARS);
            AppLogStore.recordAbnormalExit(app.instanceId, app.name, app.pid, rc, signaled, sig, uptime, command, lines);
        }
        if (rc == 137 && !userStop) {
            ReliabilityMonitor.recordSigkill(ctx, app.name, app.instanceId, detailed, false, false, output);
        }
        for (LaunchListener l : LAUNCH_LISTENERS) {
            MAIN.post(() -> { try { l.onAppExited(app.token, rc, output); } catch (Throwable ignored) {} });
        }
        SessionManager.notifyStateChanged();
    }
}
