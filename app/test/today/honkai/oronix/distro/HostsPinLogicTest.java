package today.honkai.oronix.distro;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collections;

/** Standalone host unit test for HostsPinLogic (no Android/JUnit dependencies). */
public final class HostsPinLogicTest {
    private static int failures = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            failures++;
            System.err.println("FAIL: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        check("mirrors.tuna.tsinghua.edu.cn".equals(HostsPinLogic.hostOf("https://mirrors.tuna.tsinghua.edu.cn/alpine")),
            "hostOf strips scheme and path");
        check("mirrors.ustc.edu.cn".equals(HostsPinLogic.hostOf("http://mirrors.ustc.edu.cn/alpine")),
            "hostOf handles http");
        check(HostsPinLogic.hostOf("https://223.5.5.5/alpine") == null, "hostOf rejects IPv4 literal");
        check(HostsPinLogic.hostOf("https://[2a04:4e42:7c::644]/alpine") == null, "hostOf rejects IPv6 literal");
        check(HostsPinLogic.hostOf(null) == null, "hostOf is null-safe");
        check(HostsPinLogic.hostOf("") == null, "hostOf is empty-safe");

        InetAddress v4 = InetAddress.getByName("101.6.15.130");
        InetAddress v6 = InetAddress.getByName("2a04:4e42:7c::644");
        String pinned = HostsPinLogic.hostsPinContent("mirrors.tuna.tsinghua.edu.cn", Arrays.asList(v6, v4));
        check(pinned != null && pinned.contains("101.6.15.130\tmirrors.tuna.tsinghua.edu.cn"),
            "pin line uses the first IPv4 address");
        check(pinned.contains("127.0.0.1\tlocalhost") && pinned.contains("::1\tlocalhost"),
            "loopback lines are preserved");
        check(HostsPinLogic.hostsPinContent("mirrors.tuna.tsinghua.edu.cn", Collections.singletonList(v6)) == null,
            "resolution without IPv4 means no pin");
        check(HostsPinLogic.hostsPinContent("mirrors.tuna.tsinghua.edu.cn", Collections.emptyList()) == null,
            "empty resolution means no pin");
        check(HostsPinLogic.hostsPinContent(null, Arrays.asList(v4)) == null, "null host means no pin");

        check(HostsPinLogic.isNetworkLevelFailure("ERROR: https://x/alpine/v3.21/main: temporary error (try again later)"),
            "temporary error is a network-level failure");
        check(!HostsPinLogic.isNetworkLevelFailure("WARNING: Ignoring https://x: Permission denied"),
            "HTTP-level denial is not network-level");
        check(!HostsPinLogic.isNetworkLevelFailure(null), "null output is not network-level");

        if (failures > 0) {
            System.err.println(failures + " check(s) failed");
            System.exit(1);
        }
        System.out.println("HostsPinLogicTest: all checks passed");
    }
}