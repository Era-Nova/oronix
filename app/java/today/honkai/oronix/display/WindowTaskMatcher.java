package today.honkai.oronix.display;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Display metadata matching, parent/modal traversal, splash handoff and active-task labels.
 */
public final class WindowTaskMatcher {
    static final long SPLASH_MAX_OPEN_MS = 15_000L;
    static final long BAL_TRANSITION_GRACE_MS = 600L;

    private WindowTaskMatcher() {}

    static String resolveAuthoritativeInstance(String xwlInst, String sidXwlInst, String runningAppInst,
                                                String parentInst, String soleRunningInst) {
        if (xwlInst != null && !xwlInst.isEmpty()) return xwlInst;
        if (sidXwlInst != null && !sidXwlInst.isEmpty()) return sidXwlInst;
        if (runningAppInst != null && !runningAppInst.isEmpty()) return runningAppInst;
        if (parentInst != null && !parentInst.isEmpty()) return parentInst;
        return soleRunningInst != null ? soleRunningInst : "";
    }

    public interface PendingRegistration {
        void revoke();
    }

    static class PendingCandidate {
        final String instanceId, wmClass, execBase;
        final long generation;
        long ts;
        PendingQueue<?> owner;

        PendingCandidate(long generation, String instanceId, String wmClass, String execBase, long ts) {
            this.generation = generation;
            this.instanceId = instanceId != null ? instanceId : "";
            this.wmClass = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
            this.execBase = execBase != null ? execBase.toLowerCase(Locale.US) : "";
            this.ts = ts;
        }
    }

    /** Both a background launcher and a splash handoff may enqueue before main-thread cleanup. */
    static final class PendingQueue<T extends PendingCandidate> {
        private static final long MAX_AGE_MS = 30_000L;
        private final List<T> entries = new ArrayList<>();
        private final LongSupplier current;

        private final Predicate<T> currentSession;

        PendingQueue(LongSupplier current, Predicate<T> currentSession) {
            this.current = current;
            this.currentSession = currentSession;
        }

        private boolean live(T launch) {
            return launch.generation != 0 && launch.generation == current.getAsLong()
                && currentSession.test(launch);
        }

        synchronized PendingRegistration add(T launch) {
            if (live(launch)) {
                launch.owner = this;
                enqueue(launch);
            }
            // A running app need not retain the icon once the queue and window release it.
            WeakReference<T> ref = new WeakReference<>(launch);
            return () -> revoke(ref.get());
        }

        private synchronized void revoke(T launch) {
            if (launch == null || launch.owner != this) return;
            launch.owner = null;
            entries.remove(launch);
        }

        /** A splash hands back the same registration, including its cancellation authority. */
        synchronized boolean requeue(T launch, long now) {
            if (launch.owner != this || !live(launch)) return false;
            launch.ts = now;
            enqueue(launch);
            return true;
        }

        private void enqueue(T launch) {
            prune(launch.generation, launch.ts);
            if (entries.size() >= 8) entries.remove(0);
            entries.add(launch);
        }

        private void prune(long generation, long now) {
            entries.removeIf(p -> p.generation != generation || now - p.ts > MAX_AGE_MS || !currentSession.test(p));
        }

        synchronized T take(long generation, String instanceId, String appId, long now) {
            if (generation == 0 || generation != current.getAsLong()) return null;
            prune(generation, now);
            int index = matchPendingLaunchIndex(entries, instanceId, appId, now, MAX_AGE_MS, 12_000L);
            return index < 0 ? null : entries.remove(index);
        }

        synchronized void remove(T launch) { entries.remove(launch); }
        synchronized void clear(long generation) { entries.removeIf(p -> p.generation == generation); }
    }

    /** Match metadata only after ownership is known. Preserve FIFO for matching launches. */
    static int matchPendingLaunchIndex(List<? extends PendingCandidate> candidates,
                                       String authoritativeInstanceId, String appId,
                                       long nowMs, long maxAgeMs, long fallbackWindowMs) {
        if (authoritativeInstanceId == null || authoritativeInstanceId.isEmpty()) return -1;
        String key = appId != null ? appId.toLowerCase(Locale.US) : "";
        int fallback = -1;
        for (int i = 0; i < candidates.size(); i++) {
            PendingCandidate p = candidates.get(i);
            if (!authoritativeInstanceId.equals(p.instanceId)) continue;
            long age = nowMs - p.ts;
            if (age < 0 || age > maxAgeMs) continue;
            if (!key.isEmpty() && (key.equals(p.execBase)
                    || (!p.wmClass.isEmpty() && key.contains(p.wmClass)))) return i;
            if (age <= fallbackWindowMs && (fallback < 0 || p.ts >= candidates.get(fallback).ts)) {
                fallback = i;
            }
        }
        return fallback;
    }

    /**
     * Ordered Multi-Resume foreground activity stack backed by weak references.
     * Oldest active item is at index 0; the most recently resumed or window-focused item is at the tail.
     */
    public static final class FocusStack<T> {
        private final List<WeakReference<T>> items = new ArrayList<>(4);

        private void prune(Predicate<T> isAlive) {
            for (int i = items.size() - 1; i >= 0; i--) {
                T ref = items.get(i).get();
                if (ref == null || (isAlive != null && !isAlive.test(ref))) {
                    items.remove(i);
                }
            }
        }

        private int indexOfIdentity(T target) {
            for (int i = items.size() - 1; i >= 0; i--) {
                if (items.get(i).get() == target) return i;
            }
            return -1;
        }

        public void onResumed(T item, Predicate<T> isAlive) {
            prune(isAlive);
            if (item == null || (isAlive != null && !isAlive.test(item))) return;
            int idx = indexOfIdentity(item);
            if (idx >= 0) items.remove(idx);
            items.add(new WeakReference<>(item));
        }

        /** Moves an already-resumed item to the top on window focus; ignores non-resumed items. */
        public boolean onFocused(T item, Predicate<T> isAlive) {
            prune(isAlive);
            if (item == null || (isAlive != null && !isAlive.test(item))) return false;
            int idx = indexOfIdentity(item);
            if (idx < 0) return false;
            if (idx < items.size() - 1) {
                items.add(items.remove(idx));
            }
            return true;
        }

        /** Removes only {@code item} (plus stale refs) and returns true iff the stack is now empty. */
        public boolean onPaused(T item, Predicate<T> isAlive) {
            for (int i = items.size() - 1; i >= 0; i--) {
                T ref = items.get(i).get();
                if (ref == null || ref == item || (isAlive != null && !isAlive.test(ref))) {
                    items.remove(i);
                }
            }
            return items.isEmpty();
        }

        public T top(Predicate<T> isAlive) {
            prune(isAlive);
            return items.isEmpty() ? null : items.get(items.size() - 1).get();
        }

        public boolean contains(T item, Predicate<T> isAlive) {
            prune(isAlive);
            return item != null && indexOfIdentity(item) >= 0;
        }

        public int size(Predicate<T> isAlive) {
            prune(isAlive);
            return items.size();
        }
    }

    /** Returns >0 (higher is better) when an existing window matches a launched app in the same instance. */
    public static int matchWindowScore(String winInstId, String winAppKey, String winAppId,
                                String instId, String appKey, String wmClass, String execBase) {
        String wi = winInstId != null ? winInstId : "";
        String ti = instId != null ? instId : "";
        if (!wi.isEmpty() && !ti.isEmpty() && !wi.equals(ti)) return 0;
        int bonus = !wi.isEmpty() ? 1 : 0;
        String wak = winAppKey != null ? winAppKey.toLowerCase(Locale.US) : "";
        String ak = appKey != null ? appKey.toLowerCase(Locale.US) : "";
        if (!ak.isEmpty() && ak.equals(wak)) return 6 + bonus;
        String aid = winAppId != null ? winAppId.toLowerCase(Locale.US) : "";
        if (aid.isEmpty()) return 0;
        String wm = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
        String ex = execBase != null ? execBase.toLowerCase(Locale.US) : "";
        String kb = ak.endsWith(".desktop") ? ak.substring(0, ak.length() - 8) : ak;
        if (aid.equals(wm) || aid.equals(ex) || aid.equals(kb)) return 4 + bonus;
        if ((!wm.isEmpty() && (aid.endsWith("." + wm) || wm.endsWith("." + aid)))
            || (!ex.isEmpty() && (aid.endsWith("." + ex) || ex.endsWith("." + aid)))
            || (!kb.isEmpty() && (aid.endsWith("." + kb) || kb.endsWith("." + aid)))) {
            return 2 + bonus;
        }
        return 0;
    }

    /**
     * Returns the winId of the topmost descendant of {@code rootId} (picking the child with the
     * largest {@code seq} at each level), or 0 if none exists. Guards against parent cycles.
     */
    static int topmostChildWindow(int rootId, int[] ids, int[] parentIds, long[] seqs, int count) {
        return topmostLiftableChildWindow(rootId, ids, parentIds, null, seqs, count);
    }

    /**
     * Returns the winId of the topmost liftable descendant of {@code rootId}, traversing ONLY edges
     * where {@code liftable == null || liftable[i] == true} (picking the child with the largest
     * {@code seq} at each level), or 0 if none exists. Guards against parent cycles.
     */
    static int topmostLiftableChildWindow(int rootId, int[] ids, int[] parentIds,
                                          boolean[] liftable, long[] seqs, int count) {
        if (rootId <= 0 || count <= 0 || ids == null || parentIds == null || seqs == null) return 0;
        int n = Math.min(count, Math.min(ids.length, Math.min(parentIds.length, seqs.length)));
        if (liftable != null) n = Math.min(n, liftable.length);
        if (n <= 0) return 0;
        boolean[] visited = new boolean[n];
        int cur = rootId;
        for (int depth = 0; depth < n; depth++) {
            int best = -1;
            for (int i = 0; i < n; i++) {
                if (!visited[i]
                        && (liftable == null || liftable[i])
                        && parentIds[i] == cur
                        && ids[i] > 0 && ids[i] != cur && ids[i] != rootId) {
                    if (best < 0 || seqs[i] > seqs[best]) best = i;
                }
            }
            if (best < 0) break;
            visited[best] = true;
            cur = ids[best];
        }
        return cur == rootId ? 0 : cur;
    }

    /** Hold a closing non-interactive top-level window briefly so splash->main handoff stays foreground under BAL. */
    static boolean shouldHoldSplashHandoff(int parentWinId, boolean closeRequested,
                                           boolean userInteracted, long openDurationMs,
                                           boolean hasNewerWindow) {
        return parentWinId <= 0 && !closeRequested && !userInteracted && !hasNewerWindow
            && openDurationMs >= 0L && openDurationMs < SPLASH_MAX_OPEN_MS;
    }

    /**
     * Returns remaining grace delay (ms, 1..graceMs) when another {@code WaylandActivity} launch is
     * still in flight within {@code graceMs}, avoiding spurious BAL notifications for rapid secondary
     * windows opened during an Activity {@code onPause -> onResume} transition. Returns 0 when the
     * BAL notification should be posted immediately.
     */
    static long balTransitionDelayMs(boolean hasInFlightLaunch, long nowUptimeMs,
                                     long lastLaunchUptimeMs, long graceMs) {
        if (!hasInFlightLaunch || graceMs <= 0L || lastLaunchUptimeMs <= 0L) return 0L;
        long elapsed = nowUptimeMs - lastLaunchUptimeMs;
        if (elapsed < 0L || elapsed >= graceMs) return 0L;
        return graceMs - elapsed;
    }

    public static int countActiveItems(int windowCount, int terminalCount, int backgroundAppCount) {
        return Math.max(0, windowCount) + Math.max(0, terminalCount) + Math.max(0, backgroundAppCount);
    }

    public static String formatBannerRunningLabel(int runningInstances, int totalActiveItems) {
        if (totalActiveItems > 0) return I18n.p(S.common_running_item_one, S.common_running_item_other, totalActiveItems);
        if (runningInstances > 0) return I18n.p(S.common_instance_one, S.common_instance_other, runningInstances);
        return "";
    }

    public static String formatInstanceChipLabel(int activeItems, boolean showZeroCount) {
        if (activeItems > 0) return I18n.p(S.common_running_item_one, S.common_running_item_other, activeItems);
        return showZeroCount ? I18n.p(S.common_running_item_one, S.common_running_item_other, 0) : I18n.t(S.common_ready);
    }

    public static String formatConnectionStatusSubtitle(int runningInstances, int windowCount,
                                                 int terminalCount, int backgroundAppCount) {
        if (runningInstances <= 0) return I18n.t(S.desktop_status_idle);
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t(S.common_running)).append(" \u00b7 ")
            .append(I18n.p(S.common_instance_one, S.common_instance_other, runningInstances));
        int w = Math.max(0, windowCount);
        int t = Math.max(0, terminalCount);
        int b = Math.max(0, backgroundAppCount);
        if (w == 0 && t == 0 && b == 0) {
            sb.append(" \u00b7 ").append(I18n.p(S.common_running_item_one, S.common_running_item_other, 0));
        } else {
            if (w > 0) sb.append(" \u00b7 ").append(I18n.p(S.common_window_one, S.common_window_other, w));
            if (t > 0) sb.append(" \u00b7 ").append(I18n.p(S.common_terminal_one, S.common_terminal_other, t));
            if (b > 0) sb.append(" \u00b7 ").append(I18n.p(S.common_bg_proc_one, S.common_bg_proc_other, b));
        }
        return sb.toString();
    }
}
