package today.honkai.oronix.gpu;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.core.GuestConfigLogic;

/** Pure-JVM tests for the packages channel's gpu.json: GPU ids, matching, defaults, installed drivers and one-tap. */
public final class GpuCatalogLogicTest {
    private static int passed = 0;

    private static final String S = "/nix/store/";
    private static final String H = "0123456789abcdfghijklmnpqrsvwxyz";

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static String out(String side, String id, String version) {
        return S + H + "-oronix-gpu-" + side + "-" + id + "-" + version;
    }

    private static String version(String id, String version, String date, int minApi, boolean host, boolean guest) {
        StringBuilder sb = new StringBuilder("{\"version\":\"").append(version).append("\",\"date\":\"").append(date)
            .append("\",\"vulkanApiVersion\":\"1.4.335\"");
        if (host) {
            sb.append(",\"host\":{\"out\":\"").append(out("host", id, version)).append("\",\"minApi\":")
                .append(minApi).append('}');
        }
        if (guest) sb.append(",\"guest\":{\"out\":\"").append(out("guest", id, version)).append("\"}");
        return sb.append('}').toString();
    }

    private static final String JSON = "{\"drivers\":["
        + "{\"id\":\"panvk-kirin990\",\"kind\":\"panvk\",\"name\":\"PanVK Kirin 990\","
        + "\"description\":{\"en\":\"Kirin 990\",\"zh-CN\":\"\u9e92\u9e9f 990\"},"
        + "\"match\":[{\"gpu\":\"mali\",\"models\":[\"g76\"],\"vendors\":[\"huawei\",\"honor\"],"
        + "\"env\":{\"PANVK_KBASE_DRI3\":\"1\"},\"defaultHost\":false}],"
        + "\"versions\":[" + version("panvk-kirin990", "26.0.0", "2026-12-01", 29, true, true) + "]},"
        + "{\"id\":\"turnip-8g2-oneui\",\"kind\":\"turnip\",\"name\":\"Turnip 8 Gen 2 One UI\","
        + "\"description\":{\"en\":\"One UI\"},"
        + "\"match\":[{\"gpu\":\"adreno\",\"models\":[740],\"vendors\":[\"samsung\"]}],"
        + "\"versions\":[" + version("turnip-8g2-oneui", "26.1.0", "2026-12-10", 29, true, false) + "]},"
        + "{\"id\":\"turnip-peanuts\",\"kind\":\"turnip\",\"name\":\"Turnip Peanuts\",\"description\":{\"en\":\"p\"},"
        + "\"match\":[{\"gpu\":\"adreno\",\"from\":600,\"to\":799}],"
        + "\"versions\":[" + version("turnip-peanuts", "2.0", "2026-12-12", 29, true, true) + "]},"
        + "{\"id\":\"turnip-peanuts-a8xx\",\"kind\":\"turnip\",\"name\":\"Turnip Peanuts A8xx\","
        + "\"description\":{\"en\":\"p8\"},\"match\":[{\"gpu\":\"adreno\",\"from\":800,\"to\":999}],"
        + "\"versions\":[" + version("turnip-peanuts-a8xx", "1.0", "2026-12-12", 33, true, true) + "]},"
        + "{\"id\":\"panvk-universal\",\"kind\":\"panvk\",\"name\":\"PanVK\",\"description\":{\"en\":\"Mali\"},"
        + "\"match\":[{\"gpu\":\"mali\",\"models\":[\"g76\",\"g715\",\"g1-ultra\"],"
        + "\"env\":{\"PANVK_KBASE_DRI3\":\"1\"},\"defaultHost\":false}],"
        + "\"versions\":[" + version("panvk-universal", "26.1.0", "2026-12-20", 29, true, true) + ","
        + version("panvk-universal", "26.0.0", "2026-12-01", 29, true, true) + "]}"
        + "]}";

    public static void main(String[] args) throws IOException {
        GpuCatalogLogic.GpuCatalog catalog =
            GpuCatalogLogic.parse(new ByteArrayInputStream(JSON.getBytes(StandardCharsets.UTF_8)));
        testGpuIdParsing();
        testParsing(catalog);
        testMatching(catalog);
        testDefaults(catalog);
        testIdentifyAndMove(catalog);
        testUpdateAndEnv(catalog);
        testOneTap(catalog);
        System.out.println("GpuCatalogLogicTest: " + passed + " checks passed");
    }

    private static GpuCatalogLogic.GpuId id(String renderer, String manufacturer) {
        return GpuCatalogLogic.GpuId.parse(renderer, manufacturer);
    }

    private static void testGpuIdParsing() {
        GpuCatalogLogic.GpuId a = id("Adreno (TM) 740", "Samsung");
        check("adreno".equals(a.gpu) && "740".equals(a.model) && "samsung".equals(a.vendor), "Adreno 740 on Samsung");
        check("Adreno 740".equals(a.display()) && a.named(), "Adreno display");
        check("830".equals(id("Adreno (TM) 830", "Xiaomi").model), "Adreno 830");
        GpuCatalogLogic.GpuId m = id("Mali-G76 MC16", "HUAWEI");
        check("mali".equals(m.gpu) && "g76".equals(m.model) && "huawei".equals(m.vendor), "Mali-G76 on Huawei");
        check("Mali-G76".equals(m.display()), "Mali display");
        check("g715".equals(id("Mali-G715-Immortalis MC11", "Google").model), "Mali-G715 Immortalis");
        check("g925".equals(id("Immortalis-G925 MC12", "vivo").model), "Immortalis-G925");
        check("g1-ultra".equals(id("Mali-G1-Ultra MC12", "OPPO").model), "Mali G1-Ultra");
        check("g1-ultra".equals(id("Mali G1 Ultra", "OPPO").model), "Mali G1 Ultra with spaces");
        GpuCatalogLogic.GpuId x = id("PowerVR Rogue GE8320", "");
        check(!x.named() && "".equals(x.gpu) && "PowerVR Rogue GE8320".equals(x.display()), "unnamed GPU");
        check(!id(null, null).named(), "null renderer");
    }

    private static void testParsing(GpuCatalogLogic.GpuCatalog c) {
        check(c.drivers.size() == 5, "five drivers in order");
        GpuCatalogLogic.Driver k = c.driver("panvk-kirin990");
        check(k != null && "panvk".equals(k.kind) && "PanVK Kirin 990".equals(k.name), "driver fields");
        check("\u9e92\u9e9f 990".equals(k.description(true)) && "Kirin 990".equals(k.description(false)),
            "localized description");
        check("One UI".equals(c.driver("turnip-8g2-oneui").description(true)), "description falls back to en");
        GpuCatalogLogic.Match km = k.match.get(0);
        check(!km.defaultHost && "1".equals(km.env.get("PANVK_KBASE_DRI3")), "defaultHost=false and env parsed");
        check(c.driver("turnip-8g2-oneui").match.get(0).models.contains("740"), "numeric model parsed as string");
        check(c.driver("turnip-8g2-oneui").match.get(0).defaultHost, "defaultHost defaults to true");
        GpuCatalogLogic.Driver u = c.driver("panvk-universal");
        check("26.1.0".equals(u.versions.get(0).version) && u.version("26.0.0") != null, "versions newest first");
        check(!c.driver("turnip-8g2-oneui").provides(GpuCatalogLogic.Side.GUEST)
            && c.driver("turnip-8g2-oneui").provides(GpuCatalogLogic.Side.HOST), "host-only driver");
        check(c.driver("nonexistent") == null, "unknown driver id");
    }

    private static void testMatching(GpuCatalogLogic.GpuCatalog c) {
        List<GpuCatalogLogic.Driver> s740 = c.matching(id("Adreno (TM) 740", "samsung"));
        check(s740.size() == 2 && "turnip-8g2-oneui".equals(s740.get(0).id)
            && "turnip-peanuts".equals(s740.get(1).id), "Samsung Adreno 740 matches vendor entry, then range");
        List<GpuCatalogLogic.Driver> x740 = c.matching(id("Adreno (TM) 740", "xiaomi"));
        check(x740.size() == 1 && "turnip-peanuts".equals(x740.get(0).id), "vendor field must hold");
        check(c.matching(id("Adreno (TM) 830", "")).get(0).id.equals("turnip-peanuts-a8xx"), "range from/to");
        check(c.matching(id("Adreno (TM) 530", "")).isEmpty(), "below every range");
        List<GpuCatalogLogic.Driver> hw = c.matching(id("Mali-G76 MC16", "HUAWEI"));
        check(hw.size() == 2 && "panvk-kirin990".equals(hw.get(0).id), "Huawei G76 matches Kirin driver first");
        check(c.matching(id("Mali-G76 MC4", "samsung")).size() == 1, "non-Huawei G76 matches universal only");
        check(c.matching(id("Mali-G57", "")).isEmpty(), "model not listed");
        check(c.matching(id("PowerVR", "")).isEmpty(), "unnamed GPU matches nothing");
        check(c.matching(id("Mali-G76", "")).stream().noneMatch(d -> d.kind.equals("turnip")),
            "gpu field must hold");
    }

    private static void testDefaults(GpuCatalogLogic.GpuCatalog c) {
        GpuCatalogLogic.GpuId s740 = id("Adreno (TM) 740", "samsung");
        GpuCatalogLogic.Choice host = c.defaultFor(s740, GpuCatalogLogic.Side.HOST, 34);
        check(host != null && "turnip-8g2-oneui".equals(host.driver.id), "default host is the first match with a host build");
        GpuCatalogLogic.Choice guest = c.defaultFor(s740, GpuCatalogLogic.Side.GUEST, 34);
        check(guest != null && "turnip-peanuts".equals(guest.driver.id), "default guest skips host-only drivers");

        GpuCatalogLogic.GpuId hw = id("Mali-G76", "huawei");
        check(c.defaultFor(hw, GpuCatalogLogic.Side.HOST, 34) == null, "defaultHost=false leaves the host on System Vulkan");
        GpuCatalogLogic.Choice hwGuest = c.defaultFor(hw, GpuCatalogLogic.Side.GUEST, 34);
        check(hwGuest != null && "panvk-kirin990".equals(hwGuest.driver.id), "defaultHost=false keeps the guest default");
        check(c.lowestDefaultHostMinApi(hw) == 0, "no default host build listed");

        GpuCatalogLogic.GpuId a830 = id("Adreno (TM) 830", "");
        check(c.defaultFor(a830, GpuCatalogLogic.Side.HOST, 31) == null, "host build needs a newer Android");
        check(c.defaultFor(a830, GpuCatalogLogic.Side.HOST, 0) != null, "unknown SDK accepts any host build");
        check(c.lowestDefaultHostMinApi(a830) == 33, "lowest default host minApi");
        check(c.defaultFor(a830, GpuCatalogLogic.Side.GUEST, 31) != null, "guest builds ignore minApi");
    }

    private static void testIdentifyAndMove(GpuCatalogLogic.GpuCatalog c) {
        GpuCatalogLogic.Installed a8 = c.identify(out("host", "turnip-peanuts-a8xx", "1.0"), GpuCatalogLogic.Side.HOST, false);
        check("turnip-peanuts-a8xx".equals(a8.driverId) && "1.0".equals(a8.version) && a8.listed != null,
            "longest driver id prefix wins");
        check(a8.movedTo(GpuCatalogLogic.Side.HOST).isEmpty(), "listed at the same path");

        String oldPath = S + "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz-oronix-gpu-guest-panvk-universal-26.0.0";
        GpuCatalogLogic.Installed moved = c.identify(oldPath, GpuCatalogLogic.Side.GUEST, false);
        check("panvk-universal".equals(moved.driverId) && "26.0.0".equals(moved.version), "same id and version at another path");
        check(out("guest", "panvk-universal", "26.0.0").equals(moved.movedTo(GpuCatalogLogic.Side.GUEST)),
            "moves to the path the channel lists for the same version");

        GpuCatalogLogic.Installed dropped = c.identify(out("guest", "panvk-universal", "25.0.0"),
            GpuCatalogLogic.Side.GUEST, false);
        check("panvk-universal".equals(dropped.driverId) && dropped.listed == null
            && dropped.movedTo(GpuCatalogLogic.Side.GUEST).isEmpty(), "dropped version stays where it is");

        GpuCatalogLogic.Installed gone = c.identify(out("host", "turnip-gone", "1.0"), GpuCatalogLogic.Side.HOST, false);
        check(gone.installed() && gone.driverId.isEmpty() && gone.listed == null, "driver no longer listed");

        GpuCatalogLogic.Installed wrongSide = c.identify(out("guest", "turnip-peanuts", "2.0"),
            GpuCatalogLogic.Side.HOST, false);
        check(wrongSide.driverId.isEmpty(), "store name of the other side is not identified");

        GpuCatalogLogic.Installed local = c.identify(S + H + "-oronix-gpu-host-local", GpuCatalogLogic.Side.HOST, true);
        check(local.isLocal() && local.driverId.isEmpty() && local.movedTo(GpuCatalogLogic.Side.HOST).isEmpty(),
            "local import");
        check(!c.identify("", GpuCatalogLogic.Side.HOST, false).installed(), "nothing installed");
    }

    private static void testUpdateAndEnv(GpuCatalogLogic.GpuCatalog c) {
        GpuCatalogLogic.Installed old = c.identify(out("guest", "panvk-universal", "26.0.0"), GpuCatalogLogic.Side.GUEST, false);
        GpuCatalogLogic.Version up = GpuCatalogLogic.update(c, old, GpuCatalogLogic.Side.GUEST, 34);
        check(up != null && "26.1.0".equals(up.version), "newer version offered");
        GpuCatalogLogic.Installed newest = c.identify(out("guest", "panvk-universal", "26.1.0"),
            GpuCatalogLogic.Side.GUEST, false);
        check(GpuCatalogLogic.update(c, newest, GpuCatalogLogic.Side.GUEST, 34) == null, "newest has no update");
        GpuCatalogLogic.Installed dropped = c.identify(out("guest", "panvk-universal", "25.0.0"),
            GpuCatalogLogic.Side.GUEST, false);
        check(GpuCatalogLogic.update(c, dropped, GpuCatalogLogic.Side.GUEST, 34) != null, "dropped version is offered the newest");
        check(GpuCatalogLogic.update(c, GpuCatalogLogic.Installed.NONE, GpuCatalogLogic.Side.GUEST, 34) == null,
            "nothing installed");
        check(GpuCatalogLogic.update(null, old, GpuCatalogLogic.Side.GUEST, 34) == null, "no catalog");

        GpuCatalogLogic.GpuId hw = id("Mali-G76", "huawei");
        Map<String, String> env = GpuCatalogLogic.guestEnv(c, "panvk-kirin990", "panvk", hw);
        check("1".equals(env.get("PANVK_KBASE_DRI3")), "env of the matched entry");
        check(GpuCatalogLogic.guestEnv(c, "panvk-kirin990", "panvk", id("Mali-G76", "samsung")).isEmpty(),
            "no env where the driver does not match");
        check("1".equals(GpuCatalogLogic.guestEnv(c, "", "panvk", id("Mali-G715", "google")).get("PANVK_KBASE_DRI3")),
            "local import uses the first matching driver of its kind");
        check(GpuCatalogLogic.guestEnv(c, "", "turnip", id("Adreno 740", "")).isEmpty(), "turnip entries set no env");
        check("PanVK".equals(GpuCatalogLogic.driverName(c, "panvk-universal"))
            && "turnip-gone".equals(GpuCatalogLogic.driverName(c, "turnip-gone")), "driver name falls back to id");
    }

    private static GpuCatalogLogic.OneTapGpuPlan plan(GpuCatalogLogic.GpuCatalog c, GpuCatalogLogic.GpuId gid,
                                                      String mode, int sdk, boolean crashed,
                                                      GpuCatalogLogic.Installed host, GpuCatalogLogic.Installed guest,
                                                      boolean consumer) {
        return GpuCatalogLogic.planOneTapGpu(c,
            new GpuCatalogLogic.OneTapGpuInput(gid, mode, sdk, crashed, host, guest, consumer));
    }

    private static void testOneTap(GpuCatalogLogic.GpuCatalog c) {
        GpuCatalogLogic.Installed none = GpuCatalogLogic.Installed.NONE;
        String auto = GuestConfigLogic.HOST_GPU_MODE_AUTO;
        GpuCatalogLogic.GpuId s740 = id("Adreno (TM) 740", "samsung");

        check(plan(c, s740, GuestConfigLogic.HOST_GPU_MODE_OFF, 34, false, none, none, true).actionType
            == GpuCatalogLogic.OneTapActionType.HOST_DISABLED, "host off");
        check(plan(null, s740, auto, 34, false, none, none, true).actionType
            == GpuCatalogLogic.OneTapActionType.NO_CATALOG, "no catalog");
        check(plan(c, id("PowerVR", ""), auto, 34, false, none, none, true).actionType
            == GpuCatalogLogic.OneTapActionType.NO_MATCHING_DRIVER, "no matching driver");

        GpuCatalogLogic.OneTapGpuPlan fresh = plan(c, s740, auto, 34, false, none, none, true);
        check(fresh.actionType == GpuCatalogLogic.OneTapActionType.INSTALL && fresh.needsHostAction
            && fresh.needsGuestAction && "turnip-8g2-oneui".equals(fresh.host.driver.id)
            && "turnip-peanuts".equals(fresh.guest.driver.id) && !fresh.hostUsesSystem, "fresh install");
        check(!plan(c, s740, auto, 34, false, none, none, false).needsGuestAction, "no instance follows the global guest");

        GpuCatalogLogic.Installed h = c.identify(out("host", "turnip-8g2-oneui", "26.1.0"), GpuCatalogLogic.Side.HOST, false);
        GpuCatalogLogic.Installed g = c.identify(out("guest", "turnip-peanuts", "2.0"), GpuCatalogLogic.Side.GUEST, false);
        check(plan(c, s740, auto, 34, false, h, g, true).actionType == GpuCatalogLogic.OneTapActionType.UP_TO_DATE,
            "up to date");
        GpuCatalogLogic.OneTapGpuPlan retry = plan(c, s740, auto, 34, true, h, g, true);
        check(retry.needsHostAction && retry.hostIsUpdate && retry.actionType == GpuCatalogLogic.OneTapActionType.UPDATE,
            "host that crashed on load is reinstalled");

        GpuCatalogLogic.GpuId mali = id("Mali-G715", "google");
        GpuCatalogLogic.Installed oldG = c.identify(out("guest", "panvk-universal", "26.0.0"), GpuCatalogLogic.Side.GUEST, false);
        GpuCatalogLogic.OneTapGpuPlan upd = plan(c, mali, auto, 34, false, none, oldG, true);
        check(upd.actionType == GpuCatalogLogic.OneTapActionType.UPDATE && upd.guestIsUpdate && upd.hostUsesSystem
            && upd.host == null && !upd.needsHostAction, "Mali: System Vulkan host, guest updated");

        GpuCatalogLogic.Installed localG = c.identify(S + H + "-oronix-gpu-guest-local", GpuCatalogLogic.Side.GUEST, true);
        GpuCatalogLogic.OneTapGpuPlan overLocalG = plan(c, mali, auto, 34, false, none, localG, true);
        check(overLocalG.guest != null && overLocalG.needsGuestAction && !overLocalG.guestIsUpdate
            && overLocalG.actionType == GpuCatalogLogic.OneTapActionType.INSTALL, "default guest replaces a local import");

        GpuCatalogLogic.Installed localH = c.identify(S + H + "-oronix-gpu-host-local", GpuCatalogLogic.Side.HOST, true);
        GpuCatalogLogic.OneTapGpuPlan overLocalH = plan(c, s740, auto, 34, false, localH, g, true);
        check(overLocalH.host != null && overLocalH.needsHostAction && !overLocalH.hostIsUpdate,
            "default host replaces a local import");

        GpuCatalogLogic.OneTapGpuPlan sys = plan(c, s740, GuestConfigLogic.HOST_GPU_MODE_SYSTEM, 34, false, none, none, true);
        check(sys.hostUsesSystem && sys.host == null && sys.needsGuestAction, "system mode installs only the guest");

        GpuCatalogLogic.GpuId a830 = id("Adreno (TM) 830", "");
        GpuCatalogLogic.OneTapGpuPlan api = plan(c, a830, auto, 31, false, none, none, false);
        check(api.actionType == GpuCatalogLogic.OneTapActionType.INCOMPATIBLE_API && api.requiredHostMinApi == 33,
            "host build needs a newer Android");
        GpuCatalogLogic.OneTapGpuPlan apiGuest = plan(c, a830, auto, 31, false, none, none, true);
        check(apiGuest.actionType == GpuCatalogLogic.OneTapActionType.INSTALL && apiGuest.needsGuestAction
            && !apiGuest.needsHostAction, "guest still installs when the host build needs a newer Android");
    }
}
