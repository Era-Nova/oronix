package today.honkai.oronix.platform;

public final class ClientProcessTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static ClientProcess client(int pid, int group, int session, long start) {
        return ClientProcess.parse(pid + " (Web Content (1)) S 42 " + group + " " + session
            + " 0 -1 0 0 0 0 0 0 0 0 0 20 0 1 0 " + start + " 123");
    }

    public static void main(String[] args) {
        ClientProcess child = client(5010, 5000, 5000, 123);
        check(child.inLaunchGroup(false, "A", "A", 5000), "group member");
        check(client(5000, 5000, 5000, 100).inLaunchGroup(false, "A", "A", 5000), "launcher");
        check(!child.inLaunchGroup(false, "A", "B", 5000)
            && !child.inLaunchGroup(false, "", "", 5000), "instance mismatch");
        check(!child.inLaunchGroup(true, "A", "A", 5000)
            && !child.canSignal(true, 42, new int[0]), "X11 proxy has no target");
        ClientProcess separate = client(5010, 5010, 5000, 123);
        int[] protectedPids = {4000, 5000};
        check(!separate.inLaunchGroup(false, "A", "A", 5000)
            && separate.canSignal(false, 42, protectedPids), "same SID, direct client only");
        check(!client(4000, 4000, 4000, 1).canSignal(false, 42, protectedPids)
            && !child.canSignal(false, 5010, protectedPids)
            && !client(1, 1, 1, 0).canSignal(false, 42, protectedPids), "protected, self and init");
        check(child.refresh(client(5010, 5000, 5000, 123)) == child && child.refresh(separate) == separate
            && child.refresh(client(5010, 5000, 5000, 124)) == null && child.refresh(null) == null,
            "stale process, changed group or reused PID");
        check(ClientProcess.parse("77 (truncated) S 1 2 3") == null, "stat missing start time");
    }
}
