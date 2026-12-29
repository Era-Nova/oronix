package today.honkai.oronix.api;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exhaustive pure-JVM unit tests for {@link ApiBridgeLogic}.
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiBridgeLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putI32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putI64(byte[] b, int off, long v) {
        putI32(b, off, (int) v);
        putI32(b, off + 4, (int) (v >>> 32));
    }

    private static void writePhdr(byte[] elf, int off, int pType, int pFlags,
                                  long pOffset, long pVaddr, long pFilesz, long pMemsz, long pAlign) {
        putI32(elf, off, pType);
        putI32(elf, off + 4, pFlags);
        putI64(elf, off + 8, pOffset);
        putI64(elf, off + 16, pVaddr);
        putI64(elf, off + 24, pVaddr);
        putI64(elf, off + 32, pFilesz);
        putI64(elf, off + 40, pMemsz);
        putI64(elf, off + 48, pAlign);
    }

    private static byte[] makeStaticArm64Elf(int eType, boolean withDynamic,
                                             boolean withDtNeeded, boolean withPtInterp) {
        int phnum = 1 + (withDynamic ? 1 : 0) + (withPtInterp ? 1 : 0);
        int phoff = 64;
        int dynOff = phoff + phnum * 56;
        int dynSize = withDynamic ? 48 : 0;
        int totalSize = dynOff + dynSize + 64;
        byte[] elf = new byte[totalSize];

        elf[0] = 0x7f;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = 2; /* ELFCLASS64 */
        elf[5] = 1; /* ELFDATA2LSB */
        elf[6] = 1; /* EV_CURRENT */

        putU16(elf, 16, eType);
        putU16(elf, 18, 183 /* EM_AARCH64 */);
        putI32(elf, 20, 1);
        putI64(elf, 32, phoff);
        putU16(elf, 52, 64);
        putU16(elf, 54, 56);
        putU16(elf, 56, phnum);

        int idx = 0;
        writePhdr(elf, phoff + (idx++) * 56, 1 /* PT_LOAD */, 5, 0L, 0L, totalSize, totalSize + 4096L, 65536L);
        if (withPtInterp) {
            writePhdr(elf, phoff + (idx++) * 56, 3 /* PT_INTERP */, 4, dynOff, dynOff, 16L, 16L, 1L);
        }
        if (withDynamic) {
            writePhdr(elf, phoff + (idx++) * 56, 2 /* PT_DYNAMIC */, 6, dynOff, dynOff, dynSize, dynSize, 8L);
            putI64(elf, dynOff, withDtNeeded ? 1L /* DT_NEEDED */ : 7L /* DT_RELA */);
            putI64(elf, dynOff + 8, 0x100L);
            putI64(elf, dynOff + 16, 0L /* DT_NULL */);
            putI64(elf, dynOff + 24, 0L);
        }
        return elf;
    }

    private static void testConstants() {
        check("today.honkai.oronix.api".equals(ApiBridgeLogic.COMPANION_PACKAGE), "COMPANION_PACKAGE");
        check("today.honkai.oronix".equals(ApiBridgeLogic.HOST_PACKAGE), "HOST_PACKAGE");
        check("today.honkai.oronix.apibridge.ApiBridgeIpcService".equals(ApiBridgeLogic.IPC_SERVICE_CLASS),
            "IPC_SERVICE_CLASS");
        check("today.honkai.oronix.apibridge.ApiBridgeSetupActivity".equals(ApiBridgeLogic.SETUP_ACTIVITY_CLASS),
            "SETUP_ACTIVITY_CLASS");
        check("today.honkai.oronix.apibridge.ApiBridgeActionActivity".equals(ApiBridgeLogic.ACTION_ACTIVITY_CLASS),
            "ACTION_ACTIVITY_CLASS");
        check("today.honkai.oronix.api.EXTRA_ACTION_TOKEN".equals(ApiBridgeLogic.EXTRA_ACTION_TOKEN),
            "EXTRA_ACTION_TOKEN");
        check("assets/bin/arm64-v8a/oronix-api-tools".equals(ApiBridgeLogic.ASSET_REL_PATH), "ASSET_REL_PATH");
        check("/run/oronix/api-tools".equals(ApiBridgeLogic.GUEST_TOOLS_DIR), "GUEST_TOOLS_DIR");
        check("oronix-api-tools".equals(ApiBridgeLogic.TOOL_BIN_NAME), "TOOL_BIN_NAME");
        check("/run/user/0/api.sock".equals(ApiBridgeLogic.DEFAULT_GUEST_SOCK), "DEFAULT_GUEST_SOCK");
        check(ApiBridgeLogic.PROTOCOL_VERSION == 1, "PROTOCOL_VERSION == 1");
        check(ApiBridgeLogic.MAX_JSON_BYTES == 65536, "MAX_JSON_BYTES == 65536");
        check(ApiBridgeLogic.MAX_CONCURRENT_CALLS == 16, "MAX_CONCURRENT_CALLS == 16");
        check(ApiBridgeLogic.DOMAIN_COUNT == 5, "DOMAIN_COUNT == 5");
        check(ApiBridgeLogic.CORE_APPLET_LINKS.size() == 1
            && "oronix-api".equals(ApiBridgeLogic.CORE_APPLET_LINKS.get(0)), "CORE_APPLET_LINKS");
        check(ApiBridgeLogic.TERMUX_COMPAT_APPLETS.size() == 24, "24 TERMUX_COMPAT_APPLETS");
        check(ApiBridgeLogic.ALL_V1_METHODS.size() == 30, "30 v1 domain methods");
    }

    private static void testDomainsPoliciesAndStatusFlags() {
        check(ApiBridgeLogic.isValidDomain(ApiBridgeLogic.DOMAIN_DEVICE), "DOMAIN_DEVICE valid");
        check(ApiBridgeLogic.isValidDomain(ApiBridgeLogic.DOMAIN_NEARBY), "DOMAIN_NEARBY valid");
        check(!ApiBridgeLogic.isValidDomain(-1), "-1 domain invalid");
        check(!ApiBridgeLogic.isValidDomain(ApiBridgeLogic.DOMAIN_COUNT), "DOMAIN_COUNT invalid");

        check(ApiBridgeLogic.defaultPolicyForDomain(ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_ALLOW,
            "default device == ALLOW");
        check(ApiBridgeLogic.defaultPolicyForDomain(ApiBridgeLogic.DOMAIN_UI) == ApiBridgeLogic.POLICY_ASK,
            "default ui == ASK");
        check(ApiBridgeLogic.defaultPolicyForDomain(ApiBridgeLogic.DOMAIN_LOCATION) == ApiBridgeLogic.POLICY_OFF,
            "default location == OFF");
        check(ApiBridgeLogic.defaultPolicyForDomain(ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_OFF,
            "default camera == OFF");
        check(ApiBridgeLogic.defaultPolicyForDomain(ApiBridgeLogic.DOMAIN_NEARBY) == ApiBridgeLogic.POLICY_OFF,
            "default nearby == OFF");

        int packed = ApiBridgeLogic.defaultDomainPoliciesPacked();
        check(ApiBridgeLogic.unpackDomainPolicy(packed, ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_ALLOW,
            "unpacked default device");
        check(ApiBridgeLogic.unpackDomainPolicy(packed, ApiBridgeLogic.DOMAIN_UI) == ApiBridgeLogic.POLICY_ASK,
            "unpacked default ui");
        check(ApiBridgeLogic.unpackDomainPolicy(packed, ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_OFF,
            "unpacked default camera");

        packed = ApiBridgeLogic.withDomainPolicy(packed, ApiBridgeLogic.DOMAIN_CAMERA, ApiBridgeLogic.POLICY_ALLOW);
        check(ApiBridgeLogic.unpackDomainPolicy(packed, ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_ALLOW,
            "withDomainPolicy updates camera");
        check(ApiBridgeLogic.unpackDomainPolicy(packed, ApiBridgeLogic.DOMAIN_UI) == ApiBridgeLogic.POLICY_ASK,
            "withDomainPolicy preserves neighbors");

        /* Invalid policy clamped to OFF */
        int clamped = ApiBridgeLogic.withDomainPolicy(packed, ApiBridgeLogic.DOMAIN_DEVICE, 99);
        check(ApiBridgeLogic.unpackDomainPolicy(clamped, ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_OFF,
            "invalid policy clamps to OFF");
        /* Raw reserved bits (3) unpack to OFF */
        check(ApiBridgeLogic.unpackDomainPolicy(0x3 << (ApiBridgeLogic.DOMAIN_LOCATION * 2),
            ApiBridgeLogic.DOMAIN_LOCATION) == ApiBridgeLogic.POLICY_OFF, "reserved 2-bit value 3 -> OFF");

        check("device".equals(ApiBridgeLogic.domainName(ApiBridgeLogic.DOMAIN_DEVICE)), "domainName device");
        check("nearby".equals(ApiBridgeLogic.domainName(ApiBridgeLogic.DOMAIN_NEARBY)), "domainName nearby");
        check(ApiBridgeLogic.parseDomainName("  CAMERA ") == ApiBridgeLogic.DOMAIN_CAMERA, "parseDomainName CAMERA");
        check(ApiBridgeLogic.parseDomainName("bogus") == -1, "parseDomainName bogus");
        check("ask".equals(ApiBridgeLogic.policyName(ApiBridgeLogic.POLICY_ASK)), "policyName ask");


        int sf = ApiBridgeLogic.packStatusFlags(true, true, true, 12);
        check((sf & ApiBridgeLogic.STATUS_SERVICE_READY) != 0, "STATUS_SERVICE_READY");
        check((sf & ApiBridgeLogic.STATUS_GLOBAL_ENABLED) != 0, "STATUS_GLOBAL_ENABLED");
        check((sf & ApiBridgeLogic.STATUS_FGS_ACTIVE) != 0, "STATUS_FGS_ACTIVE");
        check(ApiBridgeLogic.unpackActiveCalls(sf) == 12, "unpackActiveCalls == 12");
        check(ApiBridgeLogic.unpackActiveCalls(ApiBridgeLogic.packStatusFlags(false, false, false, -5)) == 0,
            "negative active calls clamped to 0");
        check(ApiBridgeLogic.unpackActiveCalls(ApiBridgeLogic.packStatusFlags(false, false, false, 100)) == 63,
            "large active calls clamped to 63");
    }

    private static void testMethodsPolicyEvaluationAndErrors() {
        check(ApiBridgeLogic.isValidMethodName("device.battery"), "device.battery valid");
        check(ApiBridgeLogic.isValidMethodName("ui.notify.post"), "ui.notify.post valid");
        check(ApiBridgeLogic.isValidMethodName("a_b-1.c2"), "underscore/hyphen/digits valid");
        check(!ApiBridgeLogic.isValidMethodName(null), "null method rejected");
        check(!ApiBridgeLogic.isValidMethodName(""), "empty method rejected");
        check(!ApiBridgeLogic.isValidMethodName(".device"), "leading dot rejected");
        check(!ApiBridgeLogic.isValidMethodName("device."), "trailing dot rejected");
        check(!ApiBridgeLogic.isValidMethodName("device..battery"), "double dot rejected");
        check(!ApiBridgeLogic.isValidMethodName("Device.battery"), "uppercase rejected");
        check(!ApiBridgeLogic.isValidMethodName("device/battery"), "slash rejected");

        check(ApiBridgeLogic.isSystemMethod(ApiBridgeLogic.METHOD_SYSTEM_STATUS), "system.status is system");
        check(ApiBridgeLogic.isSystemMethod(ApiBridgeLogic.METHOD_SYSTEM_CAPS), "system.caps is system");
        check(!ApiBridgeLogic.isSystemMethod(ApiBridgeLogic.METHOD_DEVICE_BATTERY), "device.battery not system");
        check(ApiBridgeLogic.domainForMethod(ApiBridgeLogic.METHOD_SYSTEM_STATUS) == -1, "system method domain -1");
        check(ApiBridgeLogic.domainForMethod(ApiBridgeLogic.METHOD_CAMERA_PHOTO) == ApiBridgeLogic.DOMAIN_CAMERA,
            "camera.photo domain");

        check(ApiBridgeLogic.isValidActionToken("0123456789abcdef0123456789abcdef"), "32 lower hex valid");
        check(!ApiBridgeLogic.isValidActionToken("0123456789ABCDEF0123456789abcdef"), "uppercase rejected");
        check(!ApiBridgeLogic.isValidActionToken("0123456789abcdef"), "short token rejected");
        check(!ApiBridgeLogic.isValidActionToken(null), "null token rejected");

        int defPol = ApiBridgeLogic.defaultDomainPoliciesPacked();
        check(ApiBridgeLogic.evaluateCallPolicy(false, defPol, ApiBridgeLogic.METHOD_DEVICE_BATTERY)
            == ApiBridgeLogic.PolicyDecision.DENY_DISABLED, "global disabled -> DENY_DISABLED");
        check(ApiBridgeLogic.evaluateCallPolicy(true, defPol, ApiBridgeLogic.METHOD_SYSTEM_STATUS)
            == ApiBridgeLogic.PolicyDecision.ALLOW, "system.status allowed");
        check(ApiBridgeLogic.evaluateCallPolicy(true, defPol, "unknown.method")
            == ApiBridgeLogic.PolicyDecision.DENY_UNKNOWN_METHOD, "unknown method -> DENY_UNKNOWN_METHOD");
        check(ApiBridgeLogic.evaluateCallPolicy(true, defPol, ApiBridgeLogic.METHOD_DEVICE_BATTERY)
            == ApiBridgeLogic.PolicyDecision.ALLOW, "device.battery default ALLOW");
        check(ApiBridgeLogic.evaluateCallPolicy(true, defPol, ApiBridgeLogic.METHOD_UI_TOAST)
            == ApiBridgeLogic.PolicyDecision.ASK_USER, "ui.toast default ASK_USER");
        check(ApiBridgeLogic.evaluateCallPolicy(true, defPol, ApiBridgeLogic.METHOD_CAMERA_PHOTO)
            == ApiBridgeLogic.PolicyDecision.DENY_POLICY, "camera.photo default DENY_POLICY");

        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.RESULT_OK) == 0, "OK -> 0");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_POLICY_DENIED) == -13, "POLICY_DENIED -> -EACCES");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_NO_PERMISSION) == -1, "NO_PERMISSION -> -EPERM");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_INVALID_ARGS) == -22, "INVALID_ARGS -> -EINVAL");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_UNKNOWN_METHOD) == -38, "UNKNOWN -> -ENOSYS");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_UNSUPPORTED) == -19, "UNSUPPORTED -> -ENODEV");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_BUSY) == -16, "BUSY -> -EBUSY");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_TIMEOUT) == -110, "TIMEOUT -> -ETIMEDOUT");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_CANCELLED) == -125, "CANCELLED -> -ECANCELED");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_TOO_MANY_CALLS) == -11, "TOO_MANY -> -EAGAIN");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_INTERNAL) == -5, "INTERNAL -> -EIO");
        check("user_denied".equals(ApiBridgeLogic.resultCodeName(ApiBridgeLogic.ERR_USER_DENIED)),
            "resultCodeName user_denied");
    }

    private static void testElfValidator() {
        byte[] staticPie = makeStaticArm64Elf(3 /* ET_DYN */, true, false, false);
        check(ApiBridgeLogic.validateStaticArm64Elf(staticPie),
            "accepts static-pie ET_DYN ARM64 ELF: " + ApiBridgeLogic.validateStaticArm64ElfReason(staticPie));

        byte[] staticExec = makeStaticArm64Elf(2 /* ET_EXEC */, false, false, false);
        check(ApiBridgeLogic.validateStaticArm64Elf(staticExec), "accepts static ET_EXEC ARM64 ELF");

        check(!ApiBridgeLogic.validateStaticArm64Elf(null), "rejects null ELF");
        check(!ApiBridgeLogic.validateStaticArm64Elf(new byte[32]), "rejects truncated ELF");
        check(!ApiBridgeLogic.validateStaticArm64Elf(makeStaticArm64Elf(3, true, false, true)),
            "rejects PT_INTERP");
        check(!ApiBridgeLogic.validateStaticArm64Elf(makeStaticArm64Elf(3, true, true, false)),
            "rejects DT_NEEDED");

        byte[] x86 = staticPie.clone();
        putU16(x86, 18, 62);
        check(!ApiBridgeLogic.validateStaticArm64Elf(x86), "rejects EM_X86_64");
    }

    private static void testJsonCodec() {
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("str", "hello \"world\"\nline2");
        obj.put("int", Integer.valueOf(42));
        obj.put("dbl", Double.valueOf(3.5));
        obj.put("nan", Double.valueOf(Double.NaN));
        obj.put("bool", Boolean.TRUE);
        obj.put("list", Arrays.asList("a", "b"));
        String json = ApiBridgeLogic.toJson(obj);

        Map<String, Object> parsed = ApiBridgeLogic.parseJsonObject(json);
        check("hello \"world\"\nline2".equals(ApiBridgeLogic.getJsonString(parsed, "str", "")), "JSON string round-trip");
        check(ApiBridgeLogic.getJsonInt(parsed, "int", 0) == 42, "JSON int round-trip");
        check(Math.abs(ApiBridgeLogic.getJsonDouble(parsed, "dbl", 0.0) - 3.5) < 1e-9, "JSON double round-trip");
        check(parsed.get("nan") == null, "NaN serialized as null");
        check(ApiBridgeLogic.getJsonBoolean(parsed, "bool", false), "JSON bool round-trip");
        check(Arrays.asList("a", "b").equals(ApiBridgeLogic.getJsonStringList(parsed, "list")), "JSON string list");

        String errJson = ApiBridgeLogic.buildErrorJson(ApiBridgeLogic.ERR_POLICY_DENIED, "Camera\nOFF");
        Map<String, Object> errMap = ApiBridgeLogic.parseJsonObject(errJson);
        check(!ApiBridgeLogic.getJsonBoolean(errMap, "ok", true), "error JSON ok=false");
        check(ApiBridgeLogic.getJsonInt(errMap, "code", -1) == ApiBridgeLogic.ERR_POLICY_DENIED, "error JSON code");
        check("policy_denied".equals(ApiBridgeLogic.getJsonString(errMap, "error", "")), "error JSON name");
        check("Camera OFF".equals(ApiBridgeLogic.getJsonString(errMap, "message", "")), "error JSON sanitized message");

        check(ApiBridgeLogic.parseJsonObject("").isEmpty(), "empty string -> empty map");
        check(ApiBridgeLogic.parseJsonObject(null).isEmpty(), "null string -> empty map");

        /* Malformed / non-object / excessive nesting must throw */
        boolean threw = false;
        try {
            ApiBridgeLogic.parseJsonObject("[1,2,3]");
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "rejects array at root");

        threw = false;
        try {
            ApiBridgeLogic.parseJsonObject("{\"a\":1} trailing");
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "rejects trailing garbage");

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i <= ApiBridgeLogic.MAX_JSON_DEPTH + 2; i++) deep.append("{\"a\":");
        deep.append("1");
        for (int i = 0; i <= ApiBridgeLogic.MAX_JSON_DEPTH + 2; i++) deep.append("}");
        threw = false;
        try {
            ApiBridgeLogic.parseJsonObject(deep.toString());
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "rejects excessive JSON nesting");

        /* Unicode escape decoding */
        Map<String, Object> uni = ApiBridgeLogic.parseJsonObject("{\"t\":\"\\u0041\\u4e2d\"}");
        check("A\u4e2d".equals(ApiBridgeLogic.getJsonString(uni, "t", "")), "unicode escape decoded");

        check(Collections.emptyList().equals(ApiBridgeLogic.getJsonStringList(null, "k")), "null list safe");
    }

    public static void main(String[] args) {
        testConstants();
        testDomainsPoliciesAndStatusFlags();
        testMethodsPolicyEvaluationAndErrors();
        testElfValidator();
        testJsonCodec();
        System.out.println("ApiBridgeLogicTest: " + passed + " checks passed");
    }
}
