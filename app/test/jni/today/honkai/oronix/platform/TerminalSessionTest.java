package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.res.AssetManager;
import android.net.Uri;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.AppProcessRunner.Launch;
import today.honkai.oronix.platform.SessionManager.InstanceSession;

/** Exercise both production managers, sockets, Janux and PTY with a host Activity and service boundary. */
final class TerminalSessionTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static class Ui extends Activity implements TerminalSessionManager.DedicatedTerminalUi,
            TerminalSessionManager.SharedTerminalUi, InstanceStore {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final Instance instance = new Instance();

        Ui() { getApplicationInfo().nativeLibraryDir = System.getProperty("oronix.test.libdir"); }

        @Override public Activity activity() { return this; }
        @Override public Instance instance() { return instance; }
        @Override public String instanceId() { return instance.id; }
        @Override public boolean isAlive() { return true; }
        @Override public AssetManager getAssets() { return new AssetManager(); }
        @Override public void onReady(String id, String url) { events.add(url); }
        @Override public void onStartFailed(String text, String toast) { events.add("failed"); }
        @Override public void onExited(ReliabilityMonitor.Incident incident) { events.add("exit"); }
        @Override public void onExited() { events.add("exit"); }
        @Override public void onSigkill(ReliabilityMonitor.Incident incident) { events.add("signal"); }
        @Override public void closeFromManager() { events.add("closed"); }
        @Override public void closeUi() { events.add("closed"); }

        int start(String script) {
            return TerminalSessionManager.startDedicated(this, instance, new AppCatalog.LinuxApp(script), null, this);
        }

        Launch submit(String script) {
            instance.app = new AppCatalog.LinuxApp(script);
            return AppProcessRunner.submitLaunch(instance.id, instance.app.key);
        }

        Launch launch(String script) {
            Launch request = submit(script);
            AppProcessRunner.launchAppByKey(this, request.token(), inst -> SessionManager.getRunningSession(inst.id));
            return request;
        }

        boolean reattach(int id) { return TerminalSessionManager.attachDedicatedUi(id, null, this); }

        String next() throws Exception {
            String event = events.poll(3, TimeUnit.SECONDS);
            check(event != null, "missing terminal event");
            return event;
        }
    }

    private static final class GuiEvents implements AppProcessRunner.LaunchListener {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();

        @Override public void onLaunchWindow(int token) {
            events.add(token + "/window");
        }

        @Override public void onAppExited(int token, int code, String tail) {
            events.add(token + "/" + code + "/" + tail);
        }

        @Override public void onLaunchError(int token, String error) {
            events.add(token + "/error/" + error);
        }

        void expectExit(Launch request, int code, String tail) throws Exception {
            String event = events.poll(3, TimeUnit.SECONDS);
            check((request.token() + "/" + code + "/" + tail).equals(event), "unexpected GUI event: " + event);
        }
    }

    private static void awaitAppLine(String id, String text) throws Exception {
        CompletableFuture<Void> seen = new CompletableFuture<>();
        Runnable observe = () -> {
            for (String line : AppLogStore.recentLines(id, AppLogStore.CAT_APP, 1)) {
                if (line.endsWith("] " + text)) seen.complete(null);
            }
        };
        AppLogStore.addListener(observe);
        try {
            observe.run();
            seen.get(3, TimeUnit.SECONDS);
        } finally {
            AppLogStore.removeListener(observe);
        }
    }

    private static void testGuiLaunches(Ui ui, InstanceSession owner, GuiEvents gui) throws Exception {
        Launch queued = ui.submit("exit 1");
        check(AppProcessRunner.stopApp(queued.token()), "queued GUI cancellation rejected");
        AppProcessRunner.launchAppByKey(ui, queued.token(), inst -> {
            throw new AssertionError("cancelled GUI request reached instance startup");
        });
        Launch starting = ui.submit("exit 2");
        AppProcessRunner.launchAppByKey(ui, starting.token(), inst -> {
            check(AppProcessRunner.stopApp(starting.token()), "pre-fork GUI cancellation rejected");
            return owner;
        });
        check(queued.done.isDone() && starting.done.isDone() && gui.events.isEmpty(),
            "cancelled request left work or reported failure");

        Launch fast = ui.launch("printf gui-tail; exit 37");
        gui.expectExit(fast, 37, "gui-tail");
        fast.done.get(3, TimeUnit.SECONDS);
    }

    private static void testJointTeardown(Ui fresh, InstanceSession owner) throws Exception {
        GuiEvents gui = new GuiEvents();
        AppProcessRunner.addLaunchListener(gui);
        CompletableFuture<Void> created = new CompletableFuture<>(), release = new CompletableFuture<>();
        Ui starting = new Ui() {
            @Override public AssetManager getAssets() {
                created.complete(null);
                release.join();
                return super.getAssets();
            }
        };
        Path fifo = Path.of(owner.spec.rootfsPath, "tmp/log-release");
        try (FileChannel control = FileChannel.open(fifo, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            testGuiLaunches(fresh, owner, gui);

            // Release one log line only after the exit event. Closing the FIFO at the
            // end lets the descendant exit after teardown interrupted the log reader.
            Launch background = fresh.launch("(read -r go; echo gui-late; read -r end) < /tmp/log-release & exit 0");
            gui.expectExit(background, 0, "");
            check(AppProcessRunner.listRunningApps(owner.id).isEmpty(), "reaped launcher listed as live");
            control.write(ByteBuffer.wrap(new byte[]{'\n'}));
            awaitAppLine(owner.id, "gui-late");

            Launch running = fresh.launch("trap 'echo caught; exit 37' TERM; echo gui-ready; while :; do :; done");
            awaitAppLine(owner.id, "gui-ready");
            List<AppProcessRunner.RunningAppInfo> live = AppProcessRunner.listRunningApps(owner.id);
            check(live.size() == 1 && live.get(0).token == running.token(), "wrong live GUI launcher");

            int pid = live.get(0).pid;
            check(AppProcessRunner.findRunningAppForProcess(pid, 0, 0).token == running.token()
                    && AppProcessRunner.findRunningAppForProcess(0, pid, 0).token == running.token()
                    && AppProcessRunner.findRunningAppForProcess(0, 0, pid).token == running.token(),
                "window process match lost the launch token");

            starting.start("read -r input");
            created.get(3, TimeUnit.SECONDS);
            TeardownCheck stopped = new TeardownCheck(owner::stop);
            check("closed".equals(starting.next()), "stop did not detach UI");
            check("closed".equals(fresh.next()), "did not signal all terminals before waiting");
            gui.expectExit(running, 37, "gui-ready\ncaught");
            running.done.get(3, TimeUnit.SECONDS);
            background.done.get(3, TimeUnit.SECONDS);
            stopped.waitsFor(() -> release.complete(null), "instance stop skipped in-flight fork");
            check(owner.tasks.snapshot(SessionTasks.Task.class).isEmpty() && gui.events.isEmpty(),
                "joint teardown left tasks or duplicate events");
        } finally {
            release.complete(null);
            AppProcessRunner.removeLaunchListener(gui);
        }
    }

    static void run(GuestLaunchSpec spec) throws Exception {
        Ui first = new Ui();
        String instance = first.instanceId();
        InstanceSession owner = new InstanceSession(instance, spec);
        try {
            int id = first.start("printf last-part; exit 37");
            String event = first.next();
            if (event.startsWith("http:")) event = first.next();
            check("exit".equals(event), "fast child stayed ready");
            AppLogStore.AbnormalExitRecord report = AppLogStore.recentAbnormalExits(1).get(0);
            check(report.exitCode == 37 && report.tailLines.contains("last-part"), "lost terminal status or tail");
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            TerminalSessionManager.listDedicatedTerminals(instance);
            Ui next = new Ui();
            check(next.reattach(id), "original document could not reattach");
            check("exit".equals(next.next()), "lost exit during recreation");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            Ui failed = new Ui() {
                @Override public AssetManager getAssets() { throw new IllegalStateException("injected"); }
            };
            id = failed.start("read -r input");
            check("failed".equals(failed.next()), "post-fork failure was not reported");
            TerminalSessionManager.detachDedicatedUi(id, failed, false);
            check(next.reattach(id), "original document could not reattach");
            check("failed".equals(next.next()), "failure became a normal exit");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            id = first.start("read -r input");
            String url = first.next();
            check(url.startsWith("http:"), "terminal did not start");
            int pid = TerminalSessionManager.terminalPids()[0];
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            check(next.reattach(id), "original document could not reattach");
            check(url.equals(next.next()), "reconnect opened a different terminal");
            check(!TerminalSessionManager.attachDedicatedUi(id, new Uri(), first), "wrong document took session");
            TerminalSessionManager.detachDedicatedUi(id, first, true);
            String shared = TerminalSessionManager.ensureSharedTerminal(first, owner);
            check(shared != null && shared.equals(
                TerminalSessionManager.ensureSharedTerminal(first, owner)), "shared shell not reused");
            check(TerminalSessionManager.attachSharedUi(first, shared), "live shared URL rejected");
            check(TerminalSessionManager.terminalPids().length == 2, "stale detach closed live child");
            TerminalSessionManager.SharedTerminalInfo oldShell = TerminalSessionManager.listSharedTerminals(instance).get(0);
            check(TerminalSessionManager.findAliveSharedActivity(instance) == first, "shared UI not attached");

            BlockingQueue<Runnable> posted = new LinkedBlockingQueue<>();
            Ui delayed = new Ui() {
                @Override public void runOnUiThread(Runnable event) { posted.add(event); }
            };
            int pending = delayed.start("read -r input");
            Runnable stale = posted.take();
            int cancelled = delayed.start("exit 1");
            Runnable cancelledStart = posted.take();
            check(TerminalSessionManager.closeDedicatedTerminal(cancelled), "queued close rejected");
            check("closed".equals(delayed.next()), "queued UI not closed");

            InstanceSession other = new InstanceSession("other", spec);
            String otherUrl = TerminalSessionManager.ensureSharedTerminal(first, other);
            check(otherUrl != null && !otherUrl.equals(shared), "sessions shared a transport");
            owner.stop();
            check(Files.notExists(Path.of("/proc/" + pid)), "instance close left a child");
            check(List.of(first.next(), first.next()).containsAll(List.of("closed", "exit")), "shared UI lost close or exit");
            check("closed".equals(next.next()), "dedicated UI not closed");
            check(otherUrl.equals(TerminalSessionManager.ensureSharedTerminal(first, other)), "stopped other owner");
            check(TerminalSessionManager.terminalPids().length == 1, "teardown left a child");
            other.stop();

            InstanceSession replacement = new InstanceSession(instance, spec);
            Ui fresh = new Ui();
            check(!fresh.reattach(id), "restoring a closed document relaunched the old script");
            String newUrl = TerminalSessionManager.ensureSharedTerminal(fresh, replacement);
            check(newUrl != null && TerminalSessionManager.attachSharedUi(fresh, newUrl), "replacement shell missing");
            check(!TerminalSessionManager.attachSharedUi(first, shared), "accepted expired shared URL");
            check(TerminalSessionManager.ensureSharedTerminal(first, owner) == null, "old owner reopened a shell");
            oldShell.close();
            cancelledStart.run();
            stale.run();
            posted.take().run();
            check("failed".equals(delayed.next()), "stale callback attached to replacement");
            TerminalSessionManager.detachDedicatedUi(pending, delayed, true);
            check(!oldShell.current() && newUrl.equals(TerminalSessionManager.ensureSharedTerminal(fresh, replacement))
                && fresh.events.isEmpty() && TerminalSessionManager.terminalPids().length == 1,
                "late request affected new generation");

            testJointTeardown(fresh, replacement);
            check(TerminalSessionManager.terminalPids().length == 0, "late child published after stop");
        } finally {
            for (InstanceSession session : SessionManager.SESSIONS.snapshotRunning()) session.stop();
        }
        System.out.println("PASS 3L: PTY replay, session isolation, GUI cancellation, exit tails, inherited logs and joint teardown");
    }
}
