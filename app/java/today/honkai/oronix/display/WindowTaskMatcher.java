package today.honkai.oronix.display;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Pure-JVM window-to-app matching, {@code /proc/<pid>/stat} PGID/SID parsing,
 * parent/modal Z-order traversal, splash handoff, force-kill guardrails, and active-task labels.
 */
public final class WindowTaskMatcher {
    static final long HANDOFF_HOLD_MS = 3500L;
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
        final int token;
        final String instanceId, appKey, wmClass, execBase;
        final long generation;
        IntConsumer ready;
        long ts;
        PendingQueue<?> owner;

        PendingCandidate(long generation, int token, String instanceId, String appKey,
                         String wmClass, String execBase, long now, IntConsumer ready) {
            this.generation = generation;
            this.token = token;
            this.instanceId = instanceId;
            this.appKey = appKey != null ? appKey : "";
            this.wmClass = wmClass;
            this.execBase = execBase;
            this.ts = now;
            this.ready = ready;
        }
    }

    /** Use elapsed realtime in nanos to order registrations, OPEN and ACTIVATE even in one millisecond.
     * A late owner or app ID can resolve an event, but cannot create one or replay a delivery. */
    static final class WindowHandoff {
        final long generation, openedAt;
        long activatedAt;
        private long deliveredThrough;
        int processToken;

        WindowHandoff(long generation, long openedAt) {
            this.generation = generation;
            this.openedAt = openedAt;
        }

        int activationScore(PendingCandidate p, String instanceId, String appKey, String appId) {
            if (p.generation != generation || p.ts <= openedAt || p.ready == null
                    || instanceId == null || instanceId.isEmpty() || !instanceId.equals(p.instanceId)) return 0;
            return matchWindowScore(instanceId, appKey, appId, p.instanceId, p.appKey, p.wmClass, p.execBase);
        }

        private int score(PendingCandidate p, String instanceId, String appKey, String appId) {
            if (p.ts > openedAt) {
                // A second ACTIVATE can satisfy a concurrent request. A metadata refresh cannot.
                return activatedAt > deliveredThrough && p.ts <= activatedAt
                    ? activationScore(p, instanceId, appKey, appId) : 0;
            }
            if (deliveredThrough >= openedAt || !instanceId.equals(p.instanceId)) return 0;
            // A second window from a known launcher cannot claim a same-name sibling.
            if (processToken != 0) return p.token == processToken ? Integer.MAX_VALUE : 0;
            return matchWindowScore(instanceId, "", appId, p.instanceId, p.appKey, p.wmClass, p.execBase);
        }
    }

    /** Both a background launcher and a splash handoff may enqueue before main-thread cleanup. */
    static final class PendingQueue<T extends PendingCandidate> {
        private static final long MAX_AGE_NS = TimeUnit.SECONDS.toNanos(30);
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
            // Splash metadata can outlive the Android host while the main window awaits its app ID.
            entries.removeIf(p -> p.generation != generation || !currentSession.test(p)
                || now - p.ts > (p.ready == null ? TimeUnit.MILLISECONDS.toNanos(HANDOFF_HOLD_MS) : MAX_AGE_NS));
        }

        /** An anonymous window may borrow a label and icon, never a registration. */
        synchronized T hint(WindowHandoff window, String instanceId, String appId, long now) {
            if (window.processToken != 0 || (appId != null && !appId.isEmpty())
                    || instanceId == null || instanceId.isEmpty() || window.generation != current.getAsLong()) return null;
            prune(window.generation, now);
            for (int i = entries.size() - 1; i >= 0; --i) {
                T p = entries.get(i);
                if (instanceId.equals(p.instanceId) && p.ts <= window.openedAt
                        && now - p.ts <= TimeUnit.SECONDS.toNanos(12)) return p;
            }
            return null;
        }

        synchronized T pending(int token, long now) {
            prune(current.getAsLong(), now);
            for (T p : entries) if (p.token == token && p.ready != null) return p;
            return null;
        }

        /** For equal matches, waiting requests precede splash metadata. Keep FIFO within each. */
        synchronized T take(WindowHandoff window, String instanceId, String appKey, String appId, long now) {
            if (instanceId == null || instanceId.isEmpty() || window.generation == 0
                    || window.generation != current.getAsLong()) return null;
            prune(window.generation, now);
            T best = null;
            int bestScore = 0;
            for (T p : entries) {
                if (p.ts > now) continue;
                int score = window.score(p, instanceId, appKey, appId);
                if (score > bestScore || (score == bestScore && best != null
                        && best.ready == null && p.ready != null)) {
                    best = p;
                    bestScore = score;
                }
            }
            if (best != null) {
                entries.remove(best);
                window.deliveredThrough = Math.max(window.openedAt, window.activatedAt);
            }
            return best;
        }

        /** A successful exit explicitly targets its own registration, even among identical launches. */
        synchronized boolean activated(WindowHandoff window, T p, String instanceId, String appKey, String appId, long now) {
            if (!live(p) || window.activationScore(p, instanceId, appKey, appId) == 0 || !entries.remove(p)) return false;
            window.deliveredThrough = now;
            return true;
        }

        /** Route the window before finishing the foreground activity. A splash only returns metadata. */
        boolean deliver(T launch) {
            IntConsumer ready;
            synchronized (this) {
                if (launch.owner != this || !live(launch) || launch.ready == null) return false;
                ready = launch.ready;
                launch.ready = null;
            }
            ready.accept(launch.token);
            return true;
        }

        synchronized void clear(long generation) { entries.removeIf(p -> p.generation == generation); }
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

    /**
     * Parses {pgid, sid} from a Linux /proc/<pid>/stat line, tolerating spaces and ')' in comm.
     * Returns null when malformed or missing fields.
     */
    public static int[] parseProcStatPgidSid(String statLine) {
        if (statLine == null || statLine.isEmpty()) return null;
        int rp = statLine.lastIndexOf(')');
        if (rp < 0 || rp + 1 >= statLine.length()) return null;
        String rest = statLine.substring(rp + 1).trim();
        if (rest.isEmpty()) return null;
        String[] parts = rest.split("\\s+");
        if (parts.length < 4) return null;
        try {
            int pgid = Integer.parseInt(parts[2]);
            int sid = Integer.parseInt(parts[3]);
            if (pgid < 0 || sid < 0 || (pgid == 0 && sid == 0)) return null;
            return new int[]{ pgid, sid };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static class WindowMatchInput {
        final int winId;
        final String instanceId;
        final String appKey;
        final String appId;
        final int clientPid;
        final int clientPgid;
        final int clientSid;
        final boolean isX11;

        public WindowMatchInput(int winId, String instanceId, String appKey, String appId,
                         int clientPid, int clientPgid, int clientSid, boolean isX11) {
            this.winId = winId;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.appId = appId != null ? appId : "";
            this.clientPid = clientPid;
            this.clientPgid = clientPgid;
            this.clientSid = clientSid;
            this.isX11 = isX11;
        }
    }

    public static class AppMatchInput {
        final int token;
        final int pid;
        final String instanceId;
        final String appKey;
        final String wmClass;
        final String execBase;
        final long startTimeMs;

        public AppMatchInput(int token, int pid, String instanceId, String appKey,
                      String wmClass, String execBase, long startTimeMs) {
            this.token = token;
            this.pid = pid;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.wmClass = wmClass != null ? wmClass : "";
            this.execBase = execBase != null ? execBase : "";
            this.startTimeMs = startTimeMs;
        }
    }

    public static class TaskMatchResult {
        public final int[] windowToApp;
        public final boolean[] appHasWindow;

        public TaskMatchResult(int[] windowToApp, boolean[] appHasWindow) {
            this.windowToApp = windowToApp;
            this.appHasWindow = appHasWindow;
        }
    }

    /**
     * Associates graphical windows with launched RunningApps for deduplication and kill-linking.
     * Pass 1 matches native Wayland windows by exact clientPid / pgid / sid == app.pid (never X11).
     * Pass 2 scores windows with known owners, preferring unclaimed apps on ties so
     * multi-launch instances without a window remain visible as background processes.
     */
    public static TaskMatchResult matchWindowsToApps(WindowMatchInput[] windows, AppMatchInput[] apps) {
        int wn = windows != null ? windows.length : 0;
        int an = apps != null ? apps.length : 0;
        int[] winToApp = new int[wn];
        Arrays.fill(winToApp, -1);
        boolean[] appHasWin = new boolean[an];
        if (wn == 0 || an == 0) return new TaskMatchResult(winToApp, appHasWin);

        boolean[] appMatchedByPid = new boolean[an];
        for (int wi = 0; wi < wn; wi++) {
            WindowMatchInput w = windows[wi];
            if (w == null || w.isX11) continue;
            int bestAi = -1;
            int bestRank = 0;
            for (int ai = 0; ai < an; ai++) {
                AppMatchInput a = apps[ai];
                if (a == null || a.pid <= 0) continue;
                if (!w.instanceId.isEmpty() && !a.instanceId.isEmpty() && !w.instanceId.equals(a.instanceId)) continue;
                int rank = 0;
                if (w.clientPid == a.pid) rank = 3;
                else if (w.clientPgid == a.pid) rank = 2;
                else if (w.clientSid == a.pid) rank = 1;
                if (rank > bestRank) {
                    bestRank = rank;
                    bestAi = ai;
                }
            }
            if (bestAi >= 0) {
                winToApp[wi] = bestAi;
                appHasWin[bestAi] = true;
                appMatchedByPid[bestAi] = true;
            }
        }

        for (int wi = 0; wi < wn; wi++) {
            if (winToApp[wi] >= 0) continue;
            WindowMatchInput w = windows[wi];
            if (w == null || w.instanceId.isEmpty()) continue;
            int bestAi = -1;
            int bestScore = 0;
            boolean bestUnclaimed = false;
            long bestStart = Long.MAX_VALUE;
            for (int ai = 0; ai < an; ai++) {
                AppMatchInput a = apps[ai];
                if (a == null) continue;
                if (!w.isX11 && w.clientPid > 0 && appMatchedByPid[ai]) continue;
                int sc = matchWindowScore(w.instanceId, w.appKey, w.appId,
                    a.instanceId, a.appKey, a.wmClass, a.execBase);
                if (sc <= 0) continue;
                boolean unclaimed = !appHasWin[ai];
                boolean better = sc > bestScore
                    || (sc == bestScore && unclaimed && !bestUnclaimed)
                    || (sc == bestScore && unclaimed == bestUnclaimed && a.startTimeMs < bestStart);
                if (better) {
                    bestAi = ai;
                    bestScore = sc;
                    bestUnclaimed = unclaimed;
                    bestStart = a.startTimeMs;
                }
            }
            if (bestAi >= 0) {
                winToApp[wi] = bestAi;
                appHasWin[bestAi] = true;
            }
        }
        return new TaskMatchResult(winToApp, appHasWin);
    }

    /** Guardrail preventing direct kill of X11 proxy (xwayland-satellite), host self, or terminal/daemon PIDs. */
    public static boolean canForceKillWindowPid(boolean isX11, int pid, int selfPid, int[] protectedPids) {
        if (isX11 || pid <= 1 || pid == selfPid) return false;
        if (protectedPids != null) {
            for (int p : protectedPids) {
                if (p > 0 && p == pid) return false;
            }
        }
        return true;
    }

    /** Force-kill is allowed via linked RunningApp group kill (safe for X11 too) or guarded direct PID kill. */
    public static boolean canForceKillWindow(boolean isX11, int clientPid, int linkedAppToken,
                                      int selfPid, int[] protectedPids) {
        return linkedAppToken > 0 || canForceKillWindowPid(isX11, clientPid, selfPid, protectedPids);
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
