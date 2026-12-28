package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.core.NixStoreLogic;

/** Host unit test for template parsing (channel and third-party catalogs) and template apply decisions. */
public final class TemplateLogicTest {
    private static int passed = 0;

    private static final TemplateSourceLogic.TemplateSourceSpec CUSTOM_SRC = new TemplateSourceLogic.TemplateSourceSpec(
        "community", "Community Presets", "github:alice/oronix-community");
    /** Flake sources the user has added, which third-party catalogs may reference. */
    private static final Set<String> USER_SOURCES = Set.of("qrzbing-nur-packages", "community-flake");

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            TemplateLogic.parseCustomCatalogJson(json, false, CUSTOM_SRC, Collections.emptySet());
            throw new AssertionError("FAIL (expected IOException): " + msg);
        } catch (IOException expected) {
            passed++;
        }
    }

    private static List<TemplateLogic.TemplateSpec> parseChannel(String json, boolean preferChinese) throws IOException {
        return TemplateLogic.parseChannelTemplates(
            new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), preferChinese);
    }

    private static final String CHANNEL_TEMPLATES = "{\n"
        + "  \"box64-wine\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Box64 + Wine\", \"zh-CN\": \"Box64 + Wine 预设\"},\n"
        + "    \"description\": {\"en\": \"Windows apps\", \"zh-CN\": \"Windows 应用\"},\n"
        + "    \"instanceName\": \"Windows (Box64)\",\n"
        + "    \"packages\": [\"box64-wine\", \"dejavu-fonts\"],\n"
        + "    \"instance\": {\"compatSandbox\": true, \"fakeRoot\": false, \"username\": \"wine\", \"zink\": true},\n"
        + "    \"launchers\": {\n"
        + "      \"wine-cfg\": {\"exec\": \"oronix-wine winecfg\", \"name\": \"Wine Configuration\", \"terminal\": false},\n"
        + "      \"wine-dxvk\": {\"exec\": \"oronix-wine-dxvk\", \"name\": \"DXVK\", \"terminal\": true},\n"
        + "      \"wine-explorer\": {\"disableAutoIme\": true, \"exec\": \"oronix-wine winefile\", \"name\": \"Explorer\",\n"
        + "                        \"orientation\": \"landscape\", \"terminal\": false}\n"
        + "    }\n"
        + "  },\n"
        + "  \"creative-suite\": {\n"
        + "    \"apps\": {\n"
        + "      \"blender.desktop\": {\"disableAutoIme\": true, \"orientation\": \"landscape\"},\n"
        + "      \"org.kde.krita.desktop\": {\"disableAutoIme\": true, \"orientation\": \"landscape\"}\n"
        + "    },\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Creative Suite\", \"zh-CN\": \"创意套件\"},\n"
        + "    \"instanceName\": \"Creative\",\n"
        + "    \"packages\": [\"blender\", \"krita\", \"breeze-icons\"],\n"
        + "    \"instance\": {\"zink\": true}\n"
        + "  },\n"
        + "  \"dev-workspace\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Dev Workspace\", \"zh-CN\": \"开发工作站\"},\n"
        + "    \"instanceName\": \"Dev\",\n"
        + "    \"packages\": [\"vscodium\", \"zed-editor\", \"git\", \"ripgrep\", \"fd\", \"foot\", \"zenity\"],\n"
        + "    \"instance\": {\"compatSandbox\": true, \"fakeRoot\": false, \"username\": \"dev\", \"zink\": true}\n"
        + "  },\n"
        + "  \"gpu-benchmark\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"GPU Demo\", \"zh-CN\": \"GPU 演示\"},\n"
        + "    \"instanceName\": \"GPU Demo\",\n"
        + "    \"packages\": [\"vkmark\", \"glmark2\", \"mesa-demos\", \"vulkan-tools\", \"gpu-tools\", \"doctor\"]\n"
        + "  },\n"
        + "  \"kde-desktop\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"KDE Desktop\", \"zh-CN\": \"KDE 桌面\"},\n"
        + "    \"instanceName\": \"KDE Desktop\",\n"
        + "    \"packages\": [\"dolphin\", \"kdialog\", \"kde-cli-tools\", \"shared-mime-info\", \"kio-extras\", \"breeze-icons\"]\n"
        + "  },\n"
        + "  \"starter-desktop\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Starter Desktop\", \"zh-CN\": \"桌面入门套件\"},\n"
        + "    \"instanceName\": \"Starter\",\n"
        + "    \"packages\": [\"kitty\", \"fastfetch\", \"htop\", \"pdfarranger\", \"gnome-text-editor\", \"zenity\", \"vulkan-tools\", \"doctor\", \"wm-niri\"],\n"
        + "    \"instance\": {\"zink\": true},\n"
        + "    \"futureField\": [1, {\"nested\": true}],\n"
        + "    \"launchers\": {\n"
        + "      \"starter-htop\": {\"exec\": \"htop\", \"name\": \"System Monitor (htop)\", \"terminal\": true},\n"
        + "      \"starter-vkcube\": {\"exec\": \"vkcube --wsi wayland\", \"name\": \"3D GPU Test (vkcube)\", \"terminal\": false}\n"
        + "    }\n"
        + "  }\n"
        + "}\n";

    private static final String THIRD_PARTY_CATALOG = "{\n"
        + "  \"schemaVersion\": 1,\n"
        + "  \"presets\": [\n"
        + "    {\"id\": \"starter\", \"name\": \"Starter\", \"suggestedName\": \"Starter\",\n"
        + "     \"instance\": {\"zink\": true},\n"
        + "     \"packages\": [{\"attr\": \"kitty\"}],\n"
        + "     \"customApps\": [{\"key\": \"custom:htop\", \"name\": \"htop\", \"exec\": \"htop\", \"terminal\": true}]},\n"
        + "    {\"id\": \"kde\", \"name\": \"KDE\", \"baseProfile\": \"desktop\",\n"
        + "     \"packages\": [{\"sourceId\": \"community-flake\", \"attr\": \"preset-kde\"}]},\n"
        + "    {\"id\": \"dev\", \"name\": \"Dev\",\n"
        + "     \"instance\": {\"username\": \"dev\", \"fakeRoot\": false, \"zink\": true, \"compatSandbox\": true},\n"
        + "     \"packages\": [{\"attr\": \"git\"}]},\n"
        + "    {\"id\": \"wps\", \"name\": \"WPS\", \"systems\": [\"aarch64-linux\", \"x86_64-linux\"],\n"
        + "     \"instance\": {\"compatSandbox\": true},\n"
        + "     \"appOverrides\": {\"wps-office-diagnostictool.desktop\": {\"hidden\": true}},\n"
        + "     \"packages\": [\n"
        + "       {\"sourceId\": \"qrzbing-nur-packages\", \"attr\": \"wpsoffice-365\", \"allowUnfree\": true},\n"
        + "       {\"sourceId\": \"community-flake\", \"attr\": \"preset-office-fonts\"}\n"
        + "     ]},\n"
        + "    {\"id\": \"wine\", \"name\": \"Wine\", \"systems\": [\"aarch64-linux\"],\n"
        + "     \"instance\": {\"zink\": true},\n"
        + "     \"packages\": [{\"attr\": \"box64\"}],\n"
        + "     \"customApps\": [{\"key\": \"custom:winecfg\", \"name\": \"winecfg\", \"exec\": \"winecfg\"}]}\n"
        + "  ]\n"
        + "}\n";

    public static void main(String[] args) throws Exception {
        /* 0. Static minimal ID check BEFORE I18n init (verifies no <clinit> I18n dependency) */
        check(BuiltinTemplates.isMinimalId(BuiltinTemplates.ID_MINIMAL)
            && BuiltinTemplates.isMinimalId(TemplateLogic.BUILTIN_ID_MINIMAL)
            && !BuiltinTemplates.isMinimalId("kde-desktop")
            && !BuiltinTemplates.isMinimalId("")
            && !BuiltinTemplates.isMinimalId(null), "isMinimalId works before I18n init");

        /* 1. Initialize compiled i18n assets & test Minimal preset across en and zh-CN */
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        TemplateLogic.TemplateSpec minEn = BuiltinTemplates.buildMinimal();
        check(BuiltinTemplates.ID_MINIMAL.equals(minEn.id)
            && "Oronix".equals(minEn.author)
            && minEn.packages.isEmpty()
            && minEn.customApps.isEmpty() && minEn.appOverrides.isEmpty()
            && !minEn.hasAnythingToApply() && !minEn.hasPortableSettings()
            && !minEn.hasBaseInstanceSettings() && !minEn.hasAppCustomizations()
            && minEn.suggestedName.isEmpty(), "minimal preset en contract");
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        TemplateLogic.TemplateSpec minZh = BuiltinTemplates.buildMinimal();
        check(!minZh.name.isEmpty() && !minZh.name.equals(minEn.name)
            && !minZh.description.isEmpty() && !minZh.description.equals(minEn.description),
            "minimal preset localizes dynamically in zh-CN");
        I18n.setLanguage(I18n.TAG_EN, Locale.US);

        /* 2. Channel templates.json: official templates in en and zh-CN */
        List<TemplateLogic.TemplateSpec> presetsEn = parseChannel(CHANNEL_TEMPLATES, false);
        List<TemplateLogic.TemplateSpec> presetsZh = parseChannel(CHANNEL_TEMPLATES, true);
        List<String> expectedIds = Arrays.asList(
            "box64-wine", "creative-suite", "dev-workspace", "gpu-benchmark", "kde-desktop", "starter-desktop");
        check(presetsEn.size() == expectedIds.size() && presetsZh.size() == expectedIds.size(),
            "channel templates parse in both languages");
        Map<String, TemplateLogic.TemplateSpec> byIdEn = new HashMap<>();
        for (int i = 0; i < expectedIds.size(); i++) {
            TemplateLogic.TemplateSpec en = presetsEn.get(i);
            TemplateLogic.TemplateSpec zh = presetsZh.get(i);
            check(expectedIds.get(i).equals(en.id) && en.id.equals(zh.id), "template order & id: " + expectedIds.get(i));
            check(en.official && "Oronix".equals(en.author)
                && TemplateSourceLogic.OFFICIAL_SOURCE_ID.equals(en.sourceId)
                && en.packages.size() >= 2 && en.packages.stream().allMatch(TemplateLogic.TemplatePkg::isChannel)
                && en.packages.size() == zh.packages.size() && en.hasAnythingToApply(),
                "official template installs packages-channel attributes: " + en.id);
            check(!en.name.isEmpty() && !zh.name.isEmpty() && !en.name.equals(zh.name),
                "bilingual name resolved: " + en.id);
            check(GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(en.baseProfile), "base parsed: " + en.id);
            check(!en.suggestedName.isEmpty() && en.suggestedName.equals(zh.suggestedName),
                "instanceName parsed: " + en.id);
            byIdEn.put(en.id, en);
        }
        check("Windows apps".equals(byIdEn.get("box64-wine").description)
            && "Windows 应用".equals(presetsZh.get(0).description)
            && byIdEn.get("gpu-benchmark").description.isEmpty(),
            "description is localized and optional");

        TemplateLogic.TemplateSpec chStarter = byIdEn.get("starter-desktop");
        check("Starter".equals(chStarter.suggestedName) && Boolean.TRUE.equals(chStarter.zink)
            && chStarter.customApps.size() == 2
            && "builtin:starter-htop".equals(chStarter.customApps.get(0).key)
            && "htop".equals(chStarter.customApps.get(0).exec) && chStarter.customApps.get(0).terminal
            && "builtin:starter-vkcube".equals(chStarter.customApps.get(1).key)
            && "vkcube --wsi wayland".equals(chStarter.customApps.get(1).exec) && !chStarter.customApps.get(1).terminal
            && chStarter.appOverrides.isEmpty(),
            "starter-desktop: launchers become builtin: custom apps; unknown fields skipped");

        TemplateLogic.TemplateSpec chWine = byIdEn.get("box64-wine");
        check(Boolean.FALSE.equals(chWine.fakeRoot) && "wine".equals(chWine.username)
            && Boolean.TRUE.equals(chWine.zink) && Boolean.TRUE.equals(chWine.compatSandbox)
            && chWine.customApps.size() == 3
            && "oronix-wine winecfg".equals(chWine.customApps.get(0).exec)
            && chWine.customApps.get(1).terminal
            && chWine.appOverrides.size() == 1
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(chWine.appOverrides.get("builtin:wine-explorer").orientation)
            && chWine.appOverrides.get("builtin:wine-explorer").disableAutoIme,
            "box64-wine: instance settings and launcher display settings");

        TemplateLogic.TemplateSpec chCreative = byIdEn.get("creative-suite");
        check(chCreative.customApps.isEmpty() && chCreative.appOverrides.size() == 2
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(chCreative.appOverrides.get("blender.desktop").orientation)
            && chCreative.appOverrides.get("blender.desktop").disableAutoIme
            && chCreative.appOverrides.get("org.kde.krita.desktop").disableAutoIme,
            "creative-suite: apps become app overrides");

        TemplateLogic.TemplateSpec chKde = byIdEn.get("kde-desktop");
        check(chKde.zink == null && chKde.customApps.isEmpty() && chKde.appOverrides.isEmpty()
            && chKde.hasBaseInstanceSettings() && !chKde.hasAppCustomizations(),
            "kde-desktop: base only");

        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        String kdeSum = TemplateLogic.formatPackageSummary(chKde);
        check(kdeSum.contains("6") && kdeSum.contains("dolphin") && !kdeSum.contains("breeze-icons"),
            "formatPackageSummary counts the channel packages and names the first few");

        /* 3. Hostile / invalid third-party catalog JSON */
        expectParseFail(null, "null json");
        expectParseFail("", "empty json");
        expectParseFail("   ", "whitespace json");
        expectParseFail("not-json", "malformed json");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[]}", "empty presets list");
        expectParseFail("{\"presets\":[{\"id\":\"a\",\"packages\":[{\"attr\":\"git\"}]}]}",
            "missing schemaVersion");
        expectParseFail("{\"schemaVersion\":2,\"presets\":[{\"id\":\"a\",\"packages\":[{\"attr\":\"git\"}]}]}",
            "unsupported schemaVersion=2");
        expectParseFail("{\"schemaVersion\":\"1\",\"presets\":[{\"id\":\"a\",\"packages\":[{\"attr\":\"git\"}]}]}",
            "string schemaVersion rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"a\",\"packages\":[{\"attr\":\"git\"}]}]} trailing",
            "trailing garbage rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"evil\",\"packages\":[{\"sourceId\":\"evil-third-party\",\"attr\":\"foo\"}]}]}",
            "preset with only unknown sourceId rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"bad-attr\",\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"bad attr#x\"}]}]}",
            "preset with only invalid attr rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"../escape\",\"packages\":[{\"attr\":\"git\"}]}]}",
            "path-traversal preset id rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"builtin_minimal\",\"packages\":[{\"attr\":\"git\"}]}]}",
            "builtin_minimal id override rejected");

        StringBuilder huge = new StringBuilder(TemplateLogic.MAX_CATALOG_JSON_BYTES + 64);
        huge.append("{\"schemaVersion\":1,\"presets\":[],\"pad\":\"");
        for (int i = 0; i < TemplateLogic.MAX_CATALOG_JSON_BYTES + 16; i++) huge.append('a');
        huge.append("\"}");
        expectParseFail(huge.toString(), "oversized catalog JSON rejected");

        String hardeningJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"unknownRoot\": [1, 2, 3],\n"
            + "  \"presets\": [\n"
            + "    {\"id\": \"dup\", \"name\": {\"en\": \"Only English\"}, \"unknownField\": {\"nested\": true},\n"
            + "     \"packages\": [\n"
            + "       {\"sourceId\": \"evil-repo\", \"attr\": \"malware\"},\n"
            + "       {\"sourceId\": \"nixos-unstable\", \"attr\": \"bad attr\"},\n"
            + "       {\"sourceId\": \"nixos-unstable\", \"attr\": \"hello\"},\n"
            + "       {\"sourceId\": \"community-flake\", \"attr\": \"preset-kde\"}\n"
            + "     ]},\n"
            + "    {\"id\": \"dup\", \"name\": \"Duplicate Ignored\",\n"
            + "     \"packages\": [{\"sourceId\": \"nixos-unstable\", \"attr\": \"git\"}]},\n"
            + "    {\"id\": \"fallback-lang\", \"name\": {\"fr\": \"Bonjour\"}, \"description\": {\"de\": \"Hallo\"},\n"
            + "     \"packages\": [{\"sourceId\": \"qrzbing-nur-packages\", \"attr\": \"wpsoffice-365\"}]}\n"
            + "  ]\n"
            + "}";
        List<TemplateLogic.TemplateSpec> hardened = TemplateLogic.parseCustomCatalogJson(
            hardeningJson, true, CUSTOM_SRC, USER_SOURCES);
        check(hardened.size() == 2, "duplicate id dropped, 2 valid presets kept");
        TemplateLogic.TemplateSpec h0 = hardened.get(0);
        check("community:dup".equals(h0.id) && "Only English".equals(h0.name),
            "zh-CN falls back to en when zh-CN absent");
        check(h0.packages.size() == 2 && "hello".equals(h0.packages.get(0).attr)
            && "preset-kde".equals(h0.packages.get(1).attr),
            "unknown sourceId and invalid attr dropped; 2 valid packages kept");
        TemplateLogic.TemplateSpec h1 = hardened.get(1);
        check("Bonjour".equals(h1.name) && "Hallo".equals(h1.description),
            "localized text falls back to first non-empty language");

        TemplateLogic.TemplatePkg badSrcPkg = new TemplateLogic.TemplatePkg("third-party", "foo", false, null, false);
        check(!badSrcPkg.isValid(), "TemplatePkg rejects unknown sourceId unless custom sources are allowed");

        /* 4. System filtering */
        Map<String, TemplateLogic.TemplateSpec> tpById = new HashMap<>();
        for (TemplateLogic.TemplateSpec s : TemplateLogic.parseCustomCatalogJson(
                THIRD_PARTY_CATALOG, false, CUSTOM_SRC, USER_SOURCES)) {
            tpById.put(s.id, s);
        }
        TemplateLogic.TemplateSpec starter = tpById.get("community:starter");
        TemplateLogic.TemplateSpec kde = tpById.get("community:kde");
        TemplateLogic.TemplateSpec dev = tpById.get("community:dev");
        TemplateLogic.TemplateSpec wps = tpById.get("community:wps");
        TemplateLogic.TemplateSpec wine = tpById.get("community:wine");
        check(tpById.size() == 5 && starter != null && kde != null && dev != null && wps != null && wine != null,
            "third-party fixture catalog parses");
        check("qrzbing-nur-packages".equals(wps.packages.get(0).sourceId)
            && wps.packages.get(0).allowUnfree && !wps.packages.get(1).allowUnfree
            && Arrays.asList("aarch64-linux", "x86_64-linux").equals(wps.packages.get(1).systems),
            "packages inherit the preset's systems and keep allowUnfree");

        check(wine.supportsSystem("aarch64-linux") && !wine.supportsSystem("x86_64-linux"),
            "wine preset supports aarch64-linux only");
        TemplateLogic.SystemFilterResult wineArm = TemplateLogic.filterPackagesForSystem(wine.packages, "aarch64-linux");
        TemplateLogic.SystemFilterResult wineX64 = TemplateLogic.filterPackagesForSystem(wine.packages, "x86_64-linux");
        check(wineArm.supported.size() == 1 && wineArm.skippedUnsupported.isEmpty(),
            "wine pkg supported on aarch64-linux");
        check(wineX64.supported.isEmpty() && wineX64.skippedUnsupported.size() == 1,
            "wine pkg skipped on x86_64-linux");
        TemplateLogic.SystemFilterResult wpsX64 = TemplateLogic.filterPackagesForSystem(wps.packages, "x86_64-linux");
        TemplateLogic.SystemFilterResult wpsRiscv = TemplateLogic.filterPackagesForSystem(wps.packages, "riscv64-linux");
        check(wpsX64.supported.size() == 2 && wpsX64.skippedUnsupported.isEmpty(),
            "wps supported on x86_64-linux");
        check(wpsRiscv.supported.isEmpty() && wpsRiscv.skippedUnsupported.size() == 2,
            "wps skipped on riscv64-linux");

        /* 5. Installed & missing package filtering */
        List<NixStoreLogic.InstalledPkg> installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg("qrzbing-nur-packages", "wpsoffice-365", "rev1",
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-wpsoffice-365",
                Collections.emptyList(), "wpsoffice-365", "", "", "", false,
                Collections.emptyList(), "", "", NixStoreLogic.DEFAULT_PROFILE_PRIORITY),
            new NixStoreLogic.InstalledPkg("community-flake",
                "packages.aarch64-linux.preset-kde", "rev2",
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-preset-kde",
                Collections.emptyList(), "preset-kde", "", "", "", false,
                Collections.emptyList(), "", "", NixStoreLogic.DEFAULT_PROFILE_PRIORITY));
        Set<String> installedAttrs = TemplateLogic.collectInstalledAttrs(installed);
        check(installedAttrs.contains("wpsoffice-365") && installedAttrs.contains("preset-kde"),
            "collectInstalledAttrs strips system prefix");
        TemplateLogic.MissingFilterResult wpsMiss = TemplateLogic.selectMissingPackages(wps.packages, installedAttrs);
        check(wpsMiss.alreadyInstalled.size() == 1 && "wpsoffice-365".equals(wpsMiss.alreadyInstalled.get(0).attr)
            && wpsMiss.missing.size() == 1 && "preset-office-fonts".equals(wpsMiss.missing.get(0).attr),
            "selectMissingPackages detects installed wpsoffice-365 and missing preset-office-fonts");
        TemplateLogic.MissingFilterResult kdeMiss = TemplateLogic.selectMissingPackages(kde.packages, installedAttrs);
        check(kdeMiss.missing.isEmpty() && kdeMiss.alreadyInstalled.size() == 1,
            "selectMissingPackages detects installed preset-kde");

        /* 6. Disabled linked honkai cache detection */
        List<NixStoreLogic.SourceSpec> linkedSources = Arrays.asList(
            new NixStoreLogic.SourceSpec("qrzbing-nur-packages", "qrzbing/nur-packages", NixStoreLogic.SOURCE_TYPE_FLAKE,
                "github:qrzbing/nur-packages", "", "", MirrorLogic.EXTRA_CACHE_ID_HONKAI, false),
            new NixStoreLogic.SourceSpec("community-flake", "Community", NixStoreLogic.SOURCE_TYPE_FLAKE,
                "github:community/flake", "", "", MirrorLogic.EXTRA_CACHE_ID_HONKAI, false));
        MirrorLogic.ExtraCacheSpec honkaiEnabled = MirrorLogic.BUILTIN_HONKAI_CACHE;
        MirrorLogic.ExtraCacheSpec honkaiDisabled = new MirrorLogic.ExtraCacheSpec(
            honkaiEnabled.id, honkaiEnabled.name, honkaiEnabled.url,
            honkaiEnabled.publicKey, honkaiEnabled.priority, false, true);

        check(TemplateLogic.collectDisabledLinkedCaches(
                kde, "aarch64-linux", linkedSources, Collections.singletonList(honkaiEnabled)).isEmpty(),
            "enabled honkai cache needs no prompt");
        List<MirrorLogic.ExtraCacheSpec> kdeDisabled = TemplateLogic.collectDisabledLinkedCaches(
            kde, "aarch64-linux", linkedSources, Collections.singletonList(honkaiDisabled));
        check(kdeDisabled.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(kdeDisabled.get(0).id),
            "disabled honkai cache detected for a package from a linked source");
        List<MirrorLogic.ExtraCacheSpec> wpsDisabled = TemplateLogic.collectDisabledLinkedCaches(
            wps, "aarch64-linux", linkedSources, Collections.singletonList(honkaiDisabled));
        check(wpsDisabled.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(wpsDisabled.get(0).id),
            "disabled honkai cache deduplicated across two linked sources");
        check(TemplateLogic.collectDisabledLinkedCaches(
                wine, "x86_64-linux", linkedSources, Collections.singletonList(honkaiDisabled)).isEmpty(),
            "preset skipped on x86_64 does not prompt to re-enable honkai cache");

        /* 7. deduplicateInstanceName & formatPackageSummary */
        check("Dev".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Collections.singletonList("Other"))),
            "deduplicateInstanceName keeps unused base");
        check("Dev 2".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("dev", "Other"))),
            "deduplicateInstanceName case-insensitive collision -> Dev 2");
        check("Dev 3".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("Dev", "dev 2"))),
            "deduplicateInstanceName increments to Dev 3");
        check("".equals(BuiltinTemplates.deduplicateInstanceName("  ", Collections.emptyList())),
            "deduplicateInstanceName handles blank");

        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        check(TemplateLogic.formatPackageSummary(minEn).contains("0"), "formatPackageSummary minimal en");
        check(TemplateLogic.formatPackageSummary(kde).contains("preset-kde"), "formatPackageSummary 1 pkg en");
        String wpsSum = TemplateLogic.formatPackageSummary(wps);
        check(wpsSum.contains("2") && wpsSum.contains("wpsoffice-365") && wpsSum.contains("preset-office-fonts"),
            "formatPackageSummary 2 pkgs en");
        TemplateLogic.TemplateSpec many = new TemplateLogic.TemplateSpec();
        for (int i = 1; i <= 5; i++) {
            many.packages.add(new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, "pkg" + i, false));
        }
        String manySum = TemplateLogic.formatPackageSummary(many);
        check(manySum.contains("5") && manySum.contains("pkg1") && manySum.contains("pkg3") && !manySum.contains("pkg4"),
            "formatPackageSummary truncates after 3 pkgs");

        /* 8. Default preset & curated quick-start selection over official templates */
        check(TemplateLogic.PRESET_ID_STARTER.equals(TemplateLogic.selectDefaultPresetId(presetsEn, "aarch64-linux"))
            && TemplateLogic.PRESET_ID_STARTER.equals(TemplateLogic.selectDefaultPresetId(presetsEn, "x86_64-linux")),
            "selectDefaultPresetId prefers starter-desktop when supported");
        check("kde-desktop".equals(TemplateLogic.selectDefaultPresetId(
                Arrays.asList(minEn, chKde, byIdEn.get("dev-workspace")), "aarch64-linux")),
            "selectDefaultPresetId falls back to first supported official preset when starter absent");
        TemplateLogic.TemplateSpec armOnly = new TemplateLogic.TemplateSpec();
        armOnly.id = "arm-only";
        armOnly.systems.add("aarch64-linux");
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Collections.singletonList(armOnly), "x86_64-linux"))
            && BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Collections.emptyList(), "aarch64-linux")),
            "selectDefaultPresetId falls back to minimal when no official preset supports system");

        List<TemplateLogic.TemplateSpec> qsArm = TemplateLogic.selectQuickStartPresets(presetsEn, "aarch64-linux", 4);
        check(qsArm.size() == 4
            && "starter-desktop".equals(qsArm.get(0).id)
            && "dev-workspace".equals(qsArm.get(1).id)
            && "creative-suite".equals(qsArm.get(2).id)
            && "gpu-benchmark".equals(qsArm.get(3).id),
            "selectQuickStartPresets picks curated 4 scenarios in exact order");
        List<TemplateLogic.TemplateSpec> qsFallback = TemplateLogic.selectQuickStartPresets(
            Arrays.asList(minEn, armOnly, chKde, chWine), "x86_64-linux", 4);
        check(qsFallback.size() == 2
            && "kde-desktop".equals(qsFallback.get(0).id)
            && "box64-wine".equals(qsFallback.get(1).id),
            "selectQuickStartPresets falls back and skips minimal & unsupported arch");
        check(TemplateLogic.selectQuickStartPresets(Collections.singletonList(armOnly), "riscv64-linux", 4).isEmpty()
            && TemplateLogic.selectQuickStartPresets(presetsEn, "aarch64-linux", 0).isEmpty(),
            "selectQuickStartPresets handles empty match / zero limit");
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(
                Arrays.asList(starter, kde), "aarch64-linux"))
            && TemplateLogic.selectQuickStartPresets(Arrays.asList(starter, kde), "aarch64-linux", 4).isEmpty(),
            "default and quick-start selection never pick third-party presets");

        /* 9. Split portable base settings vs package-dependent app customizations */
        TemplateLogic.TemplatePkg freeNixPkg = new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, "hello", false);
        check(starter.hasBaseInstanceSettings() && starter.hasAppCustomizations() && starter.hasPortableSettings(),
            "starter has both base instance settings and app customizations");
        check(kde.hasBaseInstanceSettings() && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(kde.baseProfile)
            && !kde.hasAppCustomizations() && kde.hasPortableSettings(),
            "kde declares baseProfile=desktop and no app customizations");
        TemplateLogic.TemplateSpec pkgOnlyNoSettings = new TemplateLogic.TemplateSpec();
        pkgOnlyNoSettings.packages.add(freeNixPkg);
        check(!pkgOnlyNoSettings.hasBaseInstanceSettings() && !pkgOnlyNoSettings.hasAppCustomizations()
            && !pkgOnlyNoSettings.hasPortableSettings(),
            "package-only preset without baseProfile has neither base settings nor app customizations");
        check(dev.hasBaseInstanceSettings() && !dev.hasAppCustomizations() && dev.hasPortableSettings()
            && "dev".equals(dev.username) && Boolean.FALSE.equals(dev.fakeRoot),
            "dev has base settings only");
        check(wps.hasBaseInstanceSettings() && wps.hasAppCustomizations() && wps.hasPortableSettings()
            && wps.appOverrides.get("wps-office-diagnostictool.desktop").hidden,
            "wps has base settings and appOverrides");
        check(wine.hasBaseInstanceSettings() && wine.hasAppCustomizations() && wine.hasPortableSettings(),
            "wine has base settings and app customizations");

        TemplateLogic.TemplateSpec langOnly = new TemplateLogic.TemplateSpec();
        langOnly.lang = "en_US.UTF-8";
        check(langOnly.hasBaseInstanceSettings() && !langOnly.hasAppCustomizations() && langOnly.hasPortableSettings(),
            "lang counts as base instance setting");
        TemplateLogic.TemplateSpec glycinOnly = new TemplateLogic.TemplateSpec();
        glycinOnly.compatGlycin = Boolean.TRUE;
        check(glycinOnly.hasBaseInstanceSettings() && !glycinOnly.hasAppCustomizations(),
            "compatGlycin counts as base instance setting");
        TemplateLogic.TemplateSpec shellOnly = new TemplateLogic.TemplateSpec();
        shellOnly.shell = "/bin/bash";
        check(shellOnly.hasBaseInstanceSettings() && !shellOnly.hasAppCustomizations(),
            "shell counts as base instance setting");
        TemplateLogic.TemplateSpec scaleOnly = new TemplateLogic.TemplateSpec();
        scaleOnly.scale120 = 180;
        check(scaleOnly.hasBaseInstanceSettings() && !scaleOnly.hasAppCustomizations(),
            "scale120 counts as base instance setting");

        TemplateLogic.TemplateSpec settingsOnlyApps = new TemplateLogic.TemplateSpec();
        settingsOnlyApps.customApps.add(new TemplateLogic.TemplateCustomApp("custom:sh", "Shell", "sh", true, ""));
        check(!settingsOnlyApps.hasBaseInstanceSettings() && settingsOnlyApps.hasAppCustomizations()
            && settingsOnlyApps.hasPortableSettings() && settingsOnlyApps.packages.isEmpty(),
            "settings-only preset with customApps");

        TemplateLogic.TemplateSpec pkgAppsOnly = new TemplateLogic.TemplateSpec();
        pkgAppsOnly.packages.add(freeNixPkg);
        TemplateLogic.TemplateAppOverride hiddenOv = new TemplateLogic.TemplateAppOverride();
        hiddenOv.hidden = true;
        pkgAppsOnly.appOverrides.put("demo.desktop", hiddenOv);
        check(!pkgAppsOnly.hasBaseInstanceSettings() && pkgAppsOnly.hasAppCustomizations()
            && pkgAppsOnly.hasPortableSettings() && !pkgAppsOnly.packages.isEmpty(),
            "package preset with appOverrides only");

        /* 9a. Immediate app customization gating before preflight */
        check(TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, true),
            "settings-only preset on new instance applies app customizations immediately");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, false),
            "settings-only preset on existing instance waits for confirmation");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(langOnly, true),
            "settings-only preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, true),
            "package preset on new instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, false),
            "package preset on existing instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(null, true),
            "null preset rejected");

        /* 9b. No-missing-packages path (all already installed vs all unsupported arch) */
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(settingsOnlyApps, 0),
            "no-missing: settings-only preset allows app customizations with 0 installed packages");
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(starter, 1),
            "no-missing: package preset allows app customizations when >=1 package already installed");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(wine, 0),
            "no-missing: all-unsupported-arch preset with 0 installed packages blocks customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(dev, 1),
            "no-missing: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(null, 1),
            "no-missing: null preset returns false");

        /* 9c. Deferred post-batch & retry gating */
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 0),
            "after-batch: 0 succeeded & 0 already installed blocks customApps");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 0),
            "after-batch: >=1 succeeded applies customApps (initial or retry)");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 1),
            "after-batch: >=1 already installed applies customApps even if remaining pkg failed");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 1),
            "after-batch: both succeeded and already installed applies customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, true, 1, 0),
            "after-batch: alreadyApplied=true prevents redundant re-application on retry");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, false, false, 1, 1),
            "after-batch: wantAppCustomizations=false respects existing-instance opt-out");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(dev, true, false, 1, 0),
            "after-batch: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(null, true, false, 1, 0),
            "after-batch: null preset returns false");

        /* 9d. Existing-instance preflight merge checkbox & merge-only eligibility */
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(starter, true, 1, 0, 0),
            "merge-cb: never shown on new instance");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgOnlyNoSettings, false, 1, 0, 0),
            "merge-cb: hidden when preset has no portable settings");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(dev, false, 0, 0, 0),
            "merge-cb: shown for base-settings preset even when 0 packages installable");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(starter, false, 0, 0, 0),
            "merge-cb: shown for base+apps preset when 0 packages installable (for base settings)");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 0),
            "merge-cb: hidden for apps-only package preset when nothing installable or installed");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 1, 0, 0),
            "merge-cb: shown for apps-only package preset when ready pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 1, 0),
            "merge-cb: shown for apps-only package preset when unfree pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 1),
            "merge-cb: shown for apps-only package preset when pkg already installed");

        check(TemplateLogic.canMergeSettingsWithoutInstall(dev, 0),
            "merge-only: base-settings preset allowed with 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(starter, 0),
            "merge-only: base+apps preset allowed with 0 installed (base only)");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 0),
            "merge-only: apps-only package preset blocked when 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 1),
            "merge-only: apps-only package preset allowed when >=1 already installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(settingsOnlyApps, 0),
            "merge-only: settings-only apps preset allowed");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgOnlyNoSettings, 1),
            "merge-only: preset with no portable settings returns false");

        check(!TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 0),
            "merge-desc: 0 selected & 0 installed omits app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 1, 0),
            "merge-desc: >=1 selected includes deferred app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 1),
            "merge-desc: >=1 already installed includes app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(settingsOnlyApps, 0, 0),
            "merge-desc: settings-only preset includes app customizations");
        check(!TemplateLogic.willMergeIncludeAppCustomizations(dev, 1, 1),
            "merge-desc: preset without app customizations returns false");

        /* 10. Preset baseProfile & instance.extraEnv parsing, sanitization, and merging */
        String baseAndEnvCatalog = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"cli-tools\",\n"
            + "      \"name\": \"CLI Tools\",\n"
            + "      \"baseProfile\": \"cli\",\n"
            + "      \"instance\": {\n"
            + "        \"extraEnv\": \"EDITOR=nvim\\nLD_PRELOAD=/evil.so\\nORONIX_X=1\\n!GTK_A11Y\\n\"\n"
            + "      },\n"
            + "      \"packages\": [{\"attr\": \"git\"}]\n"
            + "    },\n"
            + "    {\n"
            + "      \"id\": \"nested-base\",\n"
            + "      \"name\": \"Nested Desktop\",\n"
            + "      \"instance\": { \"baseProfile\": \"DESKTOP\" },\n"
            + "      \"packages\": [{\"attr\": \"git\"}]\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
        List<TemplateLogic.TemplateSpec> parsedExtra = TemplateLogic.parseCustomCatalogJson(
            baseAndEnvCatalog, false, CUSTOM_SRC, Collections.emptySet());
        check(parsedExtra.size() == 2, "parsed baseProfile/extraEnv presets");
        TemplateLogic.TemplateSpec cliTpl = parsedExtra.get(0);
        check("cli".equals(cliTpl.baseProfile)
            && "EDITOR=nvim\n!GTK_A11Y".equals(cliTpl.extraEnv)
            && cliTpl.hasBaseInstanceSettings()
            && cliTpl.hasAnythingToApply(),
            "parses top-level baseProfile and filters dangerous keys out of instance.extraEnv");
        TemplateLogic.TemplateSpec nestedTpl = parsedExtra.get(1);
        check("desktop".equals(nestedTpl.baseProfile) && nestedTpl.hasBaseInstanceSettings(),
            "parses instance.baseProfile case-insensitively");
        check("A=1\nB=2\nC=3".equals(TemplateLogic.mergeExtraEnv("A=1\nB=2", "B=2\nC=3\n")),
            "mergeExtraEnv appends new lines and deduplicates identical lines");
        check("X=1".equals(TemplateLogic.mergeExtraEnv("", "X=1")),
            "mergeExtraEnv into empty existing");
        check("".equals(TemplateLogic.parseOptionalBaseProfile("bogus"))
            && "cli".equals(TemplateLogic.parseOptionalBaseProfile(" CLI ")),
            "parseOptionalBaseProfile rejects unknown values");

        /* 11. Third-party catalog isolation */
        Set<String> userNixSources = new HashSet<>(Arrays.asList("alice-nur"));

        String customCatalogJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"starter-desktop\",\n"
            + "      \"name\": {\"en\": \"Spoofed Starter\", \"zh-CN\": \"社区入门\"},\n"
            + "      \"description\": \"Attempts to shadow official starter-desktop\",\n"
            + "      \"baseProfile\": \"desktop\",\n"
            + "      \"packages\": [\n"
            + "        {\"sourceId\": \"nixos-unstable\", \"attr\": \"foot\"},\n"
            + "        {\"sourceId\": \"nixos-unstable\", \"attr\": \"zenity\"},\n"
            + "        {\"sourceId\": \"alice-nur\", \"attr\": \"cool-app\", \"allowUnfree\": true},\n"
            + "        {\"sourceId\": \"unknown-evil-flake\", \"attr\": \"malware\"}\n"
            + "      ],\n"
            + "      \"instance\": {\n"
            + "        \"zink\": true,\n"
            + "        \"extraEnv\": \"SAFE_VAR=1\\nLD_PRELOAD=/evil.so\\nORONIX_BYPASS=1\"\n"
            + "      },\n"
            + "      \"appOverrides\": {\n"
            + "        \"cool.desktop\": {\n"
            + "          \"orientation\": \"landscape\",\n"
            + "          \"extraArgs\": \"--flag\",\n"
            + "          \"extraEnv\": \"APP_OK=1\\nLD_LIBRARY_PATH=/bad\"\n"
            + "        },\n"
            + "        \"only-danger.desktop\": {\n"
            + "          \"extraEnv\": \"PATH=/evil\\nBASH_ENV=/evil.sh\"\n"
            + "        },\n"
            + "        \"only-args.desktop\": {\n"
            + "          \"extraArgs\": \"--only-arg\"\n"
            + "        }\n"
            + "      },\n"
            + "      \"customApps\": [\n"
            + "        {\"key\": \"comm:hello\", \"name\": \"Hello\", \"exec\": \"echo hi\", \"terminal\": true}\n"
            + "      ]\n"
            + "    }\n"
            + "  ]\n"
            + "}";

        List<TemplateLogic.TemplateSpec> customEn = TemplateLogic.parseCustomCatalogJson(
            customCatalogJson, false, CUSTOM_SRC, userNixSources);
        check(customEn.size() == 1, "custom catalog parsed");
        TemplateLogic.TemplateSpec tp = customEn.get(0);
        check("community:starter-desktop".equals(tp.id), "third-party preset ID scoped to prevent shadowing");
        check(!tp.official
            && "community".equals(tp.sourceId) && "Community Presets".equals(tp.sourceName),
            "third-party preset trust metadata set");
        check(tp.packages.size() == 3, "unknown Nix source dropped; built-in and known user Nix sources kept");
        check("alice-nur".equals(tp.packages.get(2).sourceId) && "cool-app".equals(tp.packages.get(2).attr)
            && tp.packages.get(2).allowUnfree,
            "known user custom Nix source package accepted");

        /* Dangerous env is stripped from both instance.extraEnv and appOverrides.*.extraEnv */
        check("SAFE_VAR=1".equals(tp.extraEnv), "dangerous env stripped from third-party instance.extraEnv");
        check(tp.appOverrides.containsKey("cool.desktop")
            && "APP_OK=1".equals(tp.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(tp.appOverrides.get("cool.desktop").extraArgs),
            "dangerous env stripped from third-party appOverrides.*.extraEnv");
        check(!tp.appOverrides.containsKey("only-danger.desktop"),
            "appOverride with only dangerous env becomes empty and is dropped");
        check(tp.strippedDangerousEnvKeys.contains("LD_PRELOAD")
            && tp.strippedDangerousEnvKeys.contains("ORONIX_BYPASS")
            && tp.strippedDangerousEnvKeys.contains("LD_LIBRARY_PATH")
            && tp.strippedDangerousEnvKeys.contains("PATH")
            && tp.strippedDangerousEnvKeys.contains("BASH_ENV"),
            "stripped dangerous env keys recorded on parsed third-party spec");

        /* parseCustomCatalogJson rejects an invalid source spec */
        try {
            TemplateLogic.parseCustomCatalogJson(customCatalogJson, false,
                new TemplateSourceLogic.TemplateSourceSpec("", "Nameless", "not a flake ref"), userNixSources);
            throw new AssertionError("FAIL: parseCustomCatalogJson should reject an invalid source");
        } catch (IOException expected) {
            passed++;
        }

        /* 12. copySpecWithOptions filtering for third-party review opt-ins */
        TemplateLogic.TemplateSpec optNone = TemplateLogic.copySpecWithOptions(tp, false, false);
        check(!optNone.official && "community".equals(optNone.sourceId) && optNone.packages.size() == 3
            && Boolean.TRUE.equals(optNone.zink) && "desktop".equals(optNone.baseProfile)
            && optNone.extraEnv.isEmpty()
            && optNone.customApps.isEmpty()
            && optNone.appOverrides.size() == 1
            && optNone.appOverrides.containsKey("cool.desktop")
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(optNone.appOverrides.get("cool.desktop").orientation)
            && optNone.appOverrides.get("cool.desktop").extraEnv.isEmpty()
            && optNone.appOverrides.get("cool.desktop").extraArgs.isEmpty()
            && !optNone.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, false) strips customApps & extraEnv/extraArgs while preserving safe settings");

        TemplateLogic.TemplateSpec optAppsOnly = TemplateLogic.copySpecWithOptions(tp, true, false);
        check(optAppsOnly.customApps.size() == 1 && optAppsOnly.extraEnv.isEmpty()
            && !optAppsOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(true, false) includes customApps only");

        TemplateLogic.TemplateSpec optEnvOnly = TemplateLogic.copySpecWithOptions(tp, false, true);
        check(optEnvOnly.customApps.isEmpty()
            && "SAFE_VAR=1".equals(optEnvOnly.extraEnv)
            && "APP_OK=1".equals(optEnvOnly.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(optEnvOnly.appOverrides.get("cool.desktop").extraArgs)
            && optEnvOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, true) includes safe extraEnv & extraArgs only");

        TemplateLogic.TemplateSpec optBoth = TemplateLogic.copySpecWithOptions(tp, true, true);
        check(optBoth.customApps.size() == 1 && "SAFE_VAR=1".equals(optBoth.extraEnv)
            && optBoth.appOverrides.size() == 2,
            "copySpecWithOptions(true, true) includes both customApps and safe extraEnv/extraArgs");

        System.out.println("TemplateLogicTest: " + passed + " checks passed");
    }
}
