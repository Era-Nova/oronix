package today.honkai.oronix.portal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class DbusCodecTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void checkThrows(ThrowingRunnable r, String msg) {
        try {
            r.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("FAIL (expected IOException): " + msg);
    }

    private interface ThrowingRunnable { void run() throws IOException; }

    private static final class MockFdInputStream extends ByteArrayInputStream implements DbusCodec.FdSource {
        private final ArrayDeque<Integer> fds = new ArrayDeque<>();

        MockFdInputStream(byte[] buf, int... initialFds) {
            super(buf);
            for (int fd : initialFds) fds.addLast(fd);
        }

        @Override
        public int[] takeFds(int count) throws IOException {
            if (fds.size() < count) throw new IOException("Not enough mock FDs");
            int[] out = new int[count];
            for (int i = 0; i < count; i++) out[i] = fds.removeFirst();
            return out;
        }
    }

    private static byte[] buildMessageWithUnixFds(int serial, String iface, String member,
                                                  String bodySig, byte[] body, int unixFds) {
        int bodyLen = body != null ? body.length : 0;
        DbusCodec.Writer w = new DbusCodec.Writer(128 + bodyLen);
        w.writeByte('l');
        w.writeByte(DbusCodec.TYPE_METHOD_CALL);
        w.writeByte(0);
        w.writeByte(1);
        w.writeUint32(bodyLen);
        w.writeUint32(serial);
        int[] arr = w.beginArray(8);
        w.writeHeaderField(DbusCodec.HDR_PATH, "o", DbusCodec.PORTAL_PATH);
        w.writeHeaderField(DbusCodec.HDR_INTERFACE, "s", iface);
        w.writeHeaderField(DbusCodec.HDR_MEMBER, "s", member);
        if (bodySig != null && !bodySig.isEmpty()) {
            w.writeHeaderField(DbusCodec.HDR_SIGNATURE, "g", bodySig);
        }
        w.writeHeaderFieldUint32(DbusCodec.HDR_UNIX_FDS, unixFds);
        w.endArray(arr);
        w.align(8);
        if (bodyLen > 0) w.writeRaw(body);
        return w.toByteArray();
    }

    private static String mapBind(String host, String[] binds, boolean write) {
        return DbusCodec.mapHostToGuest(host, binds, write, root -> root);
    }

    private static void testBindMapping() {
        String[] binds = { "/storage/emulated/0:/mnt/sdcard", "/storage/emulated/0/Download:/dl" };
        check("/mnt/sdcard/Docs/a.txt".equals(
            mapBind("/storage/emulated/0/Docs/a.txt", binds, false)), "bind map");
        check("/dl/x.zip".equals(
            mapBind("/storage/emulated/0/Download/x.zip", binds, true)), "longest bind map");
        check(mapBind("/storage/emulated/00/x", binds, false) == null, "boundary respected");

        String[] modes = { "/storage/emulated/0:/mnt/sdcard:rw", "/storage/emulated/0/Docs/:/docs/:ro" };
        check("/docs/a.txt".equals(mapBind("/storage/emulated/0/Docs/a.txt", modes, false)),
            "read-only bind option is not part of the guest path");
        check("/mnt/sdcard/a.txt".equals(mapBind("/storage/emulated/0/a.txt", modes, true)),
            "explicit writable bind option is not part of the guest path");
        check(mapBind("/storage/emulated/0/Docs/a.txt", modes, true) == null,
            "a read-only child must not fall back to the writable parent on save");
        String[] writableChild = { "/src/work:/work:rw", "/src:/all:ro" };
        check("/work/draft".equals(mapBind("/src/work/draft", writableChild, true)),
            "a writable child can override a read-only parent");
        String[] aliases = { "/src:/one:rw", "/src:/two:ro" };
        check("/one/file".equals(mapBind("/src/file", aliases, false)),
            "first matching alias wins on read");
        check(mapBind("/src/file", aliases, true) == null,
            "an equally specific read-only alias blocks direct write access");
        String[] shadowed = { "/src:/mnt:rw", "/other:/mnt/docs:ro" };
        check(mapBind("/src/docs/a.txt", shadowed, false) == null,
            "a nested guest mount would open a different host file");
        check(mapBind("/src/docs/a.txt", shadowed, true) == null,
            "a nested guest mount must not receive the save");
        check("/mnt/docs2/a.txt".equals(mapBind("/src/docs2/a.txt", shadowed, true)),
            "guest mount checks respect path boundaries");
        String[] duplicate = { "/src:/mnt", "/other:/mnt:rw" };
        for (boolean write : new boolean[] { false, true }) {
            check(mapBind("/src/a", duplicate, write) == null,
                "do not assume the first mount owns a duplicate guest destination");
            check(mapBind("/other/a", duplicate, write) == null,
                "do not assume the last mount owns a duplicate guest destination");
        }
        for (String guest : new String[] { "/mnt/../other", "/mnt/./docs", "/mnt//docs", "mnt" }) {
            check(mapBind("/src/a", new String[] { "/src:" + guest }, false) == null,
                "a non-normal destination cannot identify the selected guest file");
        }
        check(mapBind("/src/../a", new String[] { "/src:/mnt" }, true) == null,
            "non-normal guest suffix must not escape the mount");
        check(mapBind("src/a", new String[] { "src:/mnt" }, true) == null,
            "a relative host path cannot identify a direct document");
        check(mapBind("/src/docs/a", new String[] { "/src:/mnt:rw", "other:/mnt/docs" }, true) == null,
            "a legacy relative host can still shadow an absolute guest selection");
        check(mapBind("/src/a", new String[] { "/src:/:rw" }, false) == null,
            "Janux does not allow a bind to guest root");
        for (String option : new String[] { "", "unknown", "ro:rw" }) {
            check(mapBind("/src/file", new String[] { "/src:/dst:" + option }, false) == null,
                "reject malformed bind option: " + option);
        }

        java.util.function.Function<String, String> canonical = root ->
            root.replace("/sdcard", "/storage/emulated/0");
        String file = "/storage/emulated/0/Docs/a";
        String[] aliasChild = { "/storage/emulated/0:/all:rw", "/sdcard/Docs:/docs:ro" };
        check("/docs/a".equals(DbusCodec.mapHostToGuest(file, aliasChild, false, canonical)),
            "a canonical child is more specific than its parent");
        check(DbusCodec.mapHostToGuest(file, aliasChild, true, canonical) == null,
            "a read-only alias protects the selected host file");
        String[] aliasTie = { "/storage/emulated/0:/all", "/sdcard:/readonly:ro" };
        check(DbusCodec.mapHostToGuest(file, aliasTie, true, canonical) == null,
            "equally specific host aliases must agree on write access");
    }

    public static void main(String[] args) throws Exception {
        /* 1. Empty array alignment: length=0 followed by padding to 8-byte struct/dict boundary */
        DbusCodec.Writer w = new DbusCodec.Writer();
        w.writeString("p"); // 4 + 1 + 1 = 6
        w.writeString("https://example.com"); // align 8, 4 + 19 + 1 = 24 -> 32
        w.writeByte(0x42); // 33 -> array length at 36..39, dict element aligned to 40
        int[] empty = w.beginArray(8);
        w.endArray(empty);
        w.writeUint32(0x12345678); // at 40..43
        byte[] raw = w.toByteArray();
        check(raw.length == 44, "empty dict padded length: " + raw.length);
        DbusCodec.Reader r = new DbusCodec.Reader(raw, false);
        check("p".equals(r.readString()), "s1");
        check("https://example.com".equals(r.readString()), "s2");
        check(r.readByte() == 0x42, "marker");
        check(r.readVarDict().isEmpty(), "empty vardict");
        check(r.readUint32() == 0x12345678, "trailing uint32 after empty dict");

        /* 1b. Empty array starting at 8-byte aligned offset must still pad 4 bytes after length=0 */
        DbusCodec.Writer w2 = new DbusCodec.Writer();
        w2.writeUint32(1); w2.writeUint32(2); // offset 8
        int[] e2 = w2.beginArray(8); // len=0 at 8..11, pad at 12..15
        w2.endArray(e2);
        w2.writeUint32(0xCAFEBABE); // at 16..19
        byte[] raw2 = w2.toByteArray();
        check(raw2.length == 20, "8B-aligned empty dict len: " + raw2.length);
        DbusCodec.Reader r2 = new DbusCodec.Reader(raw2, false);
        check(r2.readUint32() == 1 && r2.readUint32() == 2, "prefix");
        check(r2.readVarDict().isEmpty(), "empty dict 2");
        check(r2.readUint32() == 0xCAFEBABE, "after padded empty dict");

        /* 2. Complex FileChooser options (filters a(sa(us)), current_folder ay, handle_token s, multiple b) */
        DbusCodec.Writer fc = new DbusCodec.Writer();
        fc.writeString("");
        fc.writeString("Open");
        int[] opts = fc.beginArray(8);
        // handle_token
        fc.align(8); fc.writeString("handle_token"); fc.writeSignature("s"); fc.writeString("tok_1");
        // multiple
        fc.align(8); fc.writeString("multiple"); fc.writeSignature("b"); fc.writeBool(true);
        // current_folder (ay)
        fc.align(8); fc.writeString("current_folder"); fc.writeSignature("ay");
        int[] ay = fc.beginArray(1); fc.writeRaw("/tmp\0".getBytes(StandardCharsets.UTF_8)); fc.endArray(ay);
        // filters a(sa(us))
        fc.align(8); fc.writeString("filters"); fc.writeSignature("a(sa(us))");
        int[] fl = fc.beginArray(8);
        fc.align(8); fc.writeString("Images");
        int[] pats = fc.beginArray(8);
        fc.align(8); fc.writeUint32(0); fc.writeString("*.png");
        fc.align(8); fc.writeUint32(1); fc.writeString("image/jpeg");
        fc.endArray(pats);
        fc.endArray(fl);
        // empty choices a(ssa(ss)s)
        fc.align(8); fc.writeString("choices"); fc.writeSignature("a(ssa(ss)s)");
        int[] ch = fc.beginArray(8); fc.endArray(ch);
        fc.endArray(opts);

        byte[] frame = DbusCodec.buildMessage(
            DbusCodec.TYPE_METHOD_CALL, 0, 7, DbusCodec.PORTAL_PATH,
            "org.freedesktop.portal.FileChooser", "OpenFile", null, 0,
            "org.freedesktop.portal.Desktop", "ssa{sv}", fc.toByteArray());
        DbusCodec.Message msg = DbusCodec.readMessage(new ByteArrayInputStream(frame));
        check(msg != null && msg.serial == 7 && "OpenFile".equals(msg.member), "msg header");
        check("ssa{sv}".equals(msg.signature), "msg sig");
        DbusCodec.Reader mr = msg.bodyReader();
        check("".equals(mr.readString()) && "Open".equals(mr.readString()), "fc title");
        Map<String, DbusCodec.Variant> omap = mr.readVarDict();
        check("tok_1".equals(omap.get("handle_token").value), "handle_token");
        check(Boolean.TRUE.equals(omap.get("multiple").value), "multiple");
        check(Arrays.equals("/tmp\0".getBytes(StandardCharsets.UTF_8), (byte[]) omap.get("current_folder").value), "ay");
        Map<String, String> mimeMap = new HashMap<>();
        mimeMap.put("png", "image/png");
        String[] mimes = DbusCodec.extractMimeFilters(omap, mimeMap::get);
        check(mimes != null && Arrays.equals(mimes, new String[]{ "image/png", "image/jpeg" }), "mimes");
        check("/tmp".equals(DbusCodec.extractBytePath(omap, "current_folder")), "extractBytePath trims NUL");
        check(DbusCodec.extractBytePath(omap, "missing") == null, "extractBytePath missing -> null");
        Map<String, DbusCodec.Variant> pathOpts = new HashMap<>();
        pathOpts.put("utf8_no_nul", new DbusCodec.Variant("ay", "/root/文档/a b.rs".getBytes(StandardCharsets.UTF_8)));
        pathOpts.put("embedded_nul", new DbusCodec.Variant("ay", "/root/ok\0ignored".getBytes(StandardCharsets.UTF_8)));
        pathOpts.put("only_nul", new DbusCodec.Variant("ay", new byte[]{ 0 }));
        pathOpts.put("str_fallback", new DbusCodec.Variant("s", "/home/user"));
        check("/root/文档/a b.rs".equals(DbusCodec.extractBytePath(pathOpts, "utf8_no_nul")), "extractBytePath UTF-8");
        check("/root/ok".equals(DbusCodec.extractBytePath(pathOpts, "embedded_nul")), "extractBytePath embedded NUL");
        check(DbusCodec.extractBytePath(pathOpts, "only_nul") == null, "extractBytePath empty NUL -> null");
        check("/home/user".equals(DbusCodec.extractBytePath(pathOpts, "str_fallback")), "extractBytePath string fallback");

        List<DbusCodec.FileFilter> parsedFilters = DbusCodec.extractFileFilters(omap);
        check(parsedFilters.size() == 1
            && "Images".equals(parsedFilters.get(0).name)
            && parsedFilters.get(0).globs.equals(Collections.singletonList("*.png"))
            && parsedFilters.get(0).mimes.equals(Collections.singletonList("image/jpeg")),
            "extractFileFilters extracts name, globs, and mimes");

        /* current_filter is placed first and deduplicated against filters */
        DbusCodec.Writer cfw = new DbusCodec.Writer();
        int[] cfo = cfw.beginArray(8);
        cfw.align(8); cfw.writeString("current_filter"); cfw.writeSignature("(sa(us))");
        cfw.align(8); cfw.writeString("Rust");
        int[] cfp = cfw.beginArray(8); cfw.align(8); cfw.writeUint32(0); cfw.writeString("*.rs"); cfw.endArray(cfp);
        cfw.align(8); cfw.writeString("filters"); cfw.writeSignature("a(sa(us))");
        int[] cfl = cfw.beginArray(8);
        cfw.align(8); cfw.writeString("All");
        int[] fp1 = cfw.beginArray(8); cfw.align(8); cfw.writeUint32(0); cfw.writeString("*"); cfw.endArray(fp1);
        cfw.align(8); cfw.writeString("Rust");
        int[] fp2 = cfw.beginArray(8); cfw.align(8); cfw.writeUint32(0); cfw.writeString("*.rs"); cfw.endArray(fp2);
        cfw.endArray(cfl); cfw.endArray(cfo);
        List<DbusCodec.FileFilter> dedupFilters = DbusCodec.extractFileFilters(
            new DbusCodec.Reader(cfw.toByteArray(), false).readVarDict());
        check(dedupFilters.size() == 2
            && "Rust".equals(dedupFilters.get(0).name)
            && "All".equals(dedupFilters.get(1).name),
            "current_filter promoted first and deduplicated");

        /* Oversized filter/pattern counts are bounded to MAX_FILE_FILTERS / MAX_PATTERNS_PER_FILTER */
        DbusCodec.Writer bigFw = new DbusCodec.Writer();
        int[] bigFo = bigFw.beginArray(8);
        bigFw.align(8); bigFw.writeString("filters"); bigFw.writeSignature("a(sa(us))");
        int[] bigFl = bigFw.beginArray(8);
        for (int i = 0; i < 90; i++) {
            bigFw.align(8); bigFw.writeString("Filter" + i);
            int[] bigP = bigFw.beginArray(8);
            int pCount = (i == 0) ? 90 : 1;
            for (int j = 0; j < pCount; j++) {
                bigFw.align(8); bigFw.writeUint32(0); bigFw.writeString("*.e" + j);
            }
            bigFw.endArray(bigP);
        }
        bigFw.endArray(bigFl); bigFw.endArray(bigFo);
        List<DbusCodec.FileFilter> cappedFilters = DbusCodec.extractFileFilters(
            new DbusCodec.Reader(bigFw.toByteArray(), false).readVarDict());
        check(cappedFilters.size() == DbusCodec.MAX_FILE_FILTERS,
            "extractFileFilters capped at MAX_FILE_FILTERS: " + cappedFilters.size());
        check(cappedFilters.get(0).globs.size() == DbusCodec.MAX_PATTERNS_PER_FILTER,
            "extractFileFilters patterns capped at MAX_PATTERNS_PER_FILTER: " + cappedFilters.get(0).globs.size());

        /* Wildcard filter disables MIME restriction */
        DbusCodec.Writer wf = new DbusCodec.Writer();
        int[] wo = wf.beginArray(8);
        wf.align(8); wf.writeString("filters"); wf.writeSignature("a(sa(us))");
        int[] wfl = wf.beginArray(8);
        wf.align(8); wf.writeString("PNG");
        int[] wp1 = wf.beginArray(8); wf.align(8); wf.writeUint32(1); wf.writeString("image/png"); wf.endArray(wp1);
        wf.align(8); wf.writeString("All");
        int[] wp2 = wf.beginArray(8); wf.align(8); wf.writeUint32(0); wf.writeString("*"); wf.endArray(wp2);
        wf.endArray(wfl); wf.endArray(wo);
        check(DbusCodec.extractMimeFilters(new DbusCodec.Reader(wf.toByteArray(), false).readVarDict(), mimeMap::get) == null,
            "wildcard removes restriction");

        /* 3. Big-endian message decoding */
        ByteBuffer bb = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 'B').put((byte) 2).put((byte) 0).put((byte) 1); // BE METHOD_RETURN v1
        bb.putInt(4); // bodyLen
        bb.putInt(9); // serial
        bb.putInt(8); // fieldsLen
        // field 5 (REPLY_SERIAL): code=5, sig="u" (1,'u',0), pad to 4, val=3
        bb.put((byte) 5).put((byte) 1).put((byte) 'u').put((byte) 0).putInt(3);
        // body at offset 24: uint32 42
        bb.putInt(42);
        DbusCodec.Message bem = DbusCodec.readMessage(new ByteArrayInputStream(bb.array(), 0, 28));
        check(bem != null && bem.bigEndian && bem.replySerial == 3, "BE reply serial");
        check(bem.bodyReader().readUint32() == 42, "BE body");

        /* 4. Settings.Read double-wrapped variant vs ReadOne single-wrapped */
        DbusCodec.Writer sw = new DbusCodec.Writer();
        sw.writeVariantDoubleUint32(1);
        DbusCodec.Writer so = new DbusCodec.Writer();
        so.writeVariantUint32(2);
        DbusCodec.Variant dv = new DbusCodec.Reader(sw.toByteArray(), false).readVariant(1);
        check("v".equals(dv.sig) && dv.value instanceof DbusCodec.Variant, "Read outer variant");
        DbusCodec.Variant inner = (DbusCodec.Variant) dv.value;
        check("u".equals(inner.sig) && Integer.valueOf(1).equals(inner.value), "Read inner uint32");
        DbusCodec.Variant sv = new DbusCodec.Reader(so.toByteArray(), false).readVariant(1);
        check("u".equals(sv.sig) && Integer.valueOf(2).equals(sv.value), "ReadOne uint32");
        DbusCodec.Writer eu = new DbusCodec.Writer();
        eu.writeUint32(1);
        int[] eua = eu.beginArray(8);
        eu.align(8); eu.writeString("uris"); eu.writeVariantStringArray(Collections.emptyList());
        eu.endArray(eua);
        DbusCodec.Reader eur = new DbusCodec.Reader(eu.toByteArray(), false);
        check(eur.readUint32() == 1, "cancel response code");
        Map<String, DbusCodec.Variant> eum = eur.readVarDict();
        check(eum.containsKey("uris") && "as".equals(eum.get("uris").sig), "empty uris variant present");

        /* 5. Request handles, namespace matching, URI allowlist, file:// encoding, path mapping */
        check("/org/freedesktop/portal/desktop/request/1_42/abc_9".equals(
            DbusCodec.makeRequestHandle(":1.42", "abc_9", 1)), "valid handle");
        check("/org/freedesktop/portal/desktop/request/1_42/oronix_5".equals(
            DbusCodec.makeRequestHandle(":1.42", "../bad", 5)), "invalid token fallback");
        check(DbusCodec.matchesNamespace("org.freedesktop.appearance", Collections.emptyList()), "empty ns");
        check(DbusCodec.matchesNamespace("org.freedesktop.appearance", Collections.singletonList("")), "blank ns");
        check(DbusCodec.matchesNamespace("org.freedesktop.appearance", Collections.singletonList("org.freedesktop.*")), "glob ns");
        check(!DbusCodec.matchesNamespace("org.freedesktop.appearance", Collections.singletonList("org.gnome.*")), "other ns");

        check(DbusCodec.isAllowedUriScheme("file"), "file scheme allowed");
        check(DbusCodec.isAllowedUriScheme("FILE"), "FILE scheme allowed");
        check(DbusCodec.isAllowedOpenUri("https://example.com/a?b=1"), "https allowed");
        check(DbusCodec.isAllowedOpenUri("HTTP://EXAMPLE.COM"), "http uppercase allowed");
        check(DbusCodec.isAllowedOpenUri("mailto:a@b.com"), "mailto allowed");
        check(DbusCodec.isAllowedOpenUri("tel:+8613800"), "tel allowed");
        check(DbusCodec.isAllowedOpenUri("file:///home/user/doc.pdf"), "file:/// allowed");
        check(DbusCodec.isAllowedOpenUri("file://localhost/home/user/doc.pdf"), "file://localhost allowed");
        check(DbusCodec.isAllowedOpenUri("FILE://LOCALHOST/root/a.txt#top"), "uppercase FILE://LOCALHOST allowed");
        check(!DbusCodec.isAllowedOpenUri("file://remote.example/etc/passwd"), "remote file host rejected");
        check(!DbusCodec.isAllowedOpenUri("file:/etc/passwd"), "single-slash file URI rejected");
        check(!DbusCodec.isAllowedOpenUri("file://"), "empty file URI rejected");
        check(!DbusCodec.isAllowedOpenUri("file:///"), "root-only file URI rejected");
        check(!DbusCodec.isAllowedOpenUri("file://localhost"), "file://localhost without path rejected");
        check(!DbusCodec.isAllowedOpenUri("file://localhost/"), "file://localhost/ without path rejected");
        check(!DbusCodec.isAllowedOpenUri("content://today.honkai.oronix/x"), "content rejected");
        check(!DbusCodec.isAllowedOpenUri("intent:#Intent;end"), "intent rejected");
        check(!DbusCodec.isAllowedOpenUri("javascript:alert(1)"), "javascript rejected");
        check(!DbusCodec.isAllowedOpenUri("https://"), "empty host rejected");
        check(!DbusCodec.isAllowedOpenUri("https://a.com/\n"), "ctrl rejected");

        check("file:///run/user/0/portal/1/a%20b%23%3F%25%E4%B8%AD.txt".equals(
            DbusCodec.fileUri("/run/user/0/portal/1/a b#?%中.txt")), "fileUri encoding");
        check("report.txt".equals(DbusCodec.sanitizeFileName("../../report.txt", "f")), "sanitize traversal");
        check("f".equals(DbusCodec.sanitizeFileName("..", "f")), "sanitize dotdot");

        testBindMapping();

        /* 6. Clean EOF and malformed frames */
        check(DbusCodec.readMessage(new ByteArrayInputStream(new byte[0])) == null, "clean eof");
        checkThrows(() -> DbusCodec.readMessage(new ByteArrayInputStream(new byte[]{ 'l', 1, 0 })), "truncated");
        byte[] badEndian = new byte[16]; badEndian[0] = 'X';
        checkThrows(() -> DbusCodec.readMessage(new ByteArrayInputStream(badEndian)), "bad endian");
        byte[] huge = new byte[16]; huge[0] = 'l'; huge[3] = 1; huge[8] = 1; huge[7] = 0x7f;
        checkThrows(() -> DbusCodec.readMessage(new ByteArrayInputStream(huge)), "huge body");
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 80; i++) deep.append('a');
        deep.append('y');
        checkThrows(() -> DbusCodec.completeTypeEnd(deep.toString(), 0, 0), "deep signature");

        /* 7. Dynamic Portal Introspection & Interface Version */
        String xmlWithFc = DbusCodec.introspectXml(DbusCodec.PORTAL_PATH, true);
        String xmlNoFc = DbusCodec.introspectXml(DbusCodec.PORTAL_PATH, false);
        check(DbusCodec.introspectXml(DbusCodec.PORTAL_PATH).equals(xmlWithFc),
            "1-arg introspectXml delegates to includeFileChooser=true");
        check(xmlWithFc.contains(DbusCodec.IFACE_FILE_CHOOSER)
            && xmlWithFc.contains("OpenFile")
            && xmlWithFc.contains("SaveFile")
            && xmlWithFc.contains(DbusCodec.IFACE_OPEN_URI)
            && xmlWithFc.contains(DbusCodec.IFACE_SETTINGS)
            && xmlWithFc.contains(DbusCodec.IFACE_NOTIFICATION)
            && xmlWithFc.contains("AddNotification")
            && xmlWithFc.contains("RemoveNotification")
            && xmlWithFc.contains("ActionInvoked")
            && xmlWithFc.contains(DbusCodec.IFACE_PROPS)
            && xmlWithFc.contains(DbusCodec.IFACE_PEER)
            && xmlWithFc.contains(DbusCodec.IFACE_INTROSPECT)
            && xmlWithFc.contains("<node name=\"request\"/>"),
            "desktop XML with FileChooser contains all expected interfaces and request node");
        check(!xmlNoFc.contains(DbusCodec.IFACE_FILE_CHOOSER)
            && !xmlNoFc.contains("SaveFile")
            && !xmlNoFc.contains("<method name=\"OpenFile\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/>")
            && xmlNoFc.contains(DbusCodec.IFACE_OPEN_URI)
            && xmlNoFc.contains("<method name=\"OpenFile\"><arg type=\"s\" direction=\"in\"/><arg type=\"h\" direction=\"in\"/>")
            && xmlNoFc.contains(DbusCodec.IFACE_SETTINGS)
            && xmlNoFc.contains(DbusCodec.IFACE_NOTIFICATION)
            && xmlNoFc.contains(DbusCodec.IFACE_PROPS)
            && xmlNoFc.contains(DbusCodec.IFACE_PEER)
            && xmlNoFc.contains(DbusCodec.IFACE_INTROSPECT)
            && xmlNoFc.contains("<node name=\"request\"/>"),
            "desktop XML without FileChooser omits FileChooser while preserving OpenURI.OpenFile and other interfaces");
        check(xmlNoFc.startsWith("<!DOCTYPE node ") && xmlNoFc.endsWith("</node>"),
            "desktop XML without FileChooser remains well-formed");

        String xmlFdoParent = DbusCodec.introspectXml("/org/freedesktop");
        check(xmlFdoParent.contains("<node name=\"portal\"/>")
            && xmlFdoParent.contains("<node name=\"Notifications\"/>"),
            "/org/freedesktop advertises both portal and Notifications child nodes");
        String xmlFdoNotif = DbusCodec.introspectXml(DbusCodec.NOTIFICATIONS_PATH);
        check(xmlFdoNotif.startsWith("<!DOCTYPE node ") && xmlFdoNotif.endsWith("</node>")
            && xmlFdoNotif.contains(DbusCodec.IFACE_FDO_NOTIFICATIONS)
            && xmlFdoNotif.contains(DbusCodec.IFACE_PEER)
            && xmlFdoNotif.contains(DbusCodec.IFACE_INTROSPECT)
            && xmlFdoNotif.contains("GetCapabilities")
            && xmlFdoNotif.contains("GetServerInformation")
            && xmlFdoNotif.contains("Notify")
            && xmlFdoNotif.contains("CloseNotification")
            && xmlFdoNotif.contains("NotificationClosed")
            && xmlFdoNotif.contains("ActionInvoked"),
            "/org/freedesktop/Notifications XML advertises full FDO Notifications interface");

        String[] nonDesktopPaths = {
            "/", "/org", "/org/freedesktop", "/org/freedesktop/portal",
            DbusCodec.NOTIFICATIONS_PATH,
            "/org/freedesktop/portal/desktop/request",
            "/org/freedesktop/portal/desktop/request/1_2/tok",
            "/unknown/path", null
        };
        for (String p : nonDesktopPaths) {
            String a = DbusCodec.introspectXml(p, true);
            String b = DbusCodec.introspectXml(p, false);
            String c = DbusCodec.introspectXml(p);
            check(a.equals(b) && a.equals(c), "non-desktop path identical regardless of includeFileChooser: " + p);
        }

        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_FILE_CHOOSER, true) == 3, "FileChooser v3 when exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_FILE_CHOOSER, false) == -1, "FileChooser hidden -> -1");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_OPEN_URI, true) == 1, "OpenURI v1 when exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_OPEN_URI, false) == 1, "OpenURI v1 when hidden");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_SETTINGS, true) == 2, "Settings v2 when exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_SETTINGS, false) == 2, "Settings v2 when hidden");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_NOTIFICATION, true) == 1, "Notification v1 when exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_NOTIFICATION, false) == 1, "Notification v1 when hidden");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_PEER, true) == 0, "Peer v0 exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_PEER, false) == 0, "Peer v0 hidden");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_INTROSPECT, true) == 0, "Introspectable v0 exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_INTROSPECT, false) == 0, "Introspectable v0 hidden");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_PROPS, true) == 0, "Properties v0 exposed");
        check(DbusCodec.portalInterfaceVersion(DbusCodec.IFACE_PROPS, false) == 0, "Properties v0 hidden");
        check(DbusCodec.portalInterfaceVersion("org.freedesktop.portal.Unknown", true) == -1, "unknown iface exposed -> -1");
        check(DbusCodec.portalInterfaceVersion("org.freedesktop.portal.Unknown", false) == -1, "unknown iface hidden -> -1");
        check(DbusCodec.portalInterfaceVersion(null, true) == -1, "null iface -> -1");

        /* 8. UNIX_FDS header field (code 9) and 'h' FD index argument decoding */
        DbusCodec.Writer openFileBody = new DbusCodec.Writer();
        openFileBody.writeString(""); // parent_window
        openFileBody.writeUint32(0);  // fd index 0 ('h')
        int[] ofOpts = openFileBody.beginArray(8);
        openFileBody.align(8); openFileBody.writeString("handle_token"); openFileBody.writeSignature("s"); openFileBody.writeString("tok_fd");
        openFileBody.align(8); openFileBody.writeString("ask"); openFileBody.writeSignature("b"); openFileBody.writeBool(true);
        openFileBody.endArray(ofOpts);
        byte[] ofFrame = buildMessageWithUnixFds(
            11, DbusCodec.IFACE_OPEN_URI, "OpenFile", "sha{sv}", openFileBody.toByteArray(), 1);

        DbusCodec.Message ofMsg = DbusCodec.readMessage(new MockFdInputStream(ofFrame, 42));
        check(ofMsg != null && ofMsg.unixFds == 1 && ofMsg.fds.length == 1 && ofMsg.fds[0] == 42,
            "UNIX_FDS=1 attached fd 42");
        DbusCodec.Reader ofr = ofMsg.bodyReader();
        check("".equals(ofr.readString()), "OpenFile parent_window");
        int fdIdx = ofr.readUnixFd();
        check(fdIdx == 0 && ofMsg.fdAt(fdIdx) == 42, "OpenFile 'h' index -> fd 42");
        Map<String, DbusCodec.Variant> ofMap = ofr.readVarDict();
        check("tok_fd".equals(ofMap.get("handle_token").value) && Boolean.TRUE.equals(ofMap.get("ask").value),
            "OpenFile options parsed after 'h'");
        checkThrows(() -> ofMsg.fdAt(-1), "negative fd index rejected");
        checkThrows(() -> ofMsg.fdAt(1), "out-of-bounds fd index rejected");

        /* Multiple FDs + consecutive messages pull FDs in strict FIFO order */
        DbusCodec.Writer twoFdBody = new DbusCodec.Writer();
        twoFdBody.writeUint32(1); // second FD first
        twoFdBody.writeUint32(0); // first FD second
        byte[] f1 = buildMessageWithUnixFds(12, DbusCodec.IFACE_OPEN_URI, "OpenFile", "hh", twoFdBody.toByteArray(), 2);
        byte[] f2 = buildMessageWithUnixFds(13, DbusCodec.IFACE_OPEN_URI, "OpenFile", "sha{sv}", openFileBody.toByteArray(), 1);
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        combined.write(f1);
        combined.write(f2);
        MockFdInputStream multiIn = new MockFdInputStream(combined.toByteArray(), 10, 20, 30);
        DbusCodec.Message m1 = DbusCodec.readMessage(multiIn);
        DbusCodec.Message m2 = DbusCodec.readMessage(multiIn);
        check(m1 != null && Arrays.equals(m1.fds, new int[]{ 10, 20 }), "msg1 got [10, 20]");
        DbusCodec.Reader r1 = m1.bodyReader();
        check(m1.fdAt(r1.readUnixFd()) == 20 && m1.fdAt(r1.readUnixFd()) == 10, "msg1 'h' indices resolved");
        check(m2 != null && Arrays.equals(m2.fds, new int[]{ 30 }), "msg2 got [30]");

        /* UNIX_FDS=0 works on plain InputStream; UNIX_FDS>0 requires FdSource with enough FDs */
        byte[] zeroFdFrame = buildMessageWithUnixFds(14, DbusCodec.IFACE_OPEN_URI, "OpenURI", "", new byte[0], 0);
        DbusCodec.Message zm = DbusCodec.readMessage(new ByteArrayInputStream(zeroFdFrame));
        check(zm != null && zm.unixFds == 0 && zm.fds.length == 0, "UNIX_FDS=0 on plain stream");
        checkThrows(() -> DbusCodec.readMessage(new ByteArrayInputStream(ofFrame)),
            "UNIX_FDS>0 without FdSource rejected");
        checkThrows(() -> DbusCodec.readMessage(new MockFdInputStream(ofFrame)),
            "UNIX_FDS>0 with missing FDs rejected");
        byte[] tooManyFds = buildMessageWithUnixFds(15, DbusCodec.IFACE_OPEN_URI, "OpenFile", "", new byte[0],
            DbusCodec.MAX_UNIX_FDS + 1);
        checkThrows(() -> DbusCodec.readMessage(new MockFdInputStream(tooManyFds)),
            "UNIX_FDS above MAX_UNIX_FDS rejected");
        byte[] negFds = buildMessageWithUnixFds(16, DbusCodec.IFACE_OPEN_URI, "OpenFile", "", new byte[0], -1);
        checkThrows(() -> DbusCodec.readMessage(new MockFdInputStream(negFds)),
            "negative/huge uint32 UNIX_FDS rejected");

        /* Wrong header field 9 signature ('s' instead of 'u') rejected */
        DbusCodec.Writer badHdr = new DbusCodec.Writer(64);
        badHdr.writeByte('l'); badHdr.writeByte(DbusCodec.TYPE_METHOD_CALL); badHdr.writeByte(0); badHdr.writeByte(1);
        badHdr.writeUint32(0); badHdr.writeUint32(17);
        int[] bhArr = badHdr.beginArray(8);
        badHdr.writeHeaderField(DbusCodec.HDR_UNIX_FDS, "s", "1");
        badHdr.endArray(bhArr);
        badHdr.align(8);
        checkThrows(() -> DbusCodec.readMessage(new MockFdInputStream(badHdr.toByteArray(), 99)),
            "non-uint32 UNIX_FDS header rejected");

        /* 9. Portal Settings (ReadAll, Read, ReadOne, SettingChanged & alignment) */
        check(DbusCodec.normalizeColorScheme(0) == 0
            && DbusCodec.normalizeColorScheme(1) == 1
            && DbusCodec.normalizeColorScheme(2) == 2
            && DbusCodec.normalizeColorScheme(-1) == 0
            && DbusCodec.normalizeColorScheme(99) == 0,
            "normalizeColorScheme clamps unknown values to 0");
        check("default".equals(DbusCodec.gnomeColorScheme(0))
            && "prefer-dark".equals(DbusCodec.gnomeColorScheme(1))
            && "prefer-light".equals(DbusCodec.gnomeColorScheme(2))
            && "default".equals(DbusCodec.gnomeColorScheme(42)),
            "gnomeColorScheme mapping");

        /* Double/bool/string variant alignment round-trip (single & double-wrapped) */
        DbusCodec.Writer dw = new DbusCodec.Writer();
        dw.writeVariantDouble(1.25);
        byte[] dSingle = dw.toByteArray();
        check(dSingle.length == 16, "single-wrapped double variant padded to 8-byte alignment: " + dSingle.length);
        DbusCodec.Variant dSingleV = new DbusCodec.Reader(dSingle, false).readVariant(1);
        check("d".equals(dSingleV.sig) && Double.valueOf(1.25).equals(dSingleV.value), "single double variant value");

        DbusCodec.Writer ddw = new DbusCodec.Writer();
        ddw.writeDoubleWrappedVariant(new DbusCodec.Variant("d", 1.0));
        byte[] dDouble = ddw.toByteArray();
        check(dDouble.length == 16, "double-wrapped double variant padded to 8-byte alignment: " + dDouble.length);
        DbusCodec.Variant dOuter = new DbusCodec.Reader(dDouble, false).readVariant(1);
        check("v".equals(dOuter.sig) && dOuter.value instanceof DbusCodec.Variant, "double-wrapped outer v");
        DbusCodec.Variant dInner = (DbusCodec.Variant) dOuter.value;
        check("d".equals(dInner.sig) && Double.valueOf(1.0).equals(dInner.value), "double-wrapped inner double");

        /* Full ReadAll / ReadOne / Read consistency across dark+24h+animOn, light+12h+animOff, and unknown-clock */
        DbusCodec.PortalSettings dark24 = new DbusCodec.PortalSettings(
            DbusCodec.COLOR_SCHEME_PREFER_DARK, Boolean.TRUE, true);
        DbusCodec.PortalSettings light12NoAnim = new DbusCodec.PortalSettings(
            DbusCodec.COLOR_SCHEME_PREFER_LIGHT, Boolean.FALSE, false);
        DbusCodec.PortalSettings unknownClock = new DbusCodec.PortalSettings(
            DbusCodec.COLOR_SCHEME_NO_PREFERENCE, null, true);

        for (DbusCodec.PortalSettings ps : new DbusCodec.PortalSettings[]{ dark24, light12NoAnim, unknownClock, null }) {
            byte[] allBody = DbusCodec.encodeSettingsReadAll(ps, Collections.emptyList());
            byte[] allFrame = DbusCodec.buildMessage(
                DbusCodec.TYPE_METHOD_RETURN, 0, 100, null, null, null, null, 1, ":1.5", "a{sa{sv}}", allBody);
            DbusCodec.Message allMsg = DbusCodec.readMessage(new ByteArrayInputStream(allFrame));
            check(allMsg != null && "a{sa{sv}}".equals(allMsg.signature), "ReadAll reply frame valid");
            @SuppressWarnings("unchecked")
            Map<Object, Object> decodedNs = (Map<Object, Object>) allMsg.bodyReader().readValue("a{sa{sv}}", 1);
            check(decodedNs.size() == 3
                && decodedNs.containsKey(DbusCodec.NS_APPEARANCE)
                && decodedNs.containsKey(DbusCodec.NS_GNOME_INTERFACE)
                && decodedNs.containsKey(DbusCodec.NS_GNOME_A11Y_INTERFACE),
                "ReadAll returns all 3 namespaces");

            /* Every single key in ReadAll must match ReadOne (v) and Read (v(v)) identically */
            for (Map.Entry<Object, Object> nsEntry : decodedNs.entrySet()) {
                String ns = (String) nsEntry.getKey();
                @SuppressWarnings("unchecked")
                Map<Object, Object> kvs = (Map<Object, Object>) nsEntry.getValue();
                for (Map.Entry<Object, Object> kv : kvs.entrySet()) {
                    String k = (String) kv.getKey();
                    DbusCodec.Variant fromAll = (DbusCodec.Variant) kv.getValue();

                    byte[] oneBody = DbusCodec.encodeSettingsValue(ps, ns, k, false);
                    check(oneBody != null, "ReadOne present for " + ns + "/" + k);
                    DbusCodec.Variant fromOne = new DbusCodec.Reader(oneBody, false).readVariant(1);
                    check(fromAll.sig.equals(fromOne.sig) && fromAll.value.equals(fromOne.value),
                        "ReadOne matches ReadAll for " + ns + "/" + k);

                    byte[] readBody = DbusCodec.encodeSettingsValue(ps, ns, k, true);
                    check(readBody != null, "Read present for " + ns + "/" + k);
                    DbusCodec.Variant readOuter = new DbusCodec.Reader(readBody, false).readVariant(1);
                    check("v".equals(readOuter.sig) && readOuter.value instanceof DbusCodec.Variant,
                        "Read double-wraps variant for " + ns + "/" + k);
                    DbusCodec.Variant readInner = (DbusCodec.Variant) readOuter.value;
                    check(fromAll.sig.equals(readInner.sig) && fromAll.value.equals(readInner.value),
                        "Read inner matches ReadAll for " + ns + "/" + k);
                }
            }
        }

        /* Verify exact expected values for dark24 and light12NoAnim */
        check(Integer.valueOf(1).equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_APPEARANCE, DbusCodec.KEY_COLOR_SCHEME).value),
            "dark24 appearance/color-scheme == 1u");
        check(Integer.valueOf(0).equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_APPEARANCE, DbusCodec.KEY_CONTRAST).value),
            "dark24 appearance/contrast == 0u");
        check(Integer.valueOf(0).equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_APPEARANCE, DbusCodec.KEY_REDUCED_MOTION).value),
            "dark24 appearance/reduced-motion == 0u");
        check("prefer-dark".equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_COLOR_SCHEME).value),
            "dark24 gnome/color-scheme == prefer-dark");
        check("24h".equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_CLOCK_FORMAT).value),
            "dark24 gnome/clock-format == 24h");
        check(Boolean.TRUE.equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_ENABLE_ANIMATIONS).value),
            "dark24 gnome/enable-animations == true");
        check(Double.valueOf(1.0).equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_TEXT_SCALING_FACTOR).value),
            "dark24 gnome/text-scaling-factor == 1.0");
        check(Boolean.FALSE.equals(DbusCodec.lookupPortalSetting(dark24, DbusCodec.NS_GNOME_A11Y_INTERFACE, DbusCodec.KEY_HIGH_CONTRAST).value),
            "dark24 a11y/high-contrast == false");

        check(Integer.valueOf(2).equals(DbusCodec.lookupPortalSetting(light12NoAnim, DbusCodec.NS_APPEARANCE, DbusCodec.KEY_COLOR_SCHEME).value),
            "light12NoAnim appearance/color-scheme == 2u");
        check(Integer.valueOf(1).equals(DbusCodec.lookupPortalSetting(light12NoAnim, DbusCodec.NS_APPEARANCE, DbusCodec.KEY_REDUCED_MOTION).value),
            "light12NoAnim appearance/reduced-motion == 1u");
        check("prefer-light".equals(DbusCodec.lookupPortalSetting(light12NoAnim, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_COLOR_SCHEME).value),
            "light12NoAnim gnome/color-scheme == prefer-light");
        check("12h".equals(DbusCodec.lookupPortalSetting(light12NoAnim, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_CLOCK_FORMAT).value),
            "light12NoAnim gnome/clock-format == 12h");
        check(Boolean.FALSE.equals(DbusCodec.lookupPortalSetting(light12NoAnim, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_ENABLE_ANIMATIONS).value),
            "light12NoAnim gnome/enable-animations == false");

        /* Unknown clock format omits clock-format rather than fabricating a guess */
        check(DbusCodec.encodeSettingsValue(unknownClock, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_CLOCK_FORMAT, false) == null
            && DbusCodec.encodeSettingsValue(unknownClock, DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_CLOCK_FORMAT, true) == null,
            "unknown clock format returns null (NotFound)");

        /* Intentionally unsupported/unsafe keys MUST remain NotFound */
        String[][] omittedKeys = {
            { DbusCodec.NS_APPEARANCE, "accent-color" },
            { DbusCodec.NS_GNOME_INTERFACE, "font-name" },
            { DbusCodec.NS_GNOME_INTERFACE, "document-font-name" },
            { DbusCodec.NS_GNOME_INTERFACE, "monospace-font-name" },
            { DbusCodec.NS_GNOME_INTERFACE, "gtk-theme" },
            { DbusCodec.NS_GNOME_INTERFACE, "icon-theme" },
            { DbusCodec.NS_GNOME_INTERFACE, "cursor-theme" },
            { DbusCodec.NS_GNOME_INTERFACE, "cursor-size" },
            { DbusCodec.NS_GNOME_INTERFACE, "gtk-enable-primary-paste" },
            { DbusCodec.NS_GNOME_INTERFACE, "overlay-scrolling" },
            { "org.kde.kdeglobals.General", "ColorScheme" },
            { null, DbusCodec.KEY_COLOR_SCHEME },
            { DbusCodec.NS_APPEARANCE, null }
        };
        for (String[] pair : omittedKeys) {
            check(DbusCodec.encodeSettingsValue(dark24, pair[0], pair[1], false) == null
                && DbusCodec.encodeSettingsValue(dark24, pair[0], pair[1], true) == null,
                "omitted setting stays NotFound: " + pair[0] + "/" + pair[1]);
        }

        /* ReadAll namespace pattern filtering */
        @SuppressWarnings("unchecked")
        Map<Object, Object> onlyAppearance = (Map<Object, Object>) new DbusCodec.Reader(
            DbusCodec.encodeSettingsReadAll(dark24, Collections.singletonList("org.freedesktop.*")), false)
            .readValue("a{sa{sv}}", 1);
        check(onlyAppearance.size() == 1 && onlyAppearance.containsKey(DbusCodec.NS_APPEARANCE),
            "ReadAll org.freedesktop.* returns only appearance");

        @SuppressWarnings("unchecked")
        Map<Object, Object> onlyGnome = (Map<Object, Object>) new DbusCodec.Reader(
            DbusCodec.encodeSettingsReadAll(dark24, Collections.singletonList("org.gnome.desktop.*")), false)
            .readValue("a{sa{sv}}", 1);
        check(onlyGnome.size() == 2
            && onlyGnome.containsKey(DbusCodec.NS_GNOME_INTERFACE)
            && onlyGnome.containsKey(DbusCodec.NS_GNOME_A11Y_INTERFACE),
            "ReadAll org.gnome.desktop.* returns both gnome namespaces");

        @SuppressWarnings("unchecked")
        Map<Object, Object> noneMatched = (Map<Object, Object>) new DbusCodec.Reader(
            DbusCodec.encodeSettingsReadAll(dark24, Collections.singletonList("org.kde.*")), false)
            .readValue("a{sa{sv}}", 1);
        check(noneMatched.isEmpty(), "ReadAll unmatched namespace returns empty dict");

        /* SettingChanged signal encoding with generic writeVariant (both u and s) */
        DbusCodec.Writer sigW = new DbusCodec.Writer();
        sigW.writeString(DbusCodec.NS_GNOME_INTERFACE);
        sigW.writeString(DbusCodec.KEY_COLOR_SCHEME);
        sigW.writeVariant(new DbusCodec.Variant("s", DbusCodec.gnomeColorScheme(1)));
        byte[] sigFrame = DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, 101,
            DbusCodec.PORTAL_PATH, DbusCodec.IFACE_SETTINGS, "SettingChanged",
            null, 0, null, "ssv", sigW.toByteArray());
        DbusCodec.Message sigMsg = DbusCodec.readMessage(new ByteArrayInputStream(sigFrame));
        check(sigMsg != null && sigMsg.type == DbusCodec.TYPE_SIGNAL && "SettingChanged".equals(sigMsg.member),
            "SettingChanged signal header");
        DbusCodec.Reader sigR = sigMsg.bodyReader();
        check(DbusCodec.NS_GNOME_INTERFACE.equals(sigR.readString())
            && DbusCodec.KEY_COLOR_SCHEME.equals(sigR.readString()),
            "SettingChanged ns/key");
        DbusCodec.Variant sigVal = sigR.readVariant(1);
        check("s".equals(sigVal.sig) && "prefer-dark".equals(sigVal.value),
            "SettingChanged string variant value");

        /* 10. Desktop Notifications & Portal Notification wire round-trips (ActionInvoked ssav, extended variants, Notify, AddNotification) */
        /* 10a. ActionInvoked(ssav) with empty av */
        DbusCodec.Writer aiEmptyW = new DbusCodec.Writer();
        aiEmptyW.writeString("notif-1");
        aiEmptyW.writeString("app.open");
        aiEmptyW.writeVariantArray(Collections.emptyList());
        byte[] aiEmptyFrame = DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, 200,
            DbusCodec.PORTAL_PATH, DbusCodec.IFACE_NOTIFICATION, "ActionInvoked",
            null, 0, ":1.77", "ssav", aiEmptyW.toByteArray());
        DbusCodec.Message aiEmptyMsg = DbusCodec.readMessage(new ByteArrayInputStream(aiEmptyFrame));
        check(aiEmptyMsg != null && aiEmptyMsg.type == DbusCodec.TYPE_SIGNAL
            && DbusCodec.IFACE_NOTIFICATION.equals(aiEmptyMsg.iface)
            && "ActionInvoked".equals(aiEmptyMsg.member)
            && ":1.77".equals(aiEmptyMsg.destination)
            && "ssav".equals(aiEmptyMsg.signature), "ActionInvoked empty av header");
        DbusCodec.Reader aiEmptyR = aiEmptyMsg.bodyReader();
        check("notif-1".equals(aiEmptyR.readString()) && "app.open".equals(aiEmptyR.readString()), "ActionInvoked empty id/action");
        @SuppressWarnings("unchecked")
        List<Object> aiEmptyParams = (List<Object>) aiEmptyR.readValue("av", 1);
        check(aiEmptyParams.isEmpty(), "ActionInvoked empty av decoded as empty list");

        /* 10b. ActionInvoked(ssav) with 1-element av across y, i, u, x, t, s, as, av, and struct variants */
        DbusCodec.Variant[] targetVariants = {
            new DbusCodec.Variant("y", (byte) 2),
            new DbusCodec.Variant("i", -42),
            new DbusCodec.Variant("u", 99),
            new DbusCodec.Variant("x", -0x1122334455667788L),
            new DbusCodec.Variant("t", 0x0102030405060708L),
            new DbusCodec.Variant("s", "chat-room-9"),
            new DbusCodec.Variant("as", Arrays.asList("alpha", "beta")),
            new DbusCodec.Variant("av", Arrays.asList(
                new DbusCodec.Variant("s", "nested"),
                new DbusCodec.Variant("i", 7))),
            new DbusCodec.Variant("(su)", new Object[]{ "tuple", 123 }),
        };
        for (int idx = 0; idx < targetVariants.length; idx++) {
            DbusCodec.Variant tv = targetVariants[idx];
            DbusCodec.Writer aiW = new DbusCodec.Writer();
            aiW.writeString("id-" + idx);
            aiW.writeString("act-" + idx);
            aiW.writeVariantArray(Collections.singletonList(tv));
            byte[] aiFrame = DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, 201 + idx,
                DbusCodec.PORTAL_PATH, DbusCodec.IFACE_NOTIFICATION, "ActionInvoked",
                null, 0, ":1.88", "ssav", aiW.toByteArray());
            DbusCodec.Message aiMsg = DbusCodec.readMessage(new ByteArrayInputStream(aiFrame));
            check(aiMsg != null && "ssav".equals(aiMsg.signature), "ActionInvoked frame " + tv.sig);
            DbusCodec.Reader aiR = aiMsg.bodyReader();
            check(("id-" + idx).equals(aiR.readString()) && ("act-" + idx).equals(aiR.readString()),
                "ActionInvoked strings " + tv.sig);
            @SuppressWarnings("unchecked")
            List<Object> params = (List<Object>) aiR.readValue("av", 1);
            check(params.size() == 1 && params.get(0) instanceof DbusCodec.Variant,
                "ActionInvoked 1-elem av " + tv.sig);
            DbusCodec.Variant decoded = (DbusCodec.Variant) params.get(0);
            check(tv.sig.equals(decoded.sig), "ActionInvoked variant sig " + tv.sig);
            if ("av".equals(tv.sig)) {
                @SuppressWarnings("unchecked")
                List<Object> innerList = (List<Object>) decoded.value;
                check(innerList.size() == 2
                    && "nested".equals(((DbusCodec.Variant) innerList.get(0)).value)
                    && Integer.valueOf(7).equals(((DbusCodec.Variant) innerList.get(1)).value),
                    "ActionInvoked nested av value");
            } else if ("(su)".equals(tv.sig)) {
                Object[] tup = (Object[]) decoded.value;
                check(tup.length == 2 && "tuple".equals(tup[0]) && Integer.valueOf(123).equals(tup[1]),
                    "ActionInvoked struct tuple value");
            } else {
                check(tv.value.equals(decoded.value), "ActionInvoked value " + tv.sig);
            }
        }

        /* 10c. FDO Notify(susssasa{sv}i) with populated hints & empty hints alignment before expire_timeout */
        DbusCodec.Writer fdoW = new DbusCodec.Writer();
        fdoW.writeString("Firefox");
        fdoW.writeUint32(5);
        fdoW.writeString("firefox");
        fdoW.writeString("Download complete");
        fdoW.writeString("<b>archive.tar.gz</b> &amp; ready");
        fdoW.writeStringArray(Arrays.asList("default", "Open", "show", "Show folder"));
        int[] fdoHints = fdoW.beginArray(8);
        fdoW.align(8); fdoW.writeString("urgency"); fdoW.writeVariantByte(2);
        fdoW.align(8); fdoW.writeString("transient"); fdoW.writeVariantBool(true);
        fdoW.align(8); fdoW.writeString("resident"); fdoW.writeVariantBool(false);
        fdoW.align(8); fdoW.writeString("desktop-entry"); fdoW.writeVariantString("firefox");
        fdoW.align(8); fdoW.writeString("category"); fdoW.writeVariantString("transfer.complete");
        fdoW.endArray(fdoHints);
        fdoW.writeInt32(-1);
        byte[] fdoFrame = DbusCodec.buildMessage(DbusCodec.TYPE_METHOD_CALL, 0, 220,
            DbusCodec.NOTIFICATIONS_PATH, DbusCodec.IFACE_FDO_NOTIFICATIONS, "Notify",
            null, 0, DbusCodec.NOTIFICATIONS_BUS_NAME, "susssasa{sv}i", fdoW.toByteArray());
        DbusCodec.Message fdoMsg = DbusCodec.readMessage(new ByteArrayInputStream(fdoFrame));
        check(fdoMsg != null && DbusCodec.NOTIFICATIONS_PATH.equals(fdoMsg.path), "FDO Notify frame");
        DbusCodec.Reader fdoR = fdoMsg.bodyReader();
        check("Firefox".equals(fdoR.readString())
            && fdoR.readUint32() == 5
            && "firefox".equals(fdoR.readString())
            && "Download complete".equals(fdoR.readString())
            && "<b>archive.tar.gz</b> &amp; ready".equals(fdoR.readString()), "FDO Notify fields");
        check(fdoR.readStringArray().size() == 4, "FDO Notify actions");
        Map<String, DbusCodec.Variant> fdoH = fdoR.readVarDict();
        check(Byte.valueOf((byte) 2).equals(fdoH.get("urgency").value)
            && Boolean.TRUE.equals(fdoH.get("transient").value)
            && "firefox".equals(fdoH.get("desktop-entry").value), "FDO Notify hints");
        check(fdoR.readUint32() == -1, "FDO Notify expire_timeout -1");

        /* Empty hints dict followed by expire_timeout=5000 */
        DbusCodec.Writer fdoEmptyW = new DbusCodec.Writer();
        fdoEmptyW.writeString("notify-send");
        fdoEmptyW.writeUint32(0);
        fdoEmptyW.writeString("");
        fdoEmptyW.writeString("Hi");
        fdoEmptyW.writeString("");
        fdoEmptyW.writeStringArray(Collections.emptyList());
        int[] emptyHints = fdoEmptyW.beginArray(8);
        fdoEmptyW.endArray(emptyHints);
        fdoEmptyW.writeInt32(5000);
        DbusCodec.Reader fdoEmptyR = new DbusCodec.Reader(fdoEmptyW.toByteArray(), false);
        fdoEmptyR.readString(); fdoEmptyR.readUint32(); fdoEmptyR.readString(); fdoEmptyR.readString(); fdoEmptyR.readString();
        check(fdoEmptyR.readStringArray().isEmpty() && fdoEmptyR.readVarDict().isEmpty()
            && fdoEmptyR.readUint32() == 5000, "FDO Notify empty hints + expire_timeout alignment");

        /* 10d. Portal AddNotification(sa{sv}) with buttons aa{sv} */
        DbusCodec.Writer paW = new DbusCodec.Writer();
        paW.writeString("msg-7");
        int[] paDict = paW.beginArray(8);
        paW.align(8); paW.writeString("title"); paW.writeVariantString("New Message");
        paW.align(8); paW.writeString("body"); paW.writeVariantString("Hello there");
        paW.align(8); paW.writeString("priority"); paW.writeVariantString("urgent");
        paW.align(8); paW.writeString("default-action"); paW.writeVariantString("app.open");
        paW.align(8); paW.writeString("default-action-target"); paW.writeVariantInt32(77);
        paW.align(8); paW.writeString("buttons"); paW.writeSignature("aa{sv}");
        int[] btnsArr = paW.beginArray(4);
        int[] btn0 = paW.beginArray(8);
        paW.align(8); paW.writeString("label"); paW.writeVariantString("Reply");
        paW.align(8); paW.writeString("action"); paW.writeVariantString("app.reply");
        paW.align(8); paW.writeString("target"); paW.writeVariantString("thread-7");
        paW.endArray(btn0);
        paW.endArray(btnsArr);
        paW.endArray(paDict);
        DbusCodec.Reader paR = new DbusCodec.Reader(paW.toByteArray(), false);
        check("msg-7".equals(paR.readString()), "AddNotification id");
        Map<String, DbusCodec.Variant> paMap = paR.readVarDict();
        check("New Message".equals(paMap.get("title").value)
            && Integer.valueOf(77).equals(paMap.get("default-action-target").value)
            && "aa{sv}".equals(paMap.get("buttons").sig), "AddNotification dict fields");

        System.out.println("DBUS_CODEC_TESTS_OK");
    }
}
