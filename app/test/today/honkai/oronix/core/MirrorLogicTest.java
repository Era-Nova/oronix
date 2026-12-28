package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.StringReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** Standalone host unit test for Nix-only MirrorLogic (no Android/JUnit dependencies). */
public final class MirrorLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static Document parseFontsConfXml(String xml, String label) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setValidating(false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            DocumentBuilder db = dbf.newDocumentBuilder();
            db.setEntityResolver((pubId, sysId) -> new InputSource(new StringReader("")));
            Document doc = db.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            Element root = doc.getDocumentElement();
            check(root != null && "fontconfig".equals(root.getTagName()), label + ": root is <fontconfig>");
            return doc;
        } catch (Exception e) {
            throw new AssertionError("FAIL: " + label + " invalid XML: " + e.getMessage(), e);
        }
    }

    private static List<Element> childElements(Element parent, String tagName) {
        List<Element> out = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element && (tagName == null || tagName.equals(n.getNodeName()))) {
                out.add((Element) n);
            }
        }
        return out;
    }

    private static void verifyFontRejectRules(Document doc, String label) {
        Element root = doc.getDocumentElement();
        Set<String> rejectedGlobs = new LinkedHashSet<>();
        Set<String> rejectedFamilies = new LinkedHashSet<>();
        for (Element sf : childElements(root, "selectfont")) {
            for (Element rf : childElements(sf, "rejectfont")) {
                for (Element g : childElements(rf, "glob")) {
                    rejectedGlobs.add(g.getTextContent().trim());
                }
                for (Element pat : childElements(rf, "pattern")) {
                    for (Element pe : childElements(pat, "patelt")) {
                        if ("family".equals(pe.getAttribute("name"))) {
                            for (Element s : childElements(pe, "string")) {
                                rejectedFamilies.add(s.getTextContent().trim());
                            }
                        }
                    }
                }
            }
        }
        for (String glob : Arrays.asList(
                "/usr/share/fonts/android/CarroisGothicSC*",
                "/usr/share/fonts/android/AndroidClock*",
                "/usr/share/fonts/android/Clockopia*",
                "/usr/share/fonts/android/ComingSoon*",
                "/usr/share/fonts/android/DancingScript*")) {
            check(rejectedGlobs.contains(glob), label + ": rejects glob " + glob);
        }
        check(rejectedFamilies.contains("Carrois Gothic SC"), label + ": rejects family Carrois Gothic SC");
        for (String g : rejectedGlobs) {
            String base = MirrorLogic.baseName(g).toLowerCase(Locale.US);
            check(!base.contains("roboto") && !base.contains("noto")
                && !base.startsWith("droid") && !base.contains("emoji"),
                label + ": does not reject normal Android font " + g);
        }
    }

    private static void verifyGenericFontMatches(Document doc, String label) {
        Element root = doc.getDocumentElement();
        Set<String> matchedGenerics = new LinkedHashSet<>();
        for (Element m : childElements(root, "match")) {
            if (!"pattern".equals(m.getAttribute("target"))) continue;
            for (Element t : childElements(m, "test")) {
                if ("family".equals(t.getAttribute("name"))) {
                    for (Element s : childElements(t, "string")) {
                        matchedGenerics.add(s.getTextContent().trim());
                    }
                }
            }
        }
        check(matchedGenerics.contains("sans-serif") && matchedGenerics.contains("serif")
            && matchedGenerics.contains("monospace"), label + ": preserves generic family match rules");
    }

    public static void main(String[] args) {
        /* 1. URL normalization & injection safety */
        check(MirrorLogic.normalizeUrl("https://mirrors.nju.edu.cn///").equals("https://mirrors.nju.edu.cn"),
            "strips trailing slashes");
        check(MirrorLogic.normalizeUrl("  http://10.0.0.2:8080/mirror/ ").equals("http://10.0.0.2:8080/mirror"),
            "trims and keeps path/port");
        check(MirrorLogic.normalizeUrl("https://cache.example.com/store?priority=5")
            .equals("https://cache.example.com/store?priority=5"), "keeps query params");
        check(MirrorLogic.normalizeUrl("ftp://example.com").isEmpty(), "rejects ftp");
        check(MirrorLogic.normalizeUrl("file:///etc/passwd").isEmpty(), "rejects file");
        check(MirrorLogic.normalizeUrl("https://").isEmpty(), "rejects bare scheme");
        check(MirrorLogic.normalizeUrl("https://a.com/x\nServer = evil").isEmpty(), "rejects newline");
        check(MirrorLogic.normalizeUrl("https://a.com/x #comment").isEmpty(), "rejects space/hash");
        check(MirrorLogic.normalizeUrl("https://a.com/'quote'").isEmpty(), "rejects quotes");

        /* 2. Built-in presets & priority-tagged substituters */
        MirrorLogic.MirrorSpec nju = MirrorLogic.find(null, "nju");
        check(nju.builtin && nju.baseUrl.equals("https://mirrors.nju.edu.cn"), "finds nju");
        check(MirrorLogic.nixSubstituters(nju)
            .equals("https://mirrors.nju.edu.cn/nix-channels/store?priority=10 https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40"),
            "nju nix with 3-tier domestic fallback chain");
        MirrorLogic.MirrorSpec tuna = MirrorLogic.find(null, "tuna");
        MirrorLogic.MirrorSpec bfsu = MirrorLogic.find(null, "bfsu");
        MirrorLogic.MirrorSpec ustc = MirrorLogic.find(null, "ustc");
        MirrorLogic.MirrorSpec cernet = MirrorLogic.find(null, "cernet");
        check(MirrorLogic.nixSubstituters(tuna)
            .equals("https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10 https://mirrors.nju.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40"),
            "tuna -> nju -> cache.nixos.org 3-tier chain");
        check(MirrorLogic.nixSubstituters(bfsu)
            .equals("https://mirrors.bfsu.edu.cn/nix-channels/store?priority=10 https://mirrors.nju.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40"),
            "bfsu -> nju -> cache.nixos.org 3-tier chain");
        check(MirrorLogic.nixSubstituters(ustc)
            .equals("https://mirrors.ustc.edu.cn/nix-channels/store?priority=10 https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40"),
            "ustc -> tuna -> cache.nixos.org 3-tier chain");
        check(MirrorLogic.nixSubstituters(cernet)
            .equals("https://mirrors.cernet.edu.cn/nix-channels/store?priority=10 https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40"),
            "cernet -> tuna -> cache.nixos.org 3-tier chain");
        for (MirrorLogic.MirrorSpec b : MirrorLogic.builtinMirrors()) {
            if (MirrorLogic.ID_OFFICIAL.equals(b.id)) continue;
            String[] parts = MirrorLogic.nixSubstituters(b).split(" ");
            check(parts.length == 3
                && parts[0].endsWith("?priority=10")
                && parts[1].endsWith("?priority=20")
                && parts[2].equals("https://cache.nixos.org?priority=40")
                && !parts[0].substring(0, parts[0].indexOf('?')).equals(parts[1].substring(0, parts[1].indexOf('?'))),
                "domestic mirror " + b.id + " emits 3 distinct prioritized substituters");
        }

        MirrorLogic.MirrorSpec off = MirrorLogic.find(null, "official");
        check(MirrorLogic.nixSubstituters(off).equals("https://cache.nixos.org?priority=40"), "official nix");

        check(MirrorLogic.find(null, "nonexistent").id.equals("tuna"), "unknown id falls back to tuna");
        check(MirrorLogic.find(null, "aliyun").id.equals("tuna"), "removed aliyun falls back to tuna");

        /* 3. Custom mirror & existing priority preservation */
        MirrorLogic.MirrorSpec custom = new MirrorLogic.MirrorSpec(
            "custom-lan", "LAN", "https://lan.local/m/", "", "https://nix.local/store?priority=5", false);
        List<MirrorLogic.MirrorSpec> list = Collections.singletonList(custom);
        MirrorLogic.MirrorSpec got = MirrorLogic.find(list, "custom-lan");
        check(!got.builtin && got.name.equals("LAN"), "finds custom mirror");
        check(MirrorLogic.nixSubstituters(got)
            .equals("https://nix.local/store?priority=5 https://cache.nixos.org?priority=40"),
            "preserves explicit priority");
        check(MirrorLogic.withPriority("https://x.local/s?foo=1", 10).equals("https://x.local/s?foo=1&priority=10"),
            "appends priority with &");
        MirrorLogic.MirrorSpec offDup = new MirrorLogic.MirrorSpec("custom-off", "Off", "", "", "https://cache.nixos.org", false);
        check(MirrorLogic.nixSubstituters(offDup).equals("https://cache.nixos.org?priority=40"),
            "does not duplicate official cache");

        MirrorLogic.MirrorSpec empty = new MirrorLogic.MirrorSpec("custom-empty", "Empty", "ftp://bad", false);
        check(!empty.hasAnyUrl(), "empty custom mirror invalid");

        /* 4. nix.conf generation & D-Bus self-include stripping */
        String conf = MirrorLogic.buildNixConf(nju);
        check(conf.contains("experimental-features = nix-command flakes\n"), "enables flakes");
        check(conf.contains("stalled-download-timeout = 20\n"), "sets stalled timeout");
        check(conf.contains("download-attempts = 3\n"), "sets download attempts");
        check(conf.contains("narinfo-cache-negative-ttl = 60\n"), "sets negative ttl");
        check(conf.contains("substituters = https://mirrors.nju.edu.cn/nix-channels/store?priority=10 https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40\n"),
            "sets 3-tier prioritized substituters for nju");
        check(conf.contains("trusted-public-keys = " + MirrorLogic.OFFICIAL_NIX_KEY + "\n"),
            "sets official trusted-public-keys");
        String tunaConf = MirrorLogic.buildNixConf(tuna);
        check(tunaConf.contains("substituters = https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10 https://mirrors.nju.edu.cn/nix-channels/store?priority=20 https://cache.nixos.org?priority=40\n"),
            "sets 3-tier prioritized substituters for tuna");
        String customConf = MirrorLogic.buildNixConf(custom);
        check(customConf.contains("substituters = https://nix.local/store?priority=5 https://cache.nixos.org?priority=40\n"),
            "custom mirror does not insert domestic backup");
        String offConf = MirrorLogic.buildNixConf(off);
        check(offConf.contains("substituters = https://cache.nixos.org?priority=40\n"),
            "official mirror keeps single cache.nixos.org substituter");
        check(conf.contains("!include /etc/nix/nix.local.conf\n"), "includes nix.local.conf");
        check(conf.contains("!include /etc/nix/oronix-access-tokens.conf\n"), "includes oronix-access-tokens.conf");
        check(conf.indexOf("!include /etc/nix/nix.local.conf\n") < conf.indexOf("!include /etc/nix/oronix-access-tokens.conf\n"),
            "includes nix.local.conf before oronix-access-tokens.conf so local github.com overrides win");
        String tokConf = MirrorLogic.buildNixAccessTokensConf("Bearer ghp_testToken1234567890");
        check(tokConf.contains("extra-access-tokens = github.com=ghp_testToken1234567890\n"),
            "buildNixAccessTokensConf writes extra-access-tokens for github.com");
        check(MirrorLogic.buildNixAccessTokensConf("").isEmpty(), "empty token builds empty conf");
        check(MirrorLogic.buildNixAccessTokensConf("ghp_bad\nextra=1").isEmpty(), "newline injection builds empty conf");
        check(MirrorLogic.buildNixAccessTokensConf("ghp_bad#comment").isEmpty(), "comment injection builds empty conf");

        String dbusIn = "<busconfig>\n  <type>session</type>\n  <include ignore_missing=\"yes\">/etc/dbus-1/session.conf</include>\n</busconfig>\n";
        String dbusOut = MirrorLogic.stripDbusSelfInclude(dbusIn);
        check(!dbusOut.contains("/etc/dbus-1/session.conf") && dbusOut.contains("<type>session</type>")
            && dbusOut.endsWith("</busconfig>\n"), "strips dbus self-include");
        check(MirrorLogic.stripDbusSelfInclude("a\r\n/etc/dbus-1/session.conf\r\nb").equals("a\nb"),
            "strips CRLF self-include without trailing newline");

        /* 5. Headers */
        check(MirrorLogic.buildAcceptLanguage(Locale.SIMPLIFIED_CHINESE).equals("zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7"),
            "accept-language zh-CN");
        check(MirrorLogic.buildAcceptLanguage(Locale.US).equals("en-US,en;q=0.9"), "accept-language en-US");
        check(MirrorLogic.sanitizeHeaderValue("Mozilla/5.0\r\nX-Inject: 1").equals("Mozilla/5.0X-Inject: 1"),
            "strips CRLF from header");

        /* 6. Config file presets & guest path normalization */
        check(MirrorLogic.normalizeGuestPath("etc/nix/nix.conf").equals("/etc/nix/nix.conf"), "prepends slash");
        check(MirrorLogic.normalizeGuestPath("/etc/../etc//nix/nix.conf").equals("/etc/nix/nix.conf"), "normalizes path");
        check(MirrorLogic.normalizeGuestPath("/../../etc/hosts").equals("/etc/hosts"), "clamps .. at root");
        check(MirrorLogic.normalizeGuestPath("/etc/").isEmpty(), "rejects trailing slash dir");
        check(MirrorLogic.normalizeGuestPath("/").isEmpty(), "rejects root dir");
        check(MirrorLogic.normalizeGuestPath("/etc/a\nb").isEmpty(), "rejects newline");
        check(MirrorLogic.baseName("/etc/nix/nix.conf").equals("nix.conf"), "baseName");
        check(MirrorLogic.isManagedMirrorPath("/etc/nix/nix.conf"), "nix.conf managed");
        check(!MirrorLogic.isManagedMirrorPath("/etc/nix/nix.local.conf"), "nix.local.conf not managed");
        List<MirrorLogic.ConfigFileSpec> presets = MirrorLogic.defaultConfigFiles("/home/dev");
        check(presets.size() == 3
            && presets.get(0).label.equals("nix.local.conf") && presets.get(0).path.equals("/etc/nix/nix.local.conf")
            && presets.get(1).label.equals("nix.conf") && presets.get(1).path.equals("/etc/nix/nix.conf")
            && presets.get(2).label.equals("profile.sh") && presets.get(2).path.equals("/home/dev/.config/oronix/profile.sh"),
            "nix config presets for non-root home");
        List<MirrorLogic.ConfigFileSpec> rootPresets = MirrorLogic.defaultConfigFiles(null);
        check(rootPresets.size() == 3 && rootPresets.get(2).path.equals("/root/.config/oronix/profile.sh"),
            "nix config presets fallback to /root/.config/oronix/profile.sh");

        /* 7. GZIP magic check, default UA, shared /nix mapping, and managed base install command */
        check(MirrorLogic.isGzipHeader(new byte[]{ 0x1f, (byte) 0x8b, 0x08 }, 3), "accepts gzip magic");
        check(!MirrorLogic.isGzipHeader("<!DOCTYPE html>".getBytes(), 15), "rejects html");
        check(!MirrorLogic.isGzipHeader(new byte[]{ 0x1f }, 1), "rejects short header");
        check(!MirrorLogic.isGzipHeader(null, 0), "rejects null header");
        check(!MirrorLogic.DEFAULT_USER_AGENT.contains("Chrome") && !MirrorLogic.DEFAULT_USER_AGENT.contains("Mozilla"),
            "default UA is non-browser");
        check("".equals(MirrorLogic.mapGuestNixSubpath("/nix")), "maps /nix root");
        check("store/abc".equals(MirrorLogic.mapGuestNixSubpath("/nix/store/abc")), "maps /nix subpath");
        check(MirrorLogic.mapGuestNixSubpath("/nix2/abc") == null, "does not match /nix2");
        check(MirrorLogic.mapGuestNixSubpath("/etc/nix/nix.conf") == null, "does not match /etc/nix");
        check(MirrorLogic.nixInstanceProfilePath("nix-2").equals("/nix/var/nix/profiles/oronix/nix-2/profile"),
            "instance profile path");
        check(MirrorLogic.nixInstanceGcRootPath("nix-2", "runtime").equals("/nix/var/nix/gcroots/oronix/nix-2/runtime"),
            "instance gcroot path");

        /* 8. Nix channel URL, primary substituter, and ABI->system mapping */
        check(MirrorLogic.nixChannelUrl(nju, "nixos-unstable")
            .equals("https://mirrors.nju.edu.cn/nix-channels/nixos-unstable"), "nju channel url");
        check(MirrorLogic.nixChannelUrl(off, "nixos-unstable")
            .equals("https://channels.nixos.org/nixos-unstable"), "official channel url");
        MirrorLogic.MirrorSpec storeOnly = new MirrorLogic.MirrorSpec(
            "custom-s", "S", "", "", "https://mirror.example.org/nix-channels/store?priority=7", false);
        check(MirrorLogic.nixChannelUrl(storeOnly, "nixos-unstable")
            .equals("https://mirror.example.org/nix-channels/nixos-unstable"), "derives channel from /store");
        MirrorLogic.MirrorSpec cacheOnly = new MirrorLogic.MirrorSpec(
            "custom-c", "C", "", "", "https://attic.example.org/main", false);
        check(MirrorLogic.nixChannelUrl(cacheOnly, "nixos-unstable")
            .equals("https://channels.nixos.org/nixos-unstable"), "falls back to official channel");
        check(MirrorLogic.nixPrimarySubstituter(nju)
            .equals("https://mirrors.nju.edu.cn/nix-channels/store?priority=10"), "nju primary substituter");
        check(MirrorLogic.nixPrimarySubstituter(off).isEmpty(), "official has no separate primary");
        check(MirrorLogic.nixPrimarySubstituter(offDup).isEmpty(), "official custom has no separate primary");
        check("aarch64-linux".equals(MirrorLogic.nixSystemForAbi("arm64-v8a")), "arm64 abi");
        check(MirrorLogic.nixSystemForAbi("x86_64") == null, "x86_64 abi unsupported");
        check(MirrorLogic.nixSystemForAbi("armeabi-v7a") == null, "32-bit abi rejected");

        /* 10. Extra binary caches (Attic / Cachix) */
        check(MirrorLogic.isValidPublicKey("nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs="),
            "accepts valid cachix key");
        check(!MirrorLogic.isValidPublicKey("no-colon-key") && !MirrorLogic.isValidPublicKey("a:short")
            && !MirrorLogic.isValidPublicKey(":mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=")
            && !MirrorLogic.isValidPublicKey("bad name:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs="),
            "rejects malformed public keys");
        List<MirrorLogic.ExtraCacheSpec> extras = java.util.Arrays.asList(
            new MirrorLogic.ExtraCacheSpec("c1", "NC", "https://nix-community.cachix.org/",
                "nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=", 41, true),
            new MirrorLogic.ExtraCacheSpec("c2", "Off", "https://attic.example.org/main",
                "main:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa=", 50, false)
        );
        String ncExtra = MirrorLogic.buildNixConf(nju, extras);
        check(ncExtra.contains("extra-substituters = https://nix-community.cachix.org?priority=41\n"),
            "emits enabled extra-substituters with priority");
        check(ncExtra.contains("extra-trusted-public-keys = nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=\n"),
            "emits enabled extra-trusted-public-keys");
        check(!ncExtra.contains("attic.example.org"), "omits disabled extra cache");
        check(ncExtra.indexOf("extra-substituters") < ncExtra.indexOf("!include /etc/nix/nix.local.conf"),
            "extra caches appear before nix.local.conf include");
        check(MirrorLogic.findExtraCacheById(extras, "c1") != null
            && MirrorLogic.findExtraCacheById(extras, "none") == null, "findExtraCacheById");
        check(MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org", null) != null
            && MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org///", "c2") != null
            && MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org", "c1") == null,
            "findExtraCacheByUrl normalizes trailing slash and honors excludeId");

        /* 10b. Built-in Honkai Cachix merge, toggle override & legacy URL deduplication */
        check(MirrorLogic.isValidPublicKey(MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey)
            && MirrorLogic.BUILTIN_HONKAI_CACHE.builtin
            && MirrorLogic.BUILTIN_HONKAI_CACHE.enabled
            && MirrorLogic.isBuiltinExtraCacheId(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && !MirrorLogic.isBuiltinExtraCacheId("c1"),
            "built-in honkai extra cache metadata");
        List<MirrorLogic.ExtraCacheSpec> mergedDefault = MirrorLogic.mergeExtraCaches(null);
        check(mergedDefault.size() == 1 && mergedDefault.get(0).id.equals(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && mergedDefault.get(0).enabled && mergedDefault.get(0).builtin,
            "empty stored caches yields enabled built-in honkai cache");
        String ncHonkai = MirrorLogic.buildNixConf(nju, mergedDefault);
        check(ncHonkai.contains("extra-substituters = https://honkai.cachix.org\n")
            && ncHonkai.contains("extra-trusted-public-keys = " + MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey + "\n"),
            "buildNixConf emits built-in honkai cache when enabled");
        List<MirrorLogic.ExtraCacheSpec> storedOv = java.util.Arrays.asList(
            new MirrorLogic.ExtraCacheSpec("legacy-id", "My Honkai", "https://honkai.cachix.org/",
                MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey, 45, false),
            new MirrorLogic.ExtraCacheSpec("c1", "NC", "https://nix-community.cachix.org",
                "nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=", 41, true));
        List<MirrorLogic.ExtraCacheSpec> mergedOv = MirrorLogic.mergeExtraCaches(storedOv);
        check(mergedOv.size() == 2
            && mergedOv.get(0).id.equals(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && mergedOv.get(0).builtin && !mergedOv.get(0).enabled && mergedOv.get(0).priority == 45
            && mergedOv.get(1).id.equals("c1") && !mergedOv.get(1).builtin,
            "mergeExtraCaches deduplicates by URL, preserves disabled toggle/priority, and appends custom caches");
        check(!MirrorLogic.buildNixConf(nju, mergedOv).contains("honkai.cachix.org"),
            "buildNixConf omits built-in honkai cache when disabled by user");

        /* 11. ELF64 PT_INTERP extraction, zip magic & sha256 digest normalization */
        byte[] elf = new byte[128];
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; elf[5] = 1; elf[16] = 3; elf[18] = (byte) 183;
        byte[] ie = new byte[256];
        ie[0] = 0x7f; ie[1] = 'E'; ie[2] = 'L'; ie[3] = 'F';
        ie[4] = 2; ie[5] = 1; ie[32] = 64; ie[54] = 56; ie[56] = 2;
        ie[64] = 1; /* PT_LOAD */
        ie[120] = 3; /* PT_INTERP */
        ie[128] = (byte) 176; /* p_offset */
        byte[] ip = "/nix/store/abc-glibc/lib/ld-linux-aarch64.so.1\0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ie[152] = (byte) ip.length; /* p_filesz */
        System.arraycopy(ip, 0, ie, 176, ip.length);
        check("/nix/store/abc-glibc/lib/ld-linux-aarch64.so.1".equals(MirrorLogic.readElf64Interp(ie, ie.length)),
            "reads PT_INTERP after PT_LOAD");
        check(MirrorLogic.readElf64Interp(ie, 180).isEmpty(), "rejects truncated PT_INTERP");
        check(MirrorLogic.readElf64Interp(elf, elf.length).isEmpty(), "returns empty when no phdrs");
        byte[] rel = ie.clone();
        rel[176] = 'r';
        check(MirrorLogic.readElf64Interp(rel, rel.length).isEmpty(), "rejects non-absolute PT_INTERP");

        check(MirrorLogic.isZipHeader(new byte[]{ 'P', 'K', 3, 4, 0 }, 5), "zip magic");
        check(!MirrorLogic.isZipHeader(new byte[]{ 0x7f, 'E', 'L', 'F' }, 4), "elf is not zip");
        check("a".repeat(64).equals(MirrorLogic.normalizeSha256Digest("sha256:" + "A".repeat(64))), "normalizes sha256 digest");
        check(MirrorLogic.normalizeSha256Digest("sha256:short").isEmpty(), "rejects short digest");

        /* 15. ALSA PulseAudio config builder & latest legacy flake template digest */
        String alsaBoth = MirrorLogic.buildAlsaConf(
            "/root/.local/state/oronix/runtime/lib/alsa-lib/libasound_module_pcm_pulse.so",
            "/root/.local/state/oronix/runtime/lib/alsa-lib/libasound_module_ctl_pulse.so");
        check(alsaBoth.contains("pcm_type.pulse") && alsaBoth.contains("ctl_type.pulse")
            && alsaBoth.contains("pcm.!default") && alsaBoth.contains("ctl.!default")
            && alsaBoth.contains("libasound_module_pcm_pulse.so")
            && alsaBoth.contains("libasound_module_ctl_pulse.so"), "buildAlsaConf pcm+ctl");
        String alsaPcmOnly = MirrorLogic.buildAlsaConf("/path/pcm.so", "");
        check(alsaPcmOnly.contains("pcm_type.pulse") && alsaPcmOnly.contains("pcm.!default")
            && !alsaPcmOnly.contains("ctl_type.pulse") && !alsaPcmOnly.contains("ctl.!default"), "buildAlsaConf pcm only");
        check(MirrorLogic.buildAlsaConf("", "/path/ctl.so").isEmpty()
            && MirrorLogic.buildAlsaConf("/bad\"quote.so", "").isEmpty()
            && MirrorLogic.buildAlsaConf("/bad\nline.so", "").isEmpty(), "buildAlsaConf rejects invalid paths");

        /* 16. Guest OS release identity & runtime tool symlink decisions */
        String osRel = MirrorLogic.GUEST_OS_RELEASE;
        check(osRel.contains("ID=oronix\n")
            && osRel.contains("NAME=\"Oronix Linux\"\n")
            && osRel.contains("PRETTY_NAME=\"Oronix Linux\"\n")
            && osRel.contains("HOME_URL=\"https://github.com/Era-Nova/oronix\"\n")
            && osRel.contains("BUG_REPORT_URL=\"https://github.com/Era-Nova/oronix/issues\"\n")
            && osRel.endsWith("\n"),
            "GUEST_OS_RELEASE has Oronix identity fields");
        check(!osRel.toLowerCase(Locale.US).contains("alpine"),
            "GUEST_OS_RELEASE must not mention alpine");

        String rtPrefix = "/root/.local/state/oronix/runtime/";
        String rtLdd = rtPrefix + "bin/ldd";
        String rtBash = rtPrefix + "bin/bash";
        String coreLdd = "/nix/var/nix/gcroots/oronix/core/bin/ldd";
        String coreBash = "/nix/var/nix/gcroots/oronix/core/bin/bash";
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, false, null, false, true, coreLdd)),
            "ldd links runtime ldd when missing");
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, coreLdd, false, true, coreLdd)),
            "ldd switches from core to runtime ldd");
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, null, false, true, coreLdd)),
            "ldd replaces a regular file when runtime ldd present");
        check(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, rtLdd, false, true, coreLdd) == null,
            "ldd no-op when already pointing to runtime ldd");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, coreLdd, false, true, coreLdd) == null,
            "ldd keeps core ldd before runtime exists");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, null, false, true, coreLdd) == null,
            "ldd keeps a regular file before runtime exists");
        check(coreLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, rtLdd, true, true, coreLdd)),
            "ldd falls back to core when runtime ldd disappears");
        check("".equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, rtLdd, true, false, coreLdd)),
            "ldd removes dangling runtime symlink when no fallback");
        check(coreLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, false, null, false, true, coreLdd)),
            "ldd links core when missing");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, false, null, false, false, coreLdd) == null,
            "ldd no-op when missing and no fallback exists");

        check(rtBash.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtBash, rtPrefix, true, coreBash, false, true, coreBash)),
            "sh points to runtime bash when present");
        check(MirrorLogic.chooseRuntimeToolLink(
            true, rtBash, rtPrefix, true, rtBash, false, true, coreBash) == null,
            "sh no-op when already pointing to runtime bash");
        check(coreBash.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, true, rtBash, true, true, coreBash)),
            "sh falls back to core bash when runtime bash disappears");
        check(coreBash.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, false, null, false, true, coreBash)),
            "sh links core bash when missing");
        check(coreBash.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, true, "/usr/bin/deleted-sh", true, true, coreBash)),
            "sh replaces a dangling non-runtime symlink");

        /* 17. Fonts fallback config & GuestFsSync managed config profile invariants */
        String defaultFontsXml = MirrorLogic.buildDefaultFontsConf("/root/.local/state/oronix/runtime");
        Document defaultFontsDoc = parseFontsConfXml(defaultFontsXml, "MirrorLogic.buildDefaultFontsConf");
        verifyFontRejectRules(defaultFontsDoc, "MirrorLogic.buildDefaultFontsConf");
        verifyGenericFontMatches(defaultFontsDoc, "MirrorLogic.buildDefaultFontsConf");
        check(defaultFontsXml.contains("<dir>/usr/share/fonts/android</dir>")
            && defaultFontsXml.contains("<dir>~/.nix-profile/share/fonts</dir>")
            && defaultFontsXml.contains("<dir>~/.local/state/oronix/runtime/share/fonts</dir>")
            && defaultFontsXml.contains("<dir>/root/.local/state/oronix/runtime/share/fonts</dir>"),
            "MirrorLogic.buildDefaultFontsConf includes Android, nix-profile, and runtime font dirs");
        check(defaultFontsXml.split("\n", -1).length <= 40,
            "MirrorLogic.buildDefaultFontsConf stays a compact pre-runtime fallback");
        check(defaultFontsXml.equals(MirrorLogic.buildDefaultFontsConf("")),
            "buildDefaultFontsConf falls back to default runtime state path when empty");

        try {
            check(!new File("app/assets/nix/flake.nix").exists() && !new File("app/assets/nix/flake.lock").exists(),
                "legacy bundled per-instance flake.nix and flake.lock are removed");

            File guestFsSync = new File("app/java/today/honkai/oronix/distro/GuestFsSync.java");
            check(guestFsSync.isFile(), "GuestFsSync.java exists");
            String gfsText = new String(Files.readAllBytes(guestFsSync.toPath()), StandardCharsets.UTF_8);
            check(gfsText.contains("MirrorLogic.buildDefaultFontsConf(InstanceProvisioner.RUNTIME_STATE)"),
                "GuestFsSync.DEFAULT_FONTS_CONF_XML delegates to MirrorLogic.buildDefaultFontsConf");
            check(gfsText.contains("GuestScriptAssets.load(\"tpl/zz-oronix-nix.sh\")"),
                "GuestFsSync delegates zz-oronix-nix.sh to GuestScriptAssets");
            String nixProf = GuestScriptAssets.load("tpl/zz-oronix-nix.sh");
            check(nixProf.indexOf("$HOME/.local/state/oronix/fonts.conf") >= 0
                && nixProf.indexOf("$HOME/.local/state/oronix/fonts.conf") < nixProf.indexOf("/root/.local/state/oronix/fonts.conf"),
                "tpl/zz-oronix-nix.sh checks $HOME/.local/state/oronix/fonts.conf before /root");
            check(nixProf.contains("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"\n"),
                "tpl/zz-oronix-nix.sh exports APPIMAGE_EXTRACT_AND_RUN with override preservation");
            check(nixProf.contains("ORONIX_CONFIG_DIR")
                && nixProf.contains("/profile.d/*.sh")
                && nixProf.contains("GSETTINGS_BACKEND")
                && nixProf.contains("GTK_A11Y")
                && nixProf.contains(GuestConfigLogic.INSTANCE_ENV_PATH)
                && nixProf.contains(GuestConfigLogic.USER_PROFILE_REL_PATH),
                "tpl/zz-oronix-nix.sh sources managed config profile.d, instance env and user profile");
            check(gfsText.contains("syncInstanceEnv(inst.extraEnv, rootfs)")
                && gfsText.contains("{ \"config\", \"config\" }")
                && gfsText.contains("InstanceProvisioner.CONFIG_STATE + \"/xdg/menus/applications.menu\""),
                "GuestFsSync projects config GC root, writes instance-env.sh, and drops legacy managed menu");
        } catch (Exception e) {
            throw new AssertionError("FAIL: reading GuestFsSync.java: " + e.getMessage(), e);
        }

        /* 18. ELF64 e_machine extraction & strict native arm64-v8a runtime ABI gate */
        byte[] a64Hdr = new byte[24];
        a64Hdr[0] = 0x7f; a64Hdr[1] = 'E'; a64Hdr[2] = 'L'; a64Hdr[3] = 'F';
        a64Hdr[4] = 2; a64Hdr[5] = 1; a64Hdr[18] = (byte) 183;
        check(MirrorLogic.readElf64Machine(a64Hdr, a64Hdr.length) == MirrorLogic.ELF_MACHINE_AARCH64,
            "reads EM_AARCH64 from ELF64 header");
        byte[] x64Hdr = a64Hdr.clone();
        x64Hdr[18] = (byte) 62;
        check(MirrorLogic.readElf64Machine(x64Hdr, x64Hdr.length) == MirrorLogic.ELF_MACHINE_X86_64,
            "reads EM_X86_64 from ELF64 header");
        check(MirrorLogic.readElf64Machine(a64Hdr, 19) == MirrorLogic.ELF_MACHINE_INVALID,
            "rejects truncated ELF header");
        byte[] elf32Hdr = a64Hdr.clone();
        elf32Hdr[4] = 1;
        check(MirrorLogic.readElf64Machine(elf32Hdr, elf32Hdr.length) == MirrorLogic.ELF_MACHINE_INVALID,
            "rejects ELF32 header");
        byte[] bigEndHdr = a64Hdr.clone();
        bigEndHdr[5] = 2;
        check(MirrorLogic.readElf64Machine(bigEndHdr, bigEndHdr.length) == MirrorLogic.ELF_MACHINE_INVALID,
            "rejects big-endian ELF header");

        check("arm64-v8a".equals(MirrorLogic.abiForKernelMachine("aarch64"))
            && "arm64-v8a".equals(MirrorLogic.abiForKernelMachine("arm64"))
            && "x86_64".equals(MirrorLogic.abiForKernelMachine("x86_64"))
            && "armeabi-v7a".equals(MirrorLogic.abiForKernelMachine("armv7l"))
            && "armeabi-v7a".equals(MirrorLogic.abiForKernelMachine("armv8l"))
            && "x86".equals(MirrorLogic.abiForKernelMachine("i686")),
            "normalizes uname machine strings");

        /* Real ARM64 device with arm64 libjanux.so -> ABI_OK */
        MirrorLogic.RuntimeAbiStatus arm64Ok = MirrorLogic.evaluateRuntimeAbi(
            "aarch64", MirrorLogic.ELF_MACHINE_AARCH64,
            new String[]{ "arm64-v8a" }, new String[]{ "arm64-v8a", "armeabi-v7a" });
        check(arm64Ok.isSupported() && arm64Ok.status == MirrorLogic.ABI_OK
            && "arm64-v8a".equals(arm64Ok.effectiveAbi)
            && "arm64-v8a".equals(arm64Ok.packagedJanuxAbi)
            && arm64Ok.diagnosticWarning().isEmpty(),
            "native arm64-v8a device with EM_AARCH64 janux passes");

        /* x86_64 Android emulator running arm64-v8a APK under libndk_translation (OX-804E44) -> ABI_TRANSLATED_MISMATCH */
        MirrorLogic.RuntimeAbiStatus emuMismatch = MirrorLogic.evaluateRuntimeAbi(
            "x86_64", MirrorLogic.ELF_MACHINE_AARCH64,
            new String[]{ "x86_64", "arm64-v8a" }, new String[]{ "x86_64", "arm64-v8a", "x86" });
        check(!emuMismatch.isSupported() && emuMismatch.isTranslatedMismatch()
            && emuMismatch.status == MirrorLogic.ABI_TRANSLATED_MISMATCH
            && "x86_64".equals(emuMismatch.effectiveAbi)
            && "arm64-v8a".equals(emuMismatch.packagedJanuxAbi)
            && emuMismatch.diagnosticWarning().contains("TRANSLATED_MISMATCH")
            && emuMismatch.diagnosticWarning().contains("kernel=x86_64")
            && emuMismatch.diagnosticWarning().contains("janux=arm64-v8a"),
            "x86_64 emulator running arm64 APK detected as TRANSLATED_MISMATCH");

        /* Spoofed emulator ordering arm64-v8a ahead of x86_64 in SUPPORTED_64_BIT_ABIS -> still caught via kernel uname */
        MirrorLogic.RuntimeAbiStatus spoofedEmu = MirrorLogic.evaluateRuntimeAbi(
            "x86_64", MirrorLogic.ELF_MACHINE_AARCH64,
            new String[]{ "arm64-v8a", "x86_64" }, new String[]{ "arm64-v8a", "x86_64" });
        check(!spoofedEmu.isSupported() && spoofedEmu.isTranslatedMismatch()
            && "x86_64".equals(spoofedEmu.effectiveAbi),
            "kernel uname overrides spoofed SUPPORTED_64_BIT_ABIS order");

        /* Pure x86_64 (even with unchecked or x86_64 janux) -> unsupported under arm64-only Plan A */
        MirrorLogic.RuntimeAbiStatus pureX64 = MirrorLogic.evaluateRuntimeAbi(
            "x86_64", MirrorLogic.ELF_MACHINE_UNCHECKED,
            new String[]{ "x86_64" }, new String[]{ "x86_64", "x86" });
        check(!pureX64.isSupported() && pureX64.status == MirrorLogic.ABI_UNSUPPORTED_ARCH
            && "x86_64".equals(pureX64.effectiveAbi)
            && pureX64.diagnosticWarning().contains("UNSUPPORTED_ARCH (x86_64)"),
            "pure x86_64 rejected as UNSUPPORTED_ARCH");
        MirrorLogic.RuntimeAbiStatus x64Self = MirrorLogic.evaluateRuntimeAbi(
            "x86_64", MirrorLogic.ELF_MACHINE_X86_64,
            new String[]{ "x86_64" }, new String[]{ "x86_64" });
        check(!x64Self.isSupported() && x64Self.status == MirrorLogic.ABI_UNSUPPORTED_ARCH,
            "x86_64 kernel with x86_64 janux still rejected under arm64-only release policy");

        /* 64-bit ARM kernel running 32-bit-only Android Go userland -> rejected as 32-bit */
        MirrorLogic.RuntimeAbiStatus arm32Userland = MirrorLogic.evaluateRuntimeAbi(
            "aarch64", MirrorLogic.ELF_MACHINE_UNCHECKED,
            new String[0], new String[]{ "armeabi-v7a", "armeabi" });
        check(!arm32Userland.isSupported() && arm32Userland.status == MirrorLogic.ABI_UNSUPPORTED_ARCH
            && "armeabi-v7a".equals(arm32Userland.effectiveAbi),
            "64-bit ARM kernel with 32-bit Android userland rejected");

        /* Real ARM64 device with missing/corrupt libjanux.so -> ABI_MISSING_JANUX */
        MirrorLogic.RuntimeAbiStatus missingJanux = MirrorLogic.evaluateRuntimeAbi(
            "aarch64", MirrorLogic.ELF_MACHINE_INVALID,
            new String[]{ "arm64-v8a" }, new String[]{ "arm64-v8a" });
        check(!missingJanux.isSupported() && missingJanux.status == MirrorLogic.ABI_MISSING_JANUX
            && missingJanux.diagnosticWarning().contains("MISSING_JANUX"),
            "missing/corrupt libjanux.so on arm64 rejected as MISSING_JANUX");

        /* Unchecked call on real ARM64 device -> ABI_OK */
        MirrorLogic.RuntimeAbiStatus arm64Unchecked = MirrorLogic.evaluateRuntimeAbi(
            "aarch64", MirrorLogic.ELF_MACHINE_UNCHECKED,
            new String[]{ "arm64-v8a" }, new String[]{ "arm64-v8a" });
        check(arm64Unchecked.isSupported() && "arm64-v8a".equals(arm64Unchecked.effectiveAbi),
            "unchecked call on native arm64 passes");

        /* HTTP redirect validation: HTTPS downgrade & loopback SSRF guards */
        check(MirrorLogic.validateHttpRedirect(
            "https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz",
            "https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz",
            "https://codeload.github.com/qrzbing/oronix-packages/tar.gz/abc") == null,
            "allows https -> https cross-host redirect");
        check(MirrorLogic.validateHttpRedirect(
            "http://mirror.local:8080/a", "http://mirror.local:8080/a", "http://mirror.local:8080/b") == null,
            "allows http -> http for custom HTTP mirror");
        check(MirrorLogic.validateHttpRedirect(
            "http://mirror.local:8080/a", "http://mirror.local:8080/a", "https://mirror.local/b") == null,
            "allows http -> https upgrade");
        check("Unsafe redirect downgrade".equals(MirrorLogic.validateHttpRedirect(
            "https://gh-proxy.com/a", "https://gh-proxy.com/a", "http://evil.example/a")),
            "blocks https -> http downgrade");
        check("Unsafe redirect downgrade".equals(MirrorLogic.validateHttpRedirect(
            "http://mirror.local/a", "https://cdn.example/a", "http://evil.example/a")),
            "blocks post-upgrade https -> http downgrade");
        check("Unsafe redirect scheme".equals(MirrorLogic.validateHttpRedirect(
            "https://gh-proxy.com/a", "https://gh-proxy.com/a", "file:///etc/passwd")),
            "blocks non-http/https redirect scheme");
        check("Unsafe redirect scheme".equals(MirrorLogic.validateHttpRedirect(
            "https://gh-proxy.com/a", "https://gh-proxy.com/a", "https://evil.com\\@127.0.0.1/")),
            "blocks backslash in redirect URL");

        String[] loopbackTargets = {
            "https://localhost/secret",
            "https://LOCALHOST./secret",
            "https://api.localhost/secret",
            "https://127.0.0.1:8080/secret",
            "https://127.255.0.1/secret",
            "https://127.1/secret",
            "https://0177.0.0.1/secret",
            "https://0x7f000001/secret",
            "https://2130706433/secret",
            "https://0.0.0.0/secret",
            "https://0/secret",
            "https://[::1]:8080/secret",
            "https://[::]/secret",
            "https://[0:0:0:0:0:0:0:1]/secret",
            "https://[::ffff:127.0.0.1]/secret",
            "https://[::ffff:7f00:1]/secret",
            "https://[::ffff:0.0.0.0]/secret",
            "https://[::127.0.0.1]/secret"
        };
        for (String target : loopbackTargets) {
            check("Unsafe redirect to loopback".equals(MirrorLogic.validateHttpRedirect(
                "https://gh-proxy.com/a", "https://gh-proxy.com/a", target)),
                "blocks external -> loopback redirect: " + target);
        }
        check(MirrorLogic.validateHttpRedirect(
            "https://gh-proxy.com/a", "https://gh-proxy.com/a", "https://[1.2.3.4::1]/secret") != null
            && MirrorLogic.isLoopbackOrUnspecifiedHost("[1.2.3.4::1]"),
            "malformed IPv6 literal fails closed");
        check(MirrorLogic.validateHttpRedirect(
            "https://gh-proxy.com/a", "https://gh-proxy.com/a", "https://1.1.1.1/ok") == null
            && MirrorLogic.validateHttpRedirect(
                "https://gh-proxy.com/a", "https://gh-proxy.com/a", "https://[2606:4700:4700::1111]/ok") == null
            && MirrorLogic.validateHttpRedirect(
                "https://gh-proxy.com/a", "https://gh-proxy.com/a", "https://[::ffff:1.1.1.1]/ok") == null,
            "allows redirects to non-loopback literal IPs");
        check(MirrorLogic.validateHttpRedirect(
            "http://127.0.0.1:8080/a", "http://127.0.0.1:8080/a", "http://localhost:8080/b") == null
            && MirrorLogic.validateHttpRedirect(
                "http://[::1]:8080/a", "http://[::1]:8080/a", "https://127.0.0.1:8443/b") == null,
            "allows loopback origin redirecting to loopback");
        check("Unsafe redirect downgrade".equals(MirrorLogic.validateHttpRedirect(
            "https://127.0.0.1:8443/a", "https://127.0.0.1:8443/a", "http://127.0.0.1:8080/b")),
            "blocks https -> http downgrade even on loopback origin");

        /* 19. Pure-JVM DNS/IP SSRF public-address validation (IPv4, IPv6, ULA, IPv4-mapped) */
        check(!MirrorLogic.isPublicIpv4Bytes(-1, 0) && !MirrorLogic.isPublicIpv4Bytes(256, 0)
            && !MirrorLogic.isPublicIpv4Bytes(1, -1) && !MirrorLogic.isPublicIpv4Bytes(1, 256),
            "isPublicIpv4Bytes rejects out-of-range octets");
        check(!MirrorLogic.isPublicIpv4Bytes(0, 0) && !MirrorLogic.isPublicIpv4Bytes(127, 0)
            && !MirrorLogic.isPublicIpv4Bytes(10, 0) && !MirrorLogic.isPublicIpv4Bytes(100, 64)
            && !MirrorLogic.isPublicIpv4Bytes(100, 127) && !MirrorLogic.isPublicIpv4Bytes(169, 254)
            && !MirrorLogic.isPublicIpv4Bytes(172, 16) && !MirrorLogic.isPublicIpv4Bytes(172, 31)
            && !MirrorLogic.isPublicIpv4Bytes(192, 168) && !MirrorLogic.isPublicIpv4Bytes(198, 18)
            && !MirrorLogic.isPublicIpv4Bytes(198, 19) && !MirrorLogic.isPublicIpv4Bytes(224, 0)
            && !MirrorLogic.isPublicIpv4Bytes(240, 0) && !MirrorLogic.isPublicIpv4Bytes(255, 255),
            "isPublicIpv4Bytes blocks private/CGNAT/benchmark/special/multicast/reserved ranges");
        check(MirrorLogic.isPublicIpv4Bytes(100, 63) && MirrorLogic.isPublicIpv4Bytes(100, 128)
            && MirrorLogic.isPublicIpv4Bytes(198, 17) && MirrorLogic.isPublicIpv4Bytes(198, 20),
            "isPublicIpv4Bytes allows neighbors of CGNAT and 198.18/15");
        check(MirrorLogic.isLoopbackOrUnspecifiedHost("127.0.0.08")
            && !MirrorLogic.isPublicRemoteHost("127.0.0.08")
            && !MirrorLogic.isPublicRemoteHost("example.123")
            && MirrorLogic.isPublicRemoteHost("mirrors.tuna.tsinghua.edu.cn"),
            "all-numeric final label blocked to prevent malformed octal IPv4");
        check(MirrorLogic.isPublicIpv4Bytes(1, 1) && MirrorLogic.isPublicIpv4Bytes(8, 8)
            && MirrorLogic.isPublicIpv4Bytes(140, 82) && MirrorLogic.isPublicIpv4Bytes(169, 253)
            && MirrorLogic.isPublicIpv4Bytes(169, 255) && MirrorLogic.isPublicIpv4Bytes(172, 15)
            && MirrorLogic.isPublicIpv4Bytes(172, 32) && MirrorLogic.isPublicIpv4Bytes(192, 167)
            && MirrorLogic.isPublicIpv4Bytes(192, 169) && MirrorLogic.isPublicIpv4Bytes(223, 255),
            "isPublicIpv4Bytes allows public ranges and boundary neighbors");

        try {
            check(!MirrorLogic.isPublicIpAddress(null), "isPublicIpAddress rejects null");
            byte[][] blockedIps = {
                { 0, 0, 0, 0 },
                { 0, 1, 2, 3 },
                { 127, 0, 0, 1 },
                { 127, (byte) 255, (byte) 255, (byte) 254 },
                { 10, 0, 0, 1 },
                { 10, (byte) 255, (byte) 255, (byte) 255 },
                { (byte) 169, (byte) 254, (byte) 169, (byte) 254 },
                { (byte) 172, 16, 0, 1 },
                { (byte) 172, 31, (byte) 255, (byte) 255 },
                { (byte) 192, (byte) 168, 0, 1 },
                { (byte) 224, 0, 0, 1 },
                { (byte) 240, 0, 0, 1 },
                { (byte) 255, (byte) 255, (byte) 255, (byte) 255 },
                /* IPv6 ::, ::1, fe80::1, febf::1, fec0::1, fc00::1, fd12::1, ff02::1, NAT64, 6to4, Teredo */
                { 0,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,0 },
                { 0,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xfe, (byte) 0x80, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xfe, (byte) 0xbf, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xfe, (byte) 0xc0, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xfc, 0, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xfd, 0x12, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { (byte) 0xff, 0x02, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1 },
                { 0, 0x64, (byte) 0xff, (byte) 0x9b, 0,0,0,0, 0,0,0,0, 1,2,3,4 },
                { 0x20, 0x02, (byte) 0xc0, (byte) 0xa8, 0,1,0,0, 0,0,0,0, 0,0,0,1 },
                { 0x20, 0x01, 0,0, 0x41,0x36, (byte) 0xe3,0x78, 0,0,0,0, 0,0,0,1 },
                /* IPv4-mapped ::ffff:a.b.c.d private/non-public */
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, 0,0,0,0 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, 127,0,0,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, 10,0,0,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, (byte) 169,(byte) 254,1,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, (byte) 172,16,0,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, (byte) 192,(byte) 168,1,5 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, (byte) 224,0,0,1 },
                /* IPv4-compatible ::a.b.c.d private/loopback */
                { 0,0,0,0, 0,0,0,0, 0,0,0,0, 127,0,0,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,0,0, 10,0,0,1 }
            };
            for (byte[] raw : blockedIps) {
                InetAddress addr = InetAddress.getByAddress(raw);
                check(!MirrorLogic.isPublicIpAddress(addr), "blocks non-public IP: " + addr.getHostAddress());
            }

            byte[][] publicIps = {
                { 1, 1, 1, 1 },
                { 8, 8, 8, 8 },
                { (byte) 140, 82, 121, 4 },
                { (byte) 172, 15, (byte) 255, (byte) 255 },
                { (byte) 172, 32, 0, 1 },
                { (byte) 192, (byte) 167, 1, 1 },
                { (byte) 192, (byte) 169, 1, 1 },
                { (byte) 223, (byte) 255, (byte) 255, (byte) 255 },
                { 0x26, 0x06, 0x47, 0, 0,0,0,0, 0,0,0,0, 0,0,0x11,0x11 },
                { 0x20, 0x01, 0x48, 0x60, 0x48, 0x60, 0,0, 0,0,0,0, 0,0,(byte) 0x88,(byte) 0x88 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, 1,1,1,1 },
                { 0,0,0,0, 0,0,0,0, 0,0,(byte) 0xff,(byte) 0xff, (byte) 140,82,121,4 }
            };
            for (byte[] raw : publicIps) {
                InetAddress addr = InetAddress.getByAddress(raw);
                check(MirrorLogic.isPublicIpAddress(addr), "allows public IP: " + addr.getHostAddress());
            }
        } catch (Exception e) {
            throw new AssertionError("FAIL: isPublicIpAddress test: " + e.getMessage(), e);
        }

        System.out.println("MirrorLogicTest: ALL PASSED");
    }
}
