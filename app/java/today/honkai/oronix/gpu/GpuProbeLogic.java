package today.honkai.oronix.gpu;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import today.honkai.oronix.platform.DiagnosticsLogic;

/** Outcomes shared by diagnostic probes and first-load checks. Only the main process persists them. */
final class GpuProbeLogic {
    private GpuProbeLogic() {}

    static final int EXECUTION_TIMEOUT_MS = 6000;
    static final int IDLE_MS = 1500;
    static final int CUSTOM_ICD = 1;
    static final int SYSVK = 2;

    static boolean validTarget(int targetMode, String path) {
        if (targetMode == SYSVK) return path == null;
        // Managed paths are ASCII. The JNI buffer holds 1024 bytes including its terminator.
        return targetMode == CUSTOM_ICD && path != null && path.length() < 1024
            && path.startsWith("/") && path.matches("[ -~]+");
    }

    enum Status { OK, DRIVER_FAILED, DRIVER_CRASHED, DRIVER_TIMED_OUT, IPC_UNAVAILABLE }

    static final class Result {
        final Status status;
        final String summary;
        final String error;

        private Result(Status status, String summary, String error) {
            this.status = status;
            this.summary = summary;
            this.error = error;
        }

        boolean ok() { return status == Status.OK; }

        boolean blocksDriver() {
            return status == Status.DRIVER_FAILED || status == Status.DRIVER_CRASHED
                || status == Status.DRIVER_TIMED_OUT;
        }
    }

    static final Result UNAVAILABLE = new Result(Status.IPC_UNAVAILABLE, "err=probe_ipc_unavailable", "");
    static final Result CRASHED = new Result(Status.DRIVER_CRASHED, "err=probe_crashed", "__CRASH__");
    static final Result TIMED_OUT = new Result(Status.DRIVER_TIMED_OUT, "err=probe_timeout", "probe_timeout");

    static Result probeReply(String raw) {
        String summary = sanitize(raw);
        if (summary.isEmpty()) summary = "err=probe_failed";
        if (summary.startsWith("err=")) {
            return new Result(Status.DRIVER_FAILED, summary, summary);
        }
        return new Result(Status.OK, summary, "");
    }

    static Result preflightReply(boolean ok, String error) {
        if (ok) return new Result(Status.OK, "", "");
        return new Result(Status.DRIVER_FAILED, "", loadError(error));
    }

    static String loadError(String error) {
        String message = sanitize(error);
        return message.isEmpty() ? "__LOAD__" : message;
    }

    private static String sanitize(String raw) {
        String line = DiagnosticsLogic.redact(raw)
            .replaceAll("/data/(?:user(?:_de)?/\\d+|data)/[^\\s\"']+", "<private>")
            .replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        return line.length() > 512 ? line.substring(0, 512) : line;
    }

    static String formatDiagnosticSummary(boolean blocked, Supplier<Result> probe) {
        if (blocked) return "skipped (System Vulkan failed to load before)";
        return probe.get().summary;
    }

    static boolean isPreflightCached(String currentKey, String verifiedKey) {
        return currentKey != null && !currentKey.trim().isEmpty() && currentKey.equals(verifiedKey);
    }

    /** One native call at a time. The only timer is either its watchdog or an idle exit. */
    static final class Lifetime {
        private final BiConsumer<Runnable, Long> schedule;
        private final Consumer<Runnable> cancel;
        private final Runnable exit;
        private int bindings;
        private boolean busy;
        private Runnable timer;

        Lifetime(BiConsumer<Runnable, Long> schedule, Consumer<Runnable> cancel, Runnable exit) {
            this.schedule = schedule;
            this.cancel = cancel;
            this.exit = exit;
        }

        synchronized void bind() {
            bindings++;
            if (!busy) cancelTimer();
        }

        synchronized void unbind() {
            if (--bindings == 0 && !busy) arm(IDLE_MS);
        }

        synchronized void beginCall() {
            if (busy) throw new IllegalStateException("GPU probe busy");
            busy = true;
            cancelTimer();
            // The client cannot interrupt a stuck native call when its Binder deadline expires.
            arm(EXECUTION_TIMEOUT_MS + IDLE_MS);
        }

        synchronized void endCall() {
            busy = false;
            cancelTimer();
            if (bindings == 0) arm(IDLE_MS);
        }

        private void cancelTimer() {
            if (timer != null) cancel.accept(timer);
            timer = null;
        }

        private void arm(long delayMs) {
            timer = new Runnable() {
                @Override public void run() {
                    synchronized (Lifetime.this) {
                        // A canceled callback may already have been dequeued.
                        if (timer == this) exit.run();
                    }
                }
            };
            schedule.accept(timer, delayMs);
        }
    }

    /** The first terminal event wins, including when a late Binder reply races a timeout. */
    static final class Transaction {
        private final CountDownLatch done = new CountDownLatch(1);
        private boolean active;
        private Result result;

        synchronized boolean start() {
            if (result != null || active) return false;
            active = true;
            return true;
        }

        synchronized void disconnected() {
            complete(active ? CRASHED : UNAVAILABLE);
        }

        synchronized Result complete(Result outcome) {
            if (result == null) {
                result = outcome;
                done.countDown();
            }
            return result;
        }

        Result await(long timeoutMs) throws InterruptedException {
            if (done.await(timeoutMs, TimeUnit.MILLISECONDS)) return result;
            synchronized (this) {
                return complete(active ? TIMED_OUT : UNAVAILABLE);
            }
        }
    }
}
