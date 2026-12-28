package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Host unit test for the packages channel's store catalog and channel package resolution. */
public final class StoreCatalogLogicTest {
    private static final String FIREFOX_OUT = "/nix/store/0r0hhh3hf8f7pqhrx3w2yi0in0j4vi7r-firefox-146.0";
    private static final String NIRI_OUT = "/nix/store/1k8rd8a6l3wqfdrq0i83ii6y7hgk3a7y-oronix-wm-niri-0.1.0";
    private static final String OBSIDIAN_OUT = "/nix/store/2m6gc1yqzf7j6n0bjz1q9a7wwkyh7a1b-obsidian-1.9.14";
    private static final String OBSIDIAN_DRV = "/nix/store/3n7hd2zrag8k7p1ck02r0b8xxlzi8b2c-obsidian-1.9.14.drv";
    private static int passed = 0;

    private static final String STORE_JSON = "{\n"
        + "  \"categories\": [\n"
        + "    {\"id\": \"internet\", \"name\": {\"en\": \"Internet\", \"zh-CN\": \"网络\"}},\n"
        + "    {\"id\": \"desktop\", \"name\": {\"en\": \"Desktop\", \"zh-CN\": \"桌面\"}},\n"
        + "    {\"id\": \"empty\", \"name\": {\"en\": \"Empty\"}}\n"
        + "  ],\n"
        + "  \"items\": {\n"
        + "    \"firefox\": {\"categories\": [\"internet\"], \"description\": {\"en\": \"Web browser\", \"zh-CN\": \"网页浏览器\"},\n"
        + "      \"name\": {\"en\": \"Firefox\", \"zh-CN\": \"Firefox 浏览器\"}, \"out\": \"" + FIREFOX_OUT + "\",\n"
        + "      \"tags\": [\"browser\"], \"unfree\": false, \"version\": \"146.0\"},\n"
        + "    \"wm-niri\": {\"categories\": [\"desktop\"], \"description\": {\"en\": \"Scrollable tiling for Oronix\"},\n"
        + "      \"name\": {\"en\": \"Niri\"}, \"out\": \"" + NIRI_OUT + "\", \"tags\": [\"wm\"], \"unfree\": false,\n"
        + "      \"version\": \"0.1.0\", \"future\": {\"ignored\": true}},\n"
        + "    \"obsidian\": {\"categories\": [\"desktop\"], \"description\": {\"en\": \"Knowledge base with a browser view\"},\n"
        + "      \"drv\": \"" + OBSIDIAN_DRV + "\", \"name\": {\"en\": \"Obsidian\"}, \"out\": \"" + OBSIDIAN_OUT + "\",\n"
        + "      \"tags\": [\"notes\"], \"unfree\": true, \"version\": \"1.9.14\"}\n"
        + "  }\n"
        + "}\n";

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static StoreCatalogLogic.Catalog parse(String json) throws IOException {
        return StoreCatalogLogic.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static void expectParseFail(String json, String msg) {
        try {
            parse(json);
        } catch (IOException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IOException): " + msg);
    }

    private static List<String> attrs(List<StoreCatalogLogic.Item> items) {
        String[] out = new String[items.size()];
        for (int i = 0; i < out.length; i++) out[i] = items.get(i).attr;
        return Arrays.asList(out);
    }

    public static void main(String[] args) throws IOException {
        StoreCatalogLogic.Catalog cat = parse(STORE_JSON);
        check(cat.items.size() == 3 && cat.categories.size() == 3 && !cat.isEmpty(), "parses categories and items");

        StoreCatalogLogic.Item ff = cat.item("firefox");
        check(ff != null && FIREFOX_OUT.equals(ff.out) && ff.drv.isEmpty() && !ff.unfree
            && "146.0".equals(ff.version) && ff.tags.contains("browser"),
            "item keeps its store path, version, and tags");
        check("Firefox 浏览器".equals(ff.displayName(true)) && "Firefox".equals(ff.displayName(false))
            && "网页浏览器".equals(ff.displayDescription(true)),
            "item text resolves by language");
        StoreCatalogLogic.Item niri = cat.item("wm-niri");
        check("Niri".equals(niri.displayName(true)) && "Scrollable tiling for Oronix".equals(niri.displayDescription(true)),
            "Chinese falls back to English text");
        StoreCatalogLogic.Item obsidian = cat.item("obsidian");
        check(obsidian.unfree && OBSIDIAN_DRV.equals(obsidian.drv), "unfree item carries its derivation");
        check(cat.item("missing") == null, "unknown attr has no item");

        List<StoreCatalogLogic.Category> visible = StoreCatalogLogic.visibleCategories(cat);
        check(visible.size() == 2 && "internet".equals(visible.get(0).id) && "desktop".equals(visible.get(1).id)
            && "网络".equals(visible.get(0).displayName(true)),
            "visibleCategories keeps catalog order and drops empty categories");

        check(attrs(StoreCatalogLogic.filter(cat, StoreCatalogLogic.CATEGORY_ALL, ""))
                .equals(Arrays.asList("firefox", "wm-niri", "obsidian")),
            "empty query lists every item in catalog order");
        check(attrs(StoreCatalogLogic.filter(cat, "desktop", "")).equals(Arrays.asList("wm-niri", "obsidian")),
            "category filter");
        check(attrs(StoreCatalogLogic.filter(cat, StoreCatalogLogic.CATEGORY_ALL, "browser"))
                .equals(Arrays.asList("firefox", "obsidian")),
            "exact tag ranks above a description match");
        check(attrs(StoreCatalogLogic.filter(cat, StoreCatalogLogic.CATEGORY_ALL, "wm-niri")).equals(Arrays.asList("wm-niri")),
            "exact attribute match");
        check(attrs(StoreCatalogLogic.filter(cat, StoreCatalogLogic.CATEGORY_ALL, "浏览器")).equals(Arrays.asList("firefox")),
            "Chinese name match");
        check(StoreCatalogLogic.filter(cat, "internet", "niri").isEmpty(), "query stays inside the category");

        check(parse("{}").isEmpty() && StoreCatalogLogic.Catalog.EMPTY.isEmpty(), "empty catalog");
        expectParseFail("{\"items\": {\"x\": {\"out\": \"/tmp/x\"}}}", "rejects an out outside the store");
        expectParseFail("{\"items\": {\"x\": {\"out\": \"" + FIREFOX_OUT + "\", \"drv\": \"x.drv\"}}}",
            "rejects a drv outside the store");
        expectParseFail("{\"items\": {\"x\": {\"version\": \"1\"}}}", "rejects an item without a store path");

        Map<String, String> outputs = new HashMap<>();
        outputs.put("packages.preset-kde", "/nix/store/4p8ie3asbh9l8q2dl13s1c9yymaj9c3d-oronix-preset-kde");
        outputs.put("packages.wm-niri", NIRI_OUT);
        ChannelLogic.Package kde = ChannelLogic.resolvePackage(outputs, cat, "preset-kde");
        check(kde != null && "preset-kde".equals(kde.attr) && outputs.get("packages.preset-kde").equals(kde.out)
            && kde.drv.isEmpty() && kde.version.isEmpty(),
            "resolvePackage falls back to the root's packages outputs");
        ChannelLogic.Package obs = ChannelLogic.resolvePackage(outputs, cat, "obsidian");
        check(obs != null && OBSIDIAN_OUT.equals(obs.out) && OBSIDIAN_DRV.equals(obs.drv) && "1.9.14".equals(obs.version),
            "resolvePackage prefers the store item, with its derivation and version");
        check(ChannelLogic.resolvePackage(outputs, cat, "nope") == null, "resolvePackage: unknown attr");
        ChannelLogic.Package fromItem = ChannelLogic.packageOf(ff);
        check("firefox".equals(fromItem.attr) && FIREFOX_OUT.equals(fromItem.out) && "146.0".equals(fromItem.version),
            "packageOf installs what the item lists");

        System.out.println("StoreCatalogLogicTest: " + passed + " checks passed");
    }
}
