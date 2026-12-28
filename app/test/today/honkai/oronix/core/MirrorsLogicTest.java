package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class MirrorsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static MirrorsLogic.Mirrors parse(String json) throws IOException {
        return MirrorsLogic.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static String rejection(String json) {
        try {
            parse(json);
            return null;
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    private static String mirrorsJson(String nix, String github, String defaults) {
        return "{\"defaults\":{" + defaults + "},\"github\":[" + github + "],\"nix\":{" + nix + "}}";
    }

    private static final String OFFICIAL = "\"official\":{\"channels\":\"https://channels.nixos.org\","
        + "\"name\":\"Official\",\"region\":\"global\",\"store\":\"https://cache.nixos.org\"}";
    private static final String TUNA = "\"tuna\":{\"backup\":\"official\",\"channels\":\"https://t.example/nix-channels\","
        + "\"name\":\"TUNA\",\"region\":\"cn\",\"store\":\"https://t.example/nix-channels/store\"}";

    public static void main(String[] args) throws Exception {
        MirrorsLogic.Mirrors asset = MirrorsLogic.active();
        check(asset.nix.containsKey("official") && asset.nix.containsKey("tuna"), "the APK asset lists official and tuna");
        check(asset.github.equals(Arrays.asList("https://hk.gh-proxy.org", "https://gh-proxy.com")),
            "the APK asset lists the GitHub accelerators in order");
        for (MirrorLogic.MirrorSpec m : asset.nix.values()) {
            check(m.isComplete() && m.store.startsWith("https://") && m.channels.startsWith("https://"),
                "asset mirror " + m.id + " has https store and channels URLs");
        }

        MirrorsLogic.Mirrors m = parse(mirrorsJson(OFFICIAL + "," + TUNA,
            "\"https://gh.example/\"", "\"*\":\"official\",\"zh\":\"tuna\""));
        MirrorLogic.MirrorSpec tuna = m.nix.get("tuna");
        check("tuna".equals(tuna.id) && "TUNA".equals(tuna.name) && "cn".equals(tuna.region)
            && "official".equals(tuna.backup) && "https://t.example/nix-channels/store".equals(tuna.store)
            && "https://t.example/nix-channels".equals(tuna.channels), "parses a mirror");
        check(m.nix.get("official").backup.isEmpty(), "a mirror without backup has none");
        check(m.github.equals(Arrays.asList("https://gh.example")), "normalizes GitHub accelerator prefixes");

        check("tuna".equals(m.defaultMirrorId("zh-CN")) && "tuna".equals(m.defaultMirrorId("zh_TW"))
            && "tuna".equals(m.defaultMirrorId("ZH")), "Chinese tags use the zh default");
        check("official".equals(m.defaultMirrorId("en-US")) && "official".equals(m.defaultMirrorId(""))
            && "official".equals(m.defaultMirrorId(null)), "other languages use the default for any language");

        check(parse(mirrorsJson(OFFICIAL, "", "\"*\":\"official\"")).github.isEmpty(), "accelerators may be absent");
        check(rejection(mirrorsJson(OFFICIAL, "", "\"zh\":\"official\"")) != null,
            "rejects defaults without a default for any language");
        check(rejection(mirrorsJson(OFFICIAL, "", "\"*\":\"nope\"")) != null, "rejects a default naming no mirror");
        check(rejection(mirrorsJson(TUNA, "", "\"*\":\"tuna\"")) != null, "rejects a backup naming no mirror");
        check(rejection(mirrorsJson(OFFICIAL.replace("https://cache", "http://cache"), "", "\"*\":\"official\"")) != null,
            "rejects a store that is not https");
        check(rejection(mirrorsJson("\"x\":{\"store\":\"https://s.example\"}", "", "\"*\":\"x\"")) != null,
            "rejects a mirror without channels");
        check(rejection(mirrorsJson(OFFICIAL, "\"http://gh.example\"", "\"*\":\"official\"")) != null,
            "rejects an accelerator that is not https");

        System.out.println("MirrorsLogicTest: " + passed + " checks passed");
    }
}
