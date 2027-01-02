package today.honkai.oronix.platform;

/** Identity observed at window open. Linux sessions can contain several signal groups. */
public final class ClientProcess {
    public final int pid, pgid, sid;
    private final long startTicks;

    private ClientProcess(int pid, int pgid, int sid, long startTicks) {
        this.pid = pid;
        this.pgid = pgid;
        this.sid = sid;
        this.startTicks = startTicks;
    }

    /** /proc/PID/stat fields 1, 5, 6 and 22. The command can include spaces and ')'. */
    static ClientProcess parse(String stat) {
        if (stat == null) return null;
        int space = stat.indexOf(' '), end = stat.lastIndexOf(')');
        if (space <= 0 || end <= space) return null;
        String[] fields = stat.substring(end + 1).trim().split("\\s+", 21);
        if (fields.length < 20) return null;
        try {
            int pid = Integer.parseInt(stat.substring(0, space));
            int pgid = Integer.parseInt(fields[2]), sid = Integer.parseInt(fields[3]);
            long start = Long.parseLong(fields[19]);
            if (pid <= 0 || pgid <= 0 || sid <= 0 || start < 0) return null;
            return new ClientProcess(pid, pgid, sid, start);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    boolean inLaunchGroup(boolean x11, String instance, String launchInstance, int leader) {
        return !x11 && !instance.isEmpty() && instance.equals(launchInstance)
            && leader > 1 && (pid == leader || pgid == leader);
    }

    /** Keep the observation object while it is valid so old menus cannot follow a group change. */
    ClientProcess refresh(ClientProcess now) {
        if (now == null || pid != now.pid || startTicks != now.startTicks) return null;
        return pgid == now.pgid && sid == now.sid ? this : now;
    }

    boolean canSignal(boolean x11, int selfPid, int[] protectedPids) {
        if (x11 || pid <= 1 || pid == selfPid) return false;
        for (int p : protectedPids) if (p == pid) return false;
        return true;
    }
}
