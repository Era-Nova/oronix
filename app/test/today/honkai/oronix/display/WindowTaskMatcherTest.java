package today.honkai.oronix.display;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.display.WindowTaskMatcher.PendingCandidate;

public final class WindowTaskMatcherTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testWindowAttribution() {
        check("pid".equals(WindowTaskMatcher.resolveAuthoritativeInstance("pid", "sid", "app", "parent", "sole")),
            "Xwayland PID takes precedence over all other sources");
        check("sid".equals(WindowTaskMatcher.resolveAuthoritativeInstance("", "sid", "app", "parent", "sole")),
            "Xwayland SID beats a running app");
        check("app".equals(WindowTaskMatcher.resolveAuthoritativeInstance("", "", "app", "parent", "sole")),
            "running app beats the parent");
        check("parent".equals(WindowTaskMatcher.resolveAuthoritativeInstance("", "", "", "parent", "sole")),
            "parent beats the sole instance");
        check("sole".equals(WindowTaskMatcher.resolveAuthoritativeInstance("", "", "", "", "sole")),
            "sole running instance is the last fast source");
        check(WindowTaskMatcher.resolveAuthoritativeInstance("", "", "", "", "").isEmpty()
            && WindowTaskMatcher.resolveAuthoritativeInstance(null, null, null, null, null).isEmpty(),
            "no known owner leaves the window unattributed");

        PendingCandidate a = new PendingCandidate(1, "A", "Editor", "editor-bin", 1_000);
        PendingCandidate b = new PendingCandidate(1, "B", "Editor", "editor-bin", 2_000);
        List<PendingCandidate> pending = new ArrayList<>(List.of(a, b));
        String owner = WindowTaskMatcher.resolveAuthoritativeInstance("", "", "B", "", "");
        int index = match(pending, owner, "editor", 3_000);
        check(index == 1 && pending.remove(index) == b && pending.equals(List.of(a)),
            "B's native editor opens first and leaves A's identical launch queued");
        String x11 = WindowTaskMatcher.resolveAuthoritativeInstance("B", "", "A", "", "");
        check(match(pending, x11, "editor", 3_000) == -1 && match(pending, x11, "", 3_000) == -1,
            "X11 ownership excludes both app ID matches and recent launches from A");
        check(match(pending, "", "editor", 3_000) == -1 && match(pending, null, null, 3_000) == -1,
            "unknown owner cannot claim even the only pending launch");
        check(match(pending, "A", "org.example.EDITOR", 15_000) == 0,
            "late /proc owner can still claim A by WM class substring");
        check(match(pending, "A", "EDITOR-BIN", 31_000) == 0
            && match(pending, "A", "editor", 31_001) == -1,
            "exec basename matches through 30 seconds and all metadata expires after that");

        String sole = WindowTaskMatcher.resolveAuthoritativeInstance("", "", "", "", "A");
        check(match(pending, sole, null, 13_000) == 0 && match(pending, sole, "unrelated", 13_001) == -1,
            "single-instance fallback includes 12 seconds and expires immediately after");
        PendingCandidate other = new PendingCandidate(1, "A", "Viewer", "view", 1_500);
        check(match(List.of(a, other, b), "A", "unknown", 3_000) == 1,
            "fallback selects the newest launch within A despite a newer B launch");
        check(match(List.of(a, other, b), "A", "editor", 3_000) == 0,
            "matching metadata beats a more recent fallback");
        check(match(List.of(a, b, a), "A", "editor", 3_000) == 0,
            "matching launches within an instance retain FIFO order");
        check(match(List.of(a, b), "B", "editor", 1_999) == -1,
            "future timestamps cannot supply a match");
    }

    private static int match(List<PendingCandidate> pending, String instance, String appId, long now) {
        return WindowTaskMatcher.matchPendingLaunchIndex(pending, instance, appId, now, 30_000, 12_000);
    }

    private static void testPendingGenerations() {
        long[] live = {1};
        WindowTaskMatcher.PendingQueue<PendingCandidate> queue = new WindowTaskMatcher.PendingQueue<>(() -> live[0], p -> true);
        PendingCandidate old = new PendingCandidate(1, "A", "Editor", "", 100);
        queue.add(old);
        live[0] = 2;
        check(queue.take(2, "A", "Editor", 200) == null, "new window cannot consume previous launch");
        PendingCandidate first = new PendingCandidate(2, "A", "Editor", "", 201);
        queue.add(first);
        for (int i = 1; i < 8; ++i) queue.add(new PendingCandidate(2, "A", "Editor", "", 201 + i));
        queue.add(old);
        queue.clear(1);
        check(queue.take(1, "A", "Editor", 210) == null, "late previous window cannot consume new launch");
        check(queue.take(2, "A", "Editor", 210) == first, "late splash cannot evict new launch at capacity");
        queue.clear(2);
        check(queue.take(2, "A", "Editor", 211) == null, "cleanup retires its generation");
    }

    private static void testSessionReplacement() {
        // Instance B keeps the compositor running while instance A restarts.
        PendingCandidate old = new PendingCandidate(1, "A", "Editor", "", 100);
        PendingCandidate splash = new PendingCandidate(1, "A", "Viewer", "", 101);
        PendingCandidate other = new PendingCandidate(1, "B", "Editor", "", 102);
        List<PendingCandidate> live = new ArrayList<>(List.of(old, splash, other));
        WindowTaskMatcher.PendingQueue<PendingCandidate> queue =
            new WindowTaskMatcher.PendingQueue<>(() -> 1, live::contains);
        queue.add(old);
        queue.add(splash);
        queue.add(other);
        check(queue.take(1, "A", "Viewer", 103) == splash, "splash belongs to the first session");
        live.remove(old);
        live.remove(splash);
        check(!queue.requeue(splash, 104), "old splash cannot rejoin a replacement session");
        check(queue.take(1, "A", "Editor", 105) == null, "old launcher cannot label a new window");
        PendingCandidate fresh = new PendingCandidate(1, "A", "Editor", "", 106);
        live.add(fresh);
        queue.add(fresh);
        queue.add(old);
        check(queue.take(1, "A", "Editor", 107) == fresh, "replacement launch retained");
        check(queue.take(1, "B", "Editor", 107) == other, "other session unaffected");
    }

    private static void testPendingRevocation() {
        long[] live = {1};
        WindowTaskMatcher.PendingQueue<PendingCandidate> queue = new WindowTaskMatcher.PendingQueue<>(() -> live[0], p -> true);
        PendingCandidate first = new PendingCandidate(1, "A", "Editor", "", 100);
        PendingCandidate second = new PendingCandidate(1, "A", "Editor", "", 101);
        WindowTaskMatcher.PendingRegistration cancel = queue.add(first);
        queue.add(second);
        check(queue.take(1, "A", "editor", 110) == first, "splash consumes first launch");
        check(queue.requeue(first, 120), "splash can restore a successful launch");
        cancel.revoke();
        cancel.revoke();
        check(queue.take(1, "A", "editor", 130) == second, "cancel leaves identical sibling intact");
        check(queue.take(1, "A", "editor", 130) == null, "cancel removes restored launch");
        check(!queue.requeue(first, 140), "late splash cannot resurrect revoked launch");
        live[0] = 2;
        check(!queue.requeue(second, 150), "old splash cannot cross generations");
    }

    private static void testDesktopHandoff() {
        class Host implements DesktopHostSlot.Host {
            long token;
            int calls;
            Host(long token) { this.token = token; }
            @Override public long ownerToken() { return token; }
            @Override public boolean isDesktopHostAlive() { return true; }
        }
        List<Runnable> main = new ArrayList<>();
        DesktopHostSlot<Host> slot = new DesktopHostSlot<>(main::add);
        Host a = new Host(1), b = new Host((1L << 32) + 1);
        slot.register(a);
        slot.post(0, h -> h.calls++);
        slot.register(b);
        slot.post(a.token, h -> h.calls++);
        slot.unregister(a);
        slot.post(b.token, h -> h.calls++);
        main.forEach(Runnable::run);
        check(slot.active() == b && a.calls == 0 && b.calls == 1, "stale listener, WM event and unregister ignored");
        main.clear();
        slot.post(b.token, h -> h.calls++);
        b.token++;
        main.forEach(Runnable::run);
        check(b.calls == 1, "same listener reopens with new owner token");
    }

    public static void main(String[] args) {
        testWindowAttribution();
        testPendingGenerations();
        testSessionReplacement();
        testPendingRevocation();
        testDesktopHandoff();

        /* 1. Existing window matching for single-instance relaunch */
        int sKey = WindowTaskMatcher.matchWindowScore("archarm", "wps-office-wps.desktop", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sExact = WindowTaskMatcher.matchWindowScore("archarm", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sTerm = WindowTaskMatcher.matchWindowScore("", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sSuffix = WindowTaskMatcher.matchWindowScore("archarm", "", "org.mozilla.firefox",
            "archarm", "firefox.desktop", "firefox", "firefox");
        int sKeySuffix = WindowTaskMatcher.matchWindowScore("archarm", "", "firefox",
            "archarm", "org.mozilla.firefox.desktop", "", "");
        check(sKey > sExact && sExact > sTerm && sTerm > sSuffix && sSuffix > 0 && sKeySuffix > 0,
            "score order: " + sKey + "," + sExact + "," + sTerm + "," + sSuffix + "," + sKeySuffix);
        check(WindowTaskMatcher.matchWindowScore("archarm", "ghidra.desktop", "",
            "archarm", "ghidra.desktop", "", "ghidrarun") > 0, "appKey fallback when appId empty");
        check(WindowTaskMatcher.matchWindowScore("ubuntu", "firefox.desktop", "firefox",
            "archarm", "firefox.desktop", "firefox", "firefox") == 0, "cross-instance isolated");
        check(WindowTaskMatcher.matchWindowScore("archarm", "wps-office-pdf.desktop", "wpspdf",
            "archarm", "wps-office-wps.desktop", "wps", "wps") == 0, "no substring false match");

        /* 2. Topmost child lookup for xdg_toplevel.set_parent */
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2}, new int[]{0, 1}, new long[]{10, 2}, 2) == 2,
            "direct child wins even with smaller seq than parent");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{10, 9, 1}, 3) == 3,
            "descends full chain");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 3,
            "picks most recently active direct child");
        check(WindowTaskMatcher.topmostChildWindow(2, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 4,
            "descends from sibling without jumping across");
        check(WindowTaskMatcher.topmostChildWindow(3, new int[]{1, 2, 3}, new int[]{0, 1, 1}, new long[]{1, 2, 8}, 3) == 0,
            "leaf returns 0");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{1, 2, 3}, 0) == 0,
            "empty returns 0");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{3, 1, 2}, new long[]{1, 2, 3}, 3) == 3,
            "cycle terminates safely");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 3, 2}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected cycle ignored");

        /* 2b. Selective modal-edge traversal for xdg-dialog-v1 3-state Z-order */
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 0,
            "A -> B(non-modal) -> C(modal of B) must NOT lift C when selecting A");
        check(WindowTaskMatcher.topmostLiftableChildWindow(2,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 3,
            "A -> B(non-modal) -> C(modal of B) DOES lift C when selecting B");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, true}, new long[]{10, 5, 1}, 3) == 3,
            "A -> B(modal) -> C(modal) lifts through full modal chain to C");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, false}, new long[]{10, 5, 99}, 3) == 2,
            "A -> B(modal) -> C(non-modal) stops at B");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4, 5}, new int[]{0, 1, 1, 2, 3},
                new boolean[]{false, false, true, true, true}, new long[]{1, 100, 5, 200, 2}, 5) == 5,
            "skips higher-seq non-modal sibling B->D and follows modal sibling C->E");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 3},
                new boolean[]{false, true, true, false}, new long[]{1, 5, 10, 50}, 4) == 3,
            "picks higher-seq modal sibling C and stops before non-modal child D");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 3,
            "liftable cycle terminates safely");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, false}, new long[]{1, 2, 3}, 3) == 2,
            "mixed cycle stops before non-liftable edge");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 3, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected liftable cycle ignored");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{1, 2}, new boolean[]{true, true}, new long[]{10, 20}, 2) == 0,
            "self-parent edges ignored");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{false, false}, new long[]{1, 2}, 2) == 0,
            "all non-liftable returns 0");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, null, new long[]{1, 2, 3}, 3) == 3,
            "null liftable matches topmostChildWindow");
        check(WindowTaskMatcher.topmostLiftableChildWindow(0,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{true, true}, new long[]{1, 2}, 2) == 0,
            "non-positive rootId returns 0");

        /* 3. Splash-to-main handoff hold eligibility */
        check(WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, 780L, false),
            "non-interactive splash close holds for handoff");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(12, false, false, 780L, false),
            "child dialog does not hold");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, true, false, 780L, false),
            "user-requested close finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, true, 780L, false),
            "interacted window finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, 780L, true),
            "splash with newer window already mapped finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, WindowTaskMatcher.SPLASH_MAX_OPEN_MS, false),
            "long-lived window finishes immediately");

        /* 4. Unified active count and UI labels (tested in both zh-CN and en) */
        I18n.initFromDirectory(new File("build/i18n-assets/i18n"), "zh-CN", Locale.SIMPLIFIED_CHINESE);
        check(WindowTaskMatcher.countActiveItems(2, 1, 3) == 6, "sum active items");
        check(WindowTaskMatcher.countActiveItems(-1, 0, 2) == 2, "negative clamped to 0");
        check("5 个运行中".equals(WindowTaskMatcher.formatBannerRunningLabel(2, 5)), "banner with active items");
        check("2 个实例".equals(WindowTaskMatcher.formatBannerRunningLabel(2, 0)), "banner with running instances only");
        check("".equals(WindowTaskMatcher.formatBannerRunningLabel(0, 0)), "banner idle empty");
        check("3 个运行中".equals(WindowTaskMatcher.formatInstanceChipLabel(3, false)), "chip non-zero");
        check("已就绪".equals(WindowTaskMatcher.formatInstanceChipLabel(0, false)), "card chip zero");
        check("0 个运行中".equals(WindowTaskMatcher.formatInstanceChipLabel(0, true)), "hero chip zero");
        check("空闲（无运行中实例）".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(0, 0, 0, 0)),
            "conn status idle");
        check("运行中 · 1 个实例 · 0 个运行中".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "conn status running zero items");
        check("运行中 · 2 个实例 · 3 个窗口 · 1 个终端 · 2 个后台进程".equals(
            WindowTaskMatcher.formatConnectionStatusSubtitle(2, 3, 1, 2)), "conn status itemized");

        I18n.setLanguage("en", Locale.US);
        check("Running · 1 instance · 0 running".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "en conn status singular");
        check("Running · 2 instances · 3 windows · 1 terminal · 2 background processes".equals(
            WindowTaskMatcher.formatConnectionStatusSubtitle(2, 3, 1, 2)), "en conn status itemized");

        /* 5. Multi-Resume FocusStack lifecycle & focus sync */
        WindowTaskMatcher.FocusStack<String[]> stack = new WindowTaskMatcher.FocusStack<>();
        String[] actA = { "A", "alive" };
        String[] actB = { "B", "alive" };
        String[] actC = { "C", "alive" };
        java.util.function.Predicate<String[]> alive = a -> a != null && "alive".equals(a[1]);

        check(stack.top(alive) == null && stack.size(alive) == 0, "focusStack initially empty");
        stack.onResumed(actA, alive);
        check(stack.top(alive) == actA && stack.size(alive) == 1, "resume A -> top A");
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB && stack.size(alive) == 2, "multi-resume A+B -> top B");

        /* Close/pause B -> falls back to A without emptying stack */
        check(!stack.onPaused(actB, alive), "pausing B leaves A active");
        check(stack.top(alive) == actA && stack.size(alive) == 1, "after closing B -> top falls back to A");

        /* Re-resume B, focus A without pausing B -> A promoted to top */
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB, "re-resume B -> top B");
        check(stack.onFocused(actA, alive), "focus resumed A returns true");
        check(stack.top(alive) == actA && stack.size(alive) == 2, "focus A promotes A above B");

        /* Stray focus on non-resumed C is ignored */
        check(!stack.onFocused(actC, alive), "focus non-resumed C returns false");
        check(stack.top(alive) == actA && stack.size(alive) == 2, "stray focus leaves stack intact");

        /* Duplicate resume moves to top without duplicating */
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB && stack.size(alive) == 2, "duplicate resume deduplicates");

        /* Finishing/destroyed ref automatically pruned */
        actB[1] = "finishing";
        check(stack.top(alive) == actA && stack.size(alive) == 1, "finishing B pruned -> falls back to A");

        /* Close remaining A -> stack empties and top returns null */
        check(stack.onPaused(actA, alive), "pausing last activity A empties stack");
        check(stack.top(alive) == null && stack.size(alive) == 0, "close all -> null");

        /* 6. BAL transition grace delay during brief onPause -> onResume window launch gaps */
        long grace = WindowTaskMatcher.BAL_TRANSITION_GRACE_MS;
        check(grace > 0L, "BAL_TRANSITION_GRACE_MS positive");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 1000L, grace) == grace - 9L,
            "in-flight launch 9ms ago returns remaining grace");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L, 1000L, grace) == grace,
            "in-flight launch at exact launch timestamp returns full grace");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 995L, 1000L, grace) == 0L,
            "negative elapsed returns 0 (no deferral on invalid timestamp)");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L + grace, 1000L, grace) == 0L,
            "elapsed == grace returns 0 (no further deferral)");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L + grace + 50L, 1000L, grace) == 0L,
            "elapsed > grace returns 0");
        check(WindowTaskMatcher.balTransitionDelayMs(false, 1009L, 1000L, grace) == 0L,
            "no in-flight launch returns 0 immediately");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 0L, grace) == 0L
            && WindowTaskMatcher.balTransitionDelayMs(true, 1009L, -5L, grace) == 0L
            && WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 1000L, 0L) == 0L,
            "non-positive lastLaunch or grace returns 0");

        System.out.println("WindowTaskMatcherTest: " + passed + " checks passed");
    }
}
