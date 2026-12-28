package today.honkai.oronix.gpu;

import java.util.HashMap;
import java.util.Map;
import today.honkai.oronix.gpu.GpuProbeLogic.Result;
import today.honkai.oronix.gpu.GpuProbeLogic.Status;
import today.honkai.oronix.gpu.GpuProbeLogic.Transaction;

public final class GpuProbeLogicTest {
    private static int passed;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed++;
    }

    public static void main(String[] args) throws InterruptedException {
        testProbeReplies();
        testPreflightReplies();
        testTransportFailures();
        testTransactionRaces();
        testProcessLifetime();
        testVerifiedCache();
        testTargetValidation();
        System.out.println("GpuProbeLogicTest: " + passed + " checks passed");
    }

    private static void checkResult(Result result, Status expected, boolean blocks, String error) {
        check(result.status == expected, "expected " + expected + ", got " + result.status);
        check(result.ok() == (expected == Status.OK), expected + " success flag");
        check(result.blocksDriver() == blocks, expected + " blocks the driver");
        check(result.error.equals(error), expected + " stored load error");
    }

    private static String diagnostic(Result result) {
        return GpuProbeLogic.formatDiagnosticSummary(false, () -> result);
    }

    private static void testProbeReplies() {
        String skipped = GpuProbeLogic.formatDiagnosticSummary(true, () -> {
            throw new AssertionError("System Vulkan that failed to load before must prevent IPC");
        });
        check(skipped.equals("skipped (System Vulkan failed to load before)"), "stable skipped diagnostic");
        Result ok = GpuProbeLogic.probeReply("  dev=Mali G78\napi=1.3.1\tdrv=0xf1  ");
        checkResult(ok, Status.OK, false, "");
        check(diagnostic(ok).equals("dev=Mali G78 api=1.3.1 drv=0xf1"), "single-line summary preserves version");
        Result unsafe = GpuProbeLogic.probeReply("dev=\033[31mGPU\033[0m token=hide-this drv=0x3");
        check(!diagnostic(unsafe).contains("hide-this"), "diagnostic redacts credentials");
        check(!diagnostic(unsafe).contains("\033"), "diagnostic strips ANSI");
        check(diagnostic(GpuProbeLogic.probeReply("dev=" + "a".repeat(800))).length() <= 512,
            "summary length bounded");

        Result failure = GpuProbeLogic.probeReply(" \terr=create_instance(-3)\n");
        checkResult(failure, Status.DRIVER_FAILED, true, "err=create_instance(-3)");
        check(diagnostic(failure).equals("err=create_instance(-3)"), "preserve native error");
        checkResult(GpuProbeLogic.probeReply("  "), Status.DRIVER_FAILED, true, "err=probe_failed");
        checkResult(GpuProbeLogic.probeReply(null), Status.DRIVER_FAILED, true, "err=probe_failed");
    }

    private static void testPreflightReplies() {
        checkResult(GpuProbeLogic.preflightReply(true, ""), Status.OK, false, "");
        checkResult(GpuProbeLogic.preflightReply(false, " no GPU\nqueue "), Status.DRIVER_FAILED, true, "no GPU queue");
        checkResult(GpuProbeLogic.preflightReply(false, null), Status.DRIVER_FAILED, true, "__LOAD__");
        checkResult(GpuProbeLogic.preflightReply(false, " "), Status.DRIVER_FAILED, true, "__LOAD__");
        Result failed = GpuProbeLogic.preflightReply(false, "dlopen /data/user/0/test/files/driver.so failed");
        check(!failed.error.contains("/data/"), "avoid recording private driver paths");
    }

    private static void testTransportFailures() {
        checkResult(GpuProbeLogic.UNAVAILABLE, Status.IPC_UNAVAILABLE, false, "");
        checkResult(GpuProbeLogic.CRASHED, Status.DRIVER_CRASHED, true, "__CRASH__");
        checkResult(GpuProbeLogic.TIMED_OUT, Status.DRIVER_TIMED_OUT, true, "probe_timeout");
        check(diagnostic(GpuProbeLogic.UNAVAILABLE).equals("err=probe_ipc_unavailable"), "bind failure");
        check(diagnostic(GpuProbeLogic.CRASHED).equals("err=probe_crashed"), "active Binder death");
        check(diagnostic(GpuProbeLogic.TIMED_OUT).equals("err=probe_timeout"), "execution timeout");
    }

    private static void testTransactionRaces() throws InterruptedException {
        Result success = GpuProbeLogic.preflightReply(true, "");
        Transaction waiting = new Transaction();
        check(waiting.await(0) == GpuProbeLogic.UNAVAILABLE, "timeout before dispatch does not trip");
        check(!waiting.start(), "late worker cannot dispatch after cancellation");

        Transaction unlinked = new Transaction();
        unlinked.disconnected();
        check(!unlinked.start(), "dead before dispatch cannot start");
        check(unlinked.await(0) == GpuProbeLogic.UNAVAILABLE, "no driver blame before dispatch");

        Transaction died = new Transaction();
        check(died.start(), "first dispatch accepted");
        check(!died.start(), "never dispatch twice");
        died.disconnected();
        check(died.await(0) == GpuProbeLogic.CRASHED, "died during transact");
        check(died.complete(success) == GpuProbeLogic.CRASHED, "late reply cannot verify a crashed driver");

        Transaction timeout = new Transaction();
        timeout.start();
        check(timeout.await(0) == GpuProbeLogic.TIMED_OUT, "active timeout trips");
        timeout.disconnected();
        check(timeout.complete(success) == GpuProbeLogic.TIMED_OUT, "watchdog death cannot change timeout");

        Transaction replied = new Transaction();
        replied.start();
        replied.complete(success);
        replied.disconnected();
        check(replied.await(0) == success, "idle reclamation cannot overwrite a successful reply");
    }

    private static void testProcessLifetime() {
        Map<Runnable, Long> pending = new HashMap<>();
        int[] exits = {0};
        GpuProbeLogic.Lifetime lifetime = new GpuProbeLogic.Lifetime(
            pending::put, pending::remove, () -> exits[0]++);
        lifetime.bind();
        lifetime.bind();
        lifetime.unbind();
        check(pending.isEmpty(), "one binding still active");
        lifetime.unbind();
        Runnable idle = pending.keySet().iterator().next();
        check(pending.get(idle) == 1500L, "last unbind starts idle grace period");
        lifetime.bind();
        check(pending.isEmpty(), "recreated service cancels idle exit");
        idle.run();
        check(exits[0] == 0, "already dequeued idle callback cannot kill a new binding");

        lifetime.beginCall();
        Runnable watchdog = pending.keySet().iterator().next();
        check(pending.get(watchdog) > GpuProbeLogic.EXECUTION_TIMEOUT_MS, "client timeout precedes watchdog");
        lifetime.unbind();
        check(pending.size() == 1 && pending.containsKey(watchdog), "no idle exit during transact");
        lifetime.endCall();
        check(!pending.containsKey(watchdog) && pending.size() == 1, "reply replaces watchdog with idle exit");
        lifetime.beginCall();
        watchdog.run();
        check(exits[0] == 0 && pending.size() == 1, "stale watchdog cannot kill a later call");
        lifetime.endCall();
        pending.keySet().iterator().next().run();
        check(exits[0] == 1, "reclaim unbound process after final reply");

        pending.clear();
        lifetime.bind();
        lifetime.beginCall();
        lifetime.unbind();
        pending.keySet().iterator().next().run();
        check(exits[0] == 2, "hung native call is reclaimed after the client leaves");
    }

    private static void testVerifiedCache() {
        String sha = "ab".repeat(32);
        check(GpuProbeLogic.isPreflightCached(sha, sha), "verified custom SHA skips repeating IPC");
        check(!GpuProbeLogic.isPreflightCached("ab".repeat(31) + "ff", sha), "full SHA required");
        check(!GpuProbeLogic.isPreflightCached(sha, null), "removed custom verification");
        check(!GpuProbeLogic.isPreflightCached(sha, ""), "retrying the load invalidates SHA");
        check(GpuProbeLogic.isPreflightCached("build1|0x1", "build1|0x1"), "same system driver");
        check(!GpuProbeLogic.isPreflightCached("build2|0x1", "build1|0x1"), "new OS build");
        check(!GpuProbeLogic.isPreflightCached("build1|0x2", "build1|0x1"), "new driver version");
        check(!GpuProbeLogic.isPreflightCached("build1|0x1", ""), "retrying the load invalidates fingerprint");
        check(!GpuProbeLogic.isPreflightCached(null, null), "missing keys");
        check(!GpuProbeLogic.isPreflightCached("", ""), "empty keys");
        check(!GpuProbeLogic.isPreflightCached(" ", " "), "blank keys");
    }

    private static void testTargetValidation() {
        check(GpuProbeLogic.validTarget(2, null), "system driver has no path");
        check(!GpuProbeLogic.validTarget(2, "/driver.so"), "system target forbids path");
        check(!GpuProbeLogic.validTarget(0, null), "reject unknown mode");
        check(!GpuProbeLogic.validTarget(1, null), "custom target requires path");
        check(!GpuProbeLogic.validTarget(1, ""), "empty custom path");
        check(!GpuProbeLogic.validTarget(1, "driver.so"), "relative custom path");
        check(!GpuProbeLogic.validTarget(1, "/gpu\0driver.so"), "embedded NUL");
        check(GpuProbeLogic.validTarget(1, "/" + "a".repeat(1022)), "fits JNI buffer");
        check(!GpuProbeLogic.validTarget(1, "/" + "a".repeat(1023)), "leave space for terminator");
    }
}
