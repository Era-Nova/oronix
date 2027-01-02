package today.honkai.oronix.platform;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/** A single GUI request. The service owns dispatch and rollback until the reader takes over. */
class AppLaunchLifecycle<P> extends SessionTasks.Task {
    private enum Phase { QUEUED, STARTING_INSTANCE, PREPARING, SPAWNING, RUNNING, STOPPING, FINISHED }

    final String appKey;
    private final InstanceLifecycleState<?> lifecycle;
    private final Consumer<P> stop;
    private final IntConsumer aborted;
    private Phase phase = Phase.QUEUED;
    private final CompletableFuture<Void> windowWithdrawn = new CompletableFuture<>();
    private P running;

    AppLaunchLifecycle(InstanceLifecycleState<?> lifecycle, String id, String appKey,
                       Consumer<P> stop, IntConsumer aborted) {
        super(id);
        this.lifecycle = lifecycle;
        this.appKey = appKey;
        this.stop = stop;
        this.aborted = aborted;
    }

    synchronized boolean claim() {
        if (phase != Phase.QUEUED) return false;
        phase = Phase.STARTING_INSTANCE;
        return true;
    }

    synchronized boolean active() {
        return phase != Phase.STOPPING && phase != Phase.FINISHED
            && (owner == null || owner.current(instanceId));
    }

    synchronized boolean bind(SessionTasks tasks) {
        if (phase != Phase.STARTING_INSTANCE || !tasks.admit(this)) return false;
        phase = Phase.PREPARING;
        return true;
    }

    synchronized boolean beginSpawn(Supplier<Runnable> register) {
        if (phase != Phase.PREPARING || !active()) return false;
        if (!windowWithdrawn.isDone()) windowWithdrawn.thenRun(register.get());
        phase = Phase.SPAWNING;
        return true;
    }

    synchronized boolean publish(P child, Runnable startReader) {
        synchronized (lifecycle) {
            if (phase != Phase.SPAWNING || !active()) return false;
            startReader.run();
            running = child;
            phase = Phase.RUNNING;
            return true;
        }
    }

    synchronized P running() { return running; }

    /** An abort from a duplicate or stale service command has no authority after claim. */
    synchronized boolean reject() {
        return phase == Phase.QUEUED && fail();
    }

    synchronized boolean fail() {
        if (running != null || phase == Phase.FINISHED) return false;
        boolean report = phase != Phase.STOPPING;
        try {
            withdrawWindowRequest();
        } finally {
            finish();
        }
        return report;
    }

    /** Success leaves the registration eligible while descendants inherit the log pipe. */
    synchronized boolean exited(boolean success) {
        if (!success || !active()) withdrawWindowRequest();
        return active();
    }

    synchronized void finish() {
        if (phase == Phase.FINISHED) return;
        phase = Phase.FINISHED;
        running = null;
        if (owner == null) lifecycle.drop(this);
        else owner.remove(this);
        done.complete(null);
    }

    /** A UI timeout can precede fork or follow launcher exit. Leave the process and reader alone. */
    public synchronized void withdrawWindowRequest() {
        windowWithdrawn.complete(null);
    }

    @Override void requestStop() {
        Phase prior = stop();
        if (prior == Phase.PREPARING || prior == Phase.SPAWNING) aborted.accept(token);
    }

    boolean cancelRequest() { return stop() != null; }

    private Phase stop() {
        P child;
        Phase prior;
        synchronized (this) {
            // A shortcut may still be waiting for a background window after reader completion.
            withdrawWindowRequest();
            if (phase == Phase.FINISHED || phase == Phase.STOPPING) return null;
            prior = phase;
            phase = Phase.STOPPING;
            child = running;
            // Once bound, even preparation can be using the runtime directory.
            if (owner == null) finish();
        }
        if (child != null) stop.accept(child);
        return prior;
    }
}
