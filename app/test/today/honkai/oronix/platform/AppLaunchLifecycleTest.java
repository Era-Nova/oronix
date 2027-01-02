package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class AppLaunchLifecycleTest {
    private final InstanceLifecycleState<Object> sessions = new InstanceLifecycleState<>();
    private final List<String> actions = new ArrayList<>();

    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError(msg);
    }

    private Object start(String id) {
        Object session = new Object();
        check(sessions.beginStart(id).existing == null && sessions.commitStart(id, session), "start failed");
        return session;
    }

    private AppLaunchLifecycle<String> submit(String id) {
        return sessions.submit(new AppLaunchLifecycle<>(sessions, id, "editor", actions::add,
            token -> actions.add("abort " + token)));
    }

    private AppLaunchLifecycle<String> prepare(String id, SessionTasks tasks) {
        AppLaunchLifecycle<String> request = submit(id);
        check(request.claim() && request.bind(tasks), "bind failed");
        check(sessions.pending(request.token, AppLaunchLifecycle.class) == null, "bound request still queued");
        return request;
    }

    private void testCancellation() {
        AppLaunchLifecycle<String> queued = submit("A");
        check(queued.cancelRequest() && !queued.claim(), "cancelled command executed");
        check(!queued.reject() && sessions.waiting(SessionTasks.Task.class).isEmpty(), "abort after cancel");
        check(submit("A").reject(), "service dispatch failure lost");
        AppLaunchLifecycle<String> r = submit("A");
        check(r.claim() && !r.claim() && !r.reject(), "duplicate service command");
        SessionTasks tasks = new SessionTasks(sessions, start("A"));
        check(r.cancelRequest() && !r.bind(tasks), "cancelled starter acquired a session");
        r = prepare("A", tasks);
        check(r.cancelRequest() && !r.beginSpawn(() -> {
            throw new AssertionError("window registration after cancellation");
        }), "cancelled probe led to fork");
        check(!r.done.isDone() && !r.fail() && r.done.isDone(), "preparation retired before rollback");
        r = prepare("A", tasks);
        check(r.beginSpawn(() -> () -> actions.add("revoke")), "spawn rejected");
        check(r.cancelRequest() && !r.cancelRequest(), "duplicate stop accepted");
        check(!r.publish("child", () -> actions.add("reader")), "cancelled spawn published");
        check(!r.fail() && !r.active(), "cancelled spawn reported failure");
        check(actions.equals(List.of("revoke")) && tasks.snapshot(SessionTasks.Task.class).isEmpty(),
            "expected one revoke, no reader or retained task");
    }

    private void testFailuresAndSuccess() {
        SessionTasks tasks = new SessionTasks(sessions, start("A"));
        AppLaunchLifecycle<String> r = prepare("A", tasks);
        r.beginSpawn(() -> () -> actions.add("fork failed"));
        check(r.fail() && !r.fail(), "duplicate launch failure");
        r = prepare("A", tasks);
        r.beginSpawn(() -> () -> actions.add("reader failed"));
        try {
            r.publish("child", () -> { throw new IllegalStateException("injected"); });
            throw new AssertionError("reader unexpectedly started");
        } catch (IllegalStateException expected) {
            check(r.running() == null && r.fail(), "unstarted reader published");
        }
        r = prepare("A", tasks);
        r.beginSpawn(() -> () -> actions.add("launcher"));
        check(r.publish("launcher", () -> {}), "launcher missing");
        check(!r.fail(), "late service failure retired running child");
        check(r.exited(true), "success lost");
        r.finish();
        check(!r.active(), "success not retired");
        check(actions.equals(List.of("fork failed", "reader failed")), "lost successful window registration");
        r.cancelRequest();
        r.cancelRequest();
        check(actions.equals(List.of("fork failed", "reader failed", "launcher")),
            "cancel while waiting for a background window must revoke once");
    }

    private void testWindowTimeout() {
        SessionTasks tasks = new SessionTasks(sessions, start("A"));
        AppLaunchLifecycle<String> slow = prepare("A", tasks);
        slow.withdrawWindowRequest();
        check(slow.beginSpawn(() -> { throw new AssertionError("registered after timeout"); }),
            "window timeout cancelled the process");
        slow.publish("slow", () -> {});
        slow.finish();

        AppLaunchLifecycle<String> live = prepare("A", tasks);
        live.beginSpawn(() -> () -> actions.add("withdraw"));
        live.publish("child", () -> {});
        live.withdrawWindowRequest();
        check(live.active() && actions.equals(List.of("withdraw")), "timeout stopped the child");
        live.cancelRequest();
        check(actions.equals(List.of("withdraw", "child")), "stop did not retain the original child");
        live.finish();
    }

    private void testInstanceDrain() throws Exception {
        Object first = start("A");
        SessionTasks a = new SessionTasks(sessions, first);
        SessionTasks b = new SessionTasks(sessions, start("B"));
        AppLaunchLifecycle<String> running = prepare("A", a);
        AppLaunchLifecycle<String> other = prepare("B", b);
        AppLaunchLifecycle<String> creating = prepare("A", a);
        AppLaunchLifecycle<String> preparing = prepare("A", a);
        AppLaunchLifecycle<String> next = submit("A");
        AppLaunchLifecycle<String> starter = submit("A");
        check(starter.claim() && !starter.bind(b), "wrong owner accepted");
        running.beginSpawn(() -> () -> actions.add("revoke"));
        other.beginSpawn(() -> () -> actions.add("wrong revoke"));
        creating.beginSpawn(() -> () -> {});
        running.publish("first", () -> {});
        other.publish("second", () -> {});
        check(running.exited(true), "inherited log lost");
        check(sessions.beginStop("A") == first, "wrong stop owner");
        check(!starter.bind(a) && !creating.publish("late", () -> {}), "detach admitted work");
        SessionResourceStack waits = a.requestStop();
        check(actions.size() == 4 && actions.containsAll(List.of("first", "revoke",
            "abort " + preparing.token, "abort " + creating.token)), "incomplete fanout " + actions);
        check(!running.exited(true), "lost user stop");
        running.finish();
        check(!creating.fail(), "cancelled fork reported failure");
        new TeardownCheck(waits::close).waitsFor(() -> check(!preparing.fail(), "late spawn failed twice"),
            "teardown skipped active preparation");
        sessions.finishStop("A", first);
        check("second".equals(other.running()) && other.active(), "cross-instance teardown");
        SessionTasks replacement = new SessionTasks(sessions, start("A"));
        check(!starter.bind(a) && starter.bind(replacement), "stale admission or lost starter");
        check(next.claim() && next.bind(replacement), "next service command lost");
        running.cancelRequest();
        preparing.finish();
        sessions.finishStop("A", first);
        check(starter.active() && next.active() && replacement.snapshot(SessionTasks.Task.class).size() == 2,
            "late events affected replacement");
    }

    private void testDesktopDrain() throws Exception {
        Object original = start("A");
        SessionTasks tasks = new SessionTasks(sessions, original);
        Runnable release = tasks.attachDesktop("A", () -> actions.add("stop IPC and WM"));
        check(release != null && sessions.beginStop("A") == original, "desktop admission");
        SessionResourceStack waits = tasks.requestStop();
        check(actions.equals(List.of("stop IPC and WM")), "desktop stop not requested");
        check(tasks.attachDesktop("A", () -> {}) == null, "desktop attached during teardown");
        new TeardownCheck(waits::close).waitsFor(release, "did not wait for queued desktop teardown");
        sessions.finishStop("A", original);
        SessionTasks next = new SessionTasks(sessions, start("A"));
        check(tasks.attachDesktop("A", () -> {}) == null, "stale desktop admitted on restart");
        Runnable finish = next.attachDesktop("A", () -> actions.add("duplicate stop"));
        finish.run();
        sessions.beginStop("A");
        next.requestStop().close();
        check(actions.size() == 1, "already closed desktop stopped again");
    }

    private void testExceptionalDrain() throws Exception {
        Object first = start("A");
        SessionTasks tasks = new SessionTasks(sessions, first);
        for (String event : List.of("first", "second")) {
            tasks.admit(new SessionTasks.Task("A") {
                @Override void requestStop() {
                    check(!Thread.holdsLock(sessions), "stop under lifecycle lock");
                    actions.add(event);
                    if ("first".equals(event)) throw new IllegalStateException("injected");
                    done.complete(null);
                }
            });
        }
        sessions.beginStop("A");
        try {
            CompletableFuture.runAsync(tasks.requestStop()::close).get(2, TimeUnit.SECONDS);
            throw new AssertionError("cleanup failure lost");
        } catch (java.util.concurrent.ExecutionException failure) {
            check(failure.getCause() instanceof IllegalStateException, "unexpected failure");
            sessions.failCleanup("A", first, failure.getCause());
        }
        check(actions.size() == 2 && sessions.beginStart("A") == null && !sessions.tryBeginMutation("A"),
            "failed drain skipped another member or released busy slot");
    }

    public static void main(String[] args) throws Exception {
        new AppLaunchLifecycleTest().testCancellation();
        new AppLaunchLifecycleTest().testFailuresAndSuccess();
        new AppLaunchLifecycleTest().testWindowTimeout();
        new AppLaunchLifecycleTest().testInstanceDrain();
        new AppLaunchLifecycleTest().testDesktopDrain();
        new AppLaunchLifecycleTest().testExceptionalDrain();
        System.out.println("AppLaunchLifecycleTest passed");
    }
}
