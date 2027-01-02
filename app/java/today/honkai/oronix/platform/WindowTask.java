package today.honkai.oronix.platform;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.platform.AppProcessRunner.RunningAppInfo;
import today.honkai.oronix.platform.SessionManager.InstanceSession;

/** One immutable menu target. Refreshes can invalidate it but cannot redirect an action. */
public final class WindowTask {
    public final WaylandServer.WindowSnapshot window;
    private final InstanceSession session;
    private final RunningAppInfo group;

    public WindowTask(WaylandServer.WindowSnapshot window, List<RunningAppInfo> apps) {
        this.window = window;
        session = WaylandWindowRegistry.windowSession(window);
        group = session == null || window.client == null ? null : findGroup(apps);
    }

    private RunningAppInfo findGroup(List<RunningAppInfo> apps) {
        for (RunningAppInfo app : apps) {
            if (window.client.inLaunchGroup(window.isX11, session.id, app.instanceId, app.pid)) return app;
        }
        return null;
    }

    public boolean represents(RunningAppInfo app) { return group == app; }

    /** Called on MAIN when opening the menu and again when the user selects the action. */
    public boolean canStop() {
        return session != null && WaylandWindowRegistry.windowSession(window) == session
            && window.client != null && window.client.canSignal(window.isX11,
                Process.myPid(), ProcInstanceMapper.protectedPids());
    }

    public void stop(Runnable rejected) {
        if (!canStop()) {
            rejected.run();
            return;
        }
        CompletableFuture.runAsync(() -> {
            if (!requestStop()) WaylandServer.MAIN.post(rejected);
        });
    }

    private boolean requestStop() {
        if (!stillCurrent()) return false;
        if (group != null) return AppProcessRunner.stopApp(group.token);
        if (!signal(OsConstants.SIGTERM)) return false;
        ReliabilityMonitor.markUserKilledPid(window.clientPid);
        WaylandServer.MAIN.postDelayed(() -> CompletableFuture.runAsync(() -> {
            if (stillCurrent()) signal(OsConstants.SIGKILL);
        }), 50L);
        return true;
    }

    /** Worker only. Clients can change groups without opening another window. */
    public static boolean refreshClient(WaylandServer.WindowSnapshot w) {
        if (w.isX11 || w.client == null) return false;
        ClientProcess current = w.client.refresh(ProcInstanceMapper.readClient(w.clientPid));
        if (current == w.client) return true;
        WaylandServer.MAIN.post(() -> WaylandWindowRegistry.updateWindowClient(w, current));
        return false;
    }

    private boolean stillCurrent() {
        return refreshClient(window)
            && window.client.canSignal(WaylandWindowRegistry.isX11Window(window.winId),
                Process.myPid(), ProcInstanceMapper.protectedPids())
            && findGroup(AppProcessRunner.listRunningApps(session.id)) == group
            && session.current() && window.generation == WaylandServer.currentGeneration()
            && WaylandServer.clientPid(window.winId) == window.clientPid;
    }

    private boolean signal(int sig) {
        try {
            Os.kill(window.clientPid, sig);
            return true;
        } catch (ErrnoException ignored) {
            return false;
        }
    }
}
