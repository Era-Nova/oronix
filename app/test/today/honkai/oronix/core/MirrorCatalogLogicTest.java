package today.honkai.oronix.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/** Pure-JVM tests for EcdsaP256Logic & MirrorCatalogLogic (seed parsing, ECDSA P-256, anti-rollback, SSRF, profiles). */
public final class MirrorCatalogLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            MirrorCatalogLogic.parseOfficialCatalog(json.getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static String baseCatalog(String extraJson) {
        return "{"
            + "\"format\":\"oronix-mirrors\","
            + "\"schemaVersion\":1,"
            + "\"catalogId\":\"era-nova-official\","
            + "\"name\":\"Official\","
            + "\"description\":\"Desc\","
            + "\"homepage\":\"https://github.com/Era-Nova/oronix-mirrors\","
            + "\"catalogSeq\":5,"
            + "\"generatedAt\":\"2026-12-27T07:00:00Z\","
            + "\"defaultProfileByLang\":{\"zh\":\"cn-default\",\"*\":\"global-official\"},"
            + "\"profiles\":["
            + "{\"id\":\"cn-default\",\"name\":\"CN\",\"description\":\"CN\",\"region\":\"cn\","
            + "\"defaultMirrorId\":\"tuna\",\"githubMirrorMode\":\"auto\",\"extraCacheIds\":[\"honkai\"]},"
            + "{\"id\":\"global-official\",\"name\":\"Global\",\"description\":\"Global\",\"region\":\"global\","
            + "\"defaultMirrorId\":\"official\",\"githubMirrorMode\":\"direct\",\"extraCacheIds\":[\"honkai\"]}"
            + "],"
            + "\"mirrors\":["
            + "{\"id\":\"tuna\",\"name\":\"TUNA\",\"description\":\"Tsinghua\",\"region\":\"cn\","
            + "\"baseUrl\":\"https://mirrors.tuna.tsinghua.edu.cn\",\"backupId\":\"nju\",\"healthy\":true,\"priority\":10},"
            + "{\"id\":\"nju\",\"name\":\"NJU\",\"description\":\"Nanjing\",\"region\":\"cn\","
            + "\"baseUrl\":\"https://mirrors.nju.edu.cn\",\"backupId\":\"tuna\",\"healthy\":true,\"priority\":20},"
            + "{\"id\":\"official\",\"name\":\"Official\",\"description\":\"Upstream\",\"region\":\"global\","
            + "\"baseUrl\":\"\",\"backupId\":\"\",\"healthy\":true,\"priority\":100}"
            + "],"
            + extraJson
            + "}";
    }

    public static void main(String[] args) throws Exception {
        testBundledSeedParsing();
        testMinimalFallback();
        testEcdsaP256SignVerifyAndDerCanonical();
        testAntiRollbackAndLocaleDefaultProfile();
        testGithubMirrorHealthAndAllDownFallback();
        testStrictSchemaCapsAndSecurityRejections();
        testSeedRelease();
        System.out.println("MirrorCatalogLogicTest: " + passed + " checks passed");
    }

    private static void testBundledSeedParsing() throws Exception {
        File seedFile = new File("app/assets/mirrors/mirrors-seed.json");
        check(seedFile.isFile(), "bundled app/assets/mirrors/mirrors-seed.json exists");
        byte[] raw = Files.readAllBytes(seedFile.toPath());
        MirrorCatalogLogic.MirrorCatalog cat = MirrorCatalogLogic.parseOfficialCatalog(raw);

        check("era-nova-official".equals(cat.catalogId), "seed catalogId");
        check(cat.catalogSeq >= 1L, "seed catalogSeq >= 1");
        check(cat.profiles.size() == 2, "seed has 2 profiles");
        check(cat.mirrors.size() == 6, "seed has 6 mirrors");
        check(cat.githubMirrors.size() == 2, "seed has 2 githubMirrors");
        check(cat.extraCaches.size() == 1 && "honkai".equals(cat.extraCaches.get(0).id), "seed has honkai extraCache");
        check(cat.packageSources.size() == 2, "seed has 2 packageSources");
        check(cat.templateSources.size() == 1 && "official".equals(cat.templateSources.get(0).id), "seed has official templateSource");

        check("tuna".equals(cat.findMirror("nju").backupId), "seed nju backupId=tuna");
        check("nju".equals(cat.findMirror("tuna").backupId), "seed tuna backupId=nju");
        check("".equals(cat.findMirror("official").backupId), "seed official backupId empty");
        check(Arrays.asList("https://hk.gh-proxy.org", "https://gh-proxy.com")
            .equals(cat.activeHealthyGithubMirrorPrefixes()), "seed healthy githubMirrors order");
    }

    private static void testMinimalFallback() {
        MirrorCatalogLogic.MirrorCatalog fb = MirrorCatalogLogic.MINIMAL_FALLBACK;
        check(fb.mirrors.size() == 1 && MirrorLogic.ID_OFFICIAL.equals(fb.mirrors.get(0).id),
            "minimal fallback contains official mirror only");
        check(fb.githubMirrors.isEmpty(), "minimal fallback has zero hardcoded CN proxies");
        check(fb.profiles.size() == 1 && "global-official".equals(fb.profiles.get(0).id),
            "minimal fallback has global-official profile");
        check(fb.extraCaches.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(fb.extraCaches.get(0).id),
            "minimal fallback keeps honkai cache");
    }

    private static void testEcdsaP256SignVerifyAndDerCanonical() throws Exception {
        byte[] payload = "{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogSeq\":2}".getBytes(StandardCharsets.UTF_8);

        /* Pinned official keys (k1 + k2) are non-empty, distinct, valid P-256 SPKI, and empty key list still fails closed. */
        check(MirrorCatalogLogic.PINNED_CATALOG_PUBKEYS_SPKI_B64.size() == 2,
            "PINNED_CATALOG_PUBKEYS_SPKI_B64 has k1 + k2");
        check(!MirrorCatalogLogic.CATALOG_PUBKEY_K1_SPKI_B64.equals(MirrorCatalogLogic.CATALOG_PUBKEY_K2_SPKI_B64),
            "pinned k1 and k2 keys are distinct");
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, "AAAA"),
            "verifyOfficialSignature rejects invalid signature against pinned keys");
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, "AAAA", Collections.emptyList()),
            "verifyOfficialSignature fails closed with empty key list");

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp1 = kpg.generateKeyPair();
        KeyPair kp2 = kpg.generateKeyPair();
        String pub1 = Base64.getEncoder().encodeToString(kp1.getPublic().getEncoded());
        String pub2 = Base64.getEncoder().encodeToString(kp2.getPublic().getEncoded());

        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(kp1.getPrivate());
        signer.update(payload);
        byte[] sigDer = signer.sign();
        String sigB64 = Base64.getEncoder().encodeToString(sigDer);

        check(EcdsaP256Logic.isCanonicalP256DerSignature(sigDer), "generated DER signature is canonical");
        check(MirrorCatalogLogic.verifyOfficialSignature(payload, sigB64 + "\n", Collections.singletonList(pub1)),
            "verifies valid signature against k1");
        check(MirrorCatalogLogic.verifyOfficialSignature(payload, sigB64, Arrays.asList(pub2, pub1)),
            "verifies valid signature across rotated key list [k2, k1]");
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, sigB64, Collections.singletonList(pub2)),
            "rejects signature from wrong key");

        byte[] tampered = Arrays.copyOf(payload, payload.length);
        tampered[tampered.length - 2] ^= 1;
        check(!MirrorCatalogLogic.verifyOfficialSignature(tampered, sigB64, Collections.singletonList(pub1)),
            "rejects tampered payload");

        byte[] badSig = Arrays.copyOf(sigDer, sigDer.length);
        badSig[badSig.length - 1] ^= 1;
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, Base64.getEncoder().encodeToString(badSig),
            Collections.singletonList(pub1)), "rejects tampered signature bytes");

        /* Non-canonical Base64 (embedded whitespace / bad padding) */
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, sigB64.substring(0, 10) + " " + sigB64.substring(10),
            Collections.singletonList(pub1)), "rejects whitespace inside base64");
        check(!MirrorCatalogLogic.verifyOfficialSignature(payload, "", Collections.singletonList(pub1)),
            "rejects empty sig");

        /* Non-canonical ASN.1 DER structural cases */
        byte[] trailingGarbage = Arrays.copyOf(sigDer, sigDer.length + 1);
        check(!EcdsaP256Logic.isCanonicalP256DerSignature(trailingGarbage), "rejects DER trailing byte");

        byte[] longFormSeqLen = new byte[sigDer.length + 1];
        longFormSeqLen[0] = 0x30;
        longFormSeqLen[1] = (byte) 0x81;
        longFormSeqLen[2] = sigDer[1];
        System.arraycopy(sigDer, 2, longFormSeqLen, 3, sigDer.length - 2);
        check(!EcdsaP256Logic.isCanonicalP256DerSignature(longFormSeqLen), "rejects non-minimal DER sequence length");

        /* Negative r scalar (high bit set without leading 0x00) */
        byte[] negR = new byte[]{ 0x30, 0x06, 0x02, 0x01, (byte) 0x80, 0x02, 0x01, 0x01 };
        check(!EcdsaP256Logic.isCanonicalP256DerSignature(negR), "rejects negative DER INTEGER");

        /* Superfluous leading zero when next byte high bit is 0 */
        byte[] extraZero = new byte[]{ 0x30, 0x07, 0x02, 0x02, 0x00, 0x7f, 0x02, 0x01, 0x01 };
        check(!EcdsaP256Logic.isCanonicalP256DerSignature(extraZero), "rejects superfluous leading 0x00 in DER INTEGER");

        /* Zero scalar */
        byte[] zeroScalar = new byte[]{ 0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x01 };
        check(!EcdsaP256Logic.isCanonicalP256DerSignature(zeroScalar), "rejects zero DER scalar");
    }

    private static void testAntiRollbackAndLocaleDefaultProfile() {
        check(MirrorCatalogLogic.isCatalogSeqAllowed(5, 5, 1), "equal seq allowed");
        check(MirrorCatalogLogic.isCatalogSeqAllowed(6, 5, 1), "higher seq allowed");
        check(!MirrorCatalogLogic.isCatalogSeqAllowed(4, 5, 1), "rollback below current rejected");
        check(!MirrorCatalogLogic.isCatalogSeqAllowed(2, 0, 3), "rollback below seed rejected");
        check(!MirrorCatalogLogic.isCatalogSeqAllowed(-1, 0, 0), "negative seq rejected");

        MirrorCatalogLogic.MirrorCatalog cat = MirrorCatalogLogic.activeCatalog();
        check("cn-default".equals(MirrorCatalogLogic.resolveDefaultProfile(cat, "zh-CN").id), "zh-CN -> cn-default");
        check("cn-default".equals(MirrorCatalogLogic.resolveDefaultProfile(cat, "zh_Hans_SG").id), "zh_Hans -> cn-default");
        check("global-official".equals(MirrorCatalogLogic.resolveDefaultProfile(cat, "en-US").id), "en-US -> global-official");
        check("global-official".equals(MirrorCatalogLogic.resolveDefaultProfile(cat, "").id), "empty lang -> global-official");
    }

    private static void testGithubMirrorHealthAndAllDownFallback() {
        String mixed = baseCatalog("\"githubMirrors\":["
            + "{\"id\":\"m1\",\"name\":\"M1\",\"region\":\"cn\",\"prefix\":\"https://a.example.com\",\"healthy\":false,\"priority\":10},"
            + "{\"id\":\"m2\",\"name\":\"M2\",\"region\":\"cn\",\"prefix\":\"https://b.example.com\",\"healthy\":true,\"priority\":20}"
            + "]");
        MirrorCatalogLogic.MirrorCatalog c1 = MirrorCatalogLogic.parseOfficialCatalog(mixed.getBytes(StandardCharsets.UTF_8));
        check(Collections.singletonList("https://b.example.com").equals(c1.activeHealthyGithubMirrorPrefixes()),
            "filters unhealthy githubMirrors when at least one is healthy");

        String allDown = baseCatalog("\"githubMirrors\":["
            + "{\"id\":\"m1\",\"name\":\"M1\",\"region\":\"cn\",\"prefix\":\"https://a.example.com\",\"healthy\":false,\"priority\":10},"
            + "{\"id\":\"m2\",\"name\":\"M2\",\"region\":\"cn\",\"prefix\":\"https://b.example.com\",\"healthy\":false,\"priority\":20}"
            + "]");
        MirrorCatalogLogic.MirrorCatalog c2 = MirrorCatalogLogic.parseOfficialCatalog(allDown.getBytes(StandardCharsets.UTF_8));
        check(Arrays.asList("https://a.example.com", "https://b.example.com").equals(c2.activeHealthyGithubMirrorPrefixes()),
            "all-unhealthy fallback returns ALL official prefixes instead of empty list");
    }

    private static void testStrictSchemaCapsAndSecurityRejections() {
        /* Format / schema / catalogId / catalogSeq rejections */
        expectParseFail("{\"format\":\"other\",\"schemaVersion\":1,\"catalogId\":\"era-nova-official\",\"catalogSeq\":1,\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "wrong format");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":2,\"catalogId\":\"era-nova-official\",\"catalogSeq\":1,\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "wrong schemaVersion");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogId\":\"community-x\",\"catalogSeq\":1,\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "non-official catalogId");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogId\":\"era-nova-official\",\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "missing catalogSeq");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogId\":\"era-nova-official\",\"catalogSeq\":-1,\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "negative catalogSeq");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogId\":\"era-nova-official\",\"catalogSeq\":1.5,\"mirrors\":[{\"id\":\"official\",\"name\":\"O\"}]}", "float catalogSeq");
        expectParseFail("{\"format\":\"oronix-mirrors\",\"schemaVersion\":1,\"catalogId\":\"era-nova-official\",\"catalogSeq\":1,\"mirrors\":[{\"id\":\"tuna\",\"name\":\"T\",\"baseUrl\":\"https://mirrors.tuna.tsinghua.edu.cn\"}]}", "missing official mirror");

        /* Array cap (> 16 githubMirrors) */
        StringBuilder manyGh = new StringBuilder("\"githubMirrors\":[");
        for (int i = 0; i < 17; i++) {
            if (i > 0) manyGh.append(',');
            manyGh.append("{\"id\":\"g").append(i).append("\",\"name\":\"G\",\"prefix\":\"https://g").append(i).append(".example.com\",\"healthy\":true}");
        }
        manyGh.append(']');
        expectParseFail(baseCatalog(manyGh.toString()), "rejects >16 githubMirrors");

        /* SSRF / URL / query / fragment / encoded traversal / private IP / numeric TLD rejections */
        String[] badUrls = {
            "http://mirrors.example.com",
            "https://user:pass@mirrors.example.com",
            "https://mirrors.example.com?foo=1",
            "https://mirrors.example.com#frag",
            "https://mirrors.example.com/%2e%2e/x",
            "https://mirrors.example.com/a%2fb",
            "https://mirrors.example.com/a%5cb",
            "https://mirrors.example.com/a%00b",
            "https://mirrors.example.com/../etc",
            "https://localhost/m",
            "https://127.0.0.1/m",
            "https://127.0.0.08/m",
            "https://10.0.0.1/m",
            "https://100.64.0.1/m",
            "https://198.18.0.1/m",
            "https://example.123/m",
            "https://[::1]/m",
            "https://[fc00::1]/m",
            "https://[fe80::1]/m",
            "https://[fec0::1]/m",
            "https://[64:ff9b::1.2.3.4]/m",
            "https://[2002:c0a8:101::1]/m",
            "https://[2001:0:4136:e378::1]/m"
        };
        for (String u : badUrls) {
            expectParseFail(baseCatalog("\"githubMirrors\":[{\"id\":\"bad\",\"name\":\"Bad\",\"prefix\":\"" + u + "\",\"healthy\":true}]"),
                "rejects bad URL: " + u);
        }

        /* First-party GitHub hosts rejected in githubMirrors[].prefix */
        for (String ghHost : new String[]{ "https://github.com", "https://raw.githubusercontent.com", "https://api.github.com" }) {
            expectParseFail(baseCatalog("\"githubMirrors\":[{\"id\":\"fp\",\"name\":\"FP\",\"prefix\":\"" + ghHost + "\",\"healthy\":true}]"),
                "rejects first-party GitHub host as mirror prefix: " + ghHost);
        }

        /* Invalid publicKey in extraCaches */
        expectParseFail(baseCatalog("\"extraCaches\":[{\"id\":\"bad\",\"name\":\"Bad\",\"url\":\"https://c.example.com\",\"publicKey\":\"not-a-valid-key\"}]"),
            "rejects invalid extraCache publicKey");

        /* Reserved nixos-unstable rejected in packageSources */
        expectParseFail(baseCatalog("\"packageSources\":[{\"id\":\"nixos-unstable\",\"name\":\"Bad\",\"type\":\"flake\",\"flakeUrl\":\"github:evil/nixpkgs\"}]"),
            "rejects nixos-unstable in packageSources");

        /* Non-canonical URL for official templateSource rejected */
        expectParseFail(baseCatalog("\"templateSources\":[{\"id\":\"official\",\"name\":\"Spoof\",\"url\":\"https://evil.example.com/templates/index.json\"}]"),
            "rejects spoofed official templateSource URL");
    }

    private static void testSeedRelease() {
        check(MirrorLogic.seedSha256("arm64-v8a").matches("[0-9a-f]{64}"), "arm64 seed SHA-256 is hex");
        check(MirrorLogic.seedUrl("arm64-v8a").equals(
            "https://github.com/Era-Nova/oronix-seed/releases/download/v1/oronix-seed-aarch64-linux.tar.gz"),
            "arm64 seed URL is the oronix-seed release asset");
        for (String abi : new String[] {"x86_64", "armeabi-v7a"}) {
            check(MirrorLogic.seedSha256(abi).isEmpty() && MirrorLogic.seedUrl(abi).isEmpty(), abi + " has no seed");
        }
    }
}
