package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;

public final class NixpkgsIndexLogicTest {
    private static final String REV = "08188e72276848880a783b2a36619fe3766f3173";
    private static final String HASH = "sha256-RyqXT19cGiIB62mtaHsO+FqelbvC+LbF0q211xQyCxY=";
    private static final String FIREFOX = "/nix/store/2yi7mb76lsx27r5vgwcpwcf6mnfk01vb-firefox-162.0.2";
    private static final String NUMPY = "/nix/store/bcygjs2s5r1pjyfgimfcj0qglrsmd6dz-python3.14-numpy-2.5.5";
    private static final String INDEX =
        "firefox\tfirefox\t162.0.2\tWeb browser built from Firefox source tree\t" + FIREFOX + "\n"
        + "hello\thello\t2.12\tbroken path\tnot-a-store-path\n"
        + "python314Packages.numpy\tpython3.14-numpy\t2.5.5\tScientific tools for Python\t" + NUMPY + "\n";
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkRejected(String json, String msg) {
        try {
            NixpkgsIndexLogic.parseNixpkgsJson(json);
        } catch (IOException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IOException): " + msg);
    }

    private static InputStream index() {
        return new ByteArrayInputStream(INDEX.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws IOException {
        check("aarch64-linux/latest".equals(NixpkgsIndexLogic.pointerFile("aarch64-linux", NixpkgsIndexLogic.LATEST)),
            "latest pointer file");
        check(("aarch64-linux/" + REV).equals(NixpkgsIndexLogic.pointerFile("aarch64-linux", REV)), "per-revision pointer");

        NixpkgsIndexLogic.Meta meta = NixpkgsIndexLogic.parseNixpkgsJson(
            "{\"branch\":\"nixos-unstable\",\"glibc\":\"2.44\",\"narHash\":\"" + HASH + "\",\"rev\":\"" + REV + "\"}");
        check(REV.equals(meta.rev) && HASH.equals(meta.narHash) && "2.44".equals(meta.glibc), "nixpkgs.json read");
        checkRejected("{\"narHash\":\"" + HASH + "\",\"rev\":\"main\"}", "rev must be a commit");
        checkRejected("{\"narHash\":\"md5-x\",\"rev\":\"" + REV + "\"}", "narHash must be valid");

        ByteArrayOutputStream tsv = new ByteArrayOutputStream();
        check(NixpkgsIndexLogic.writeSearchIndex(index(), tsv) == 3, "every row searchable");
        NixStoreLogic.SearchResult found = NixStoreLogic.searchIndex(
            new ByteArrayInputStream(tsv.toByteArray()), "numpy", 10);
        check(found.rows.size() == 1, "search reads the converted index");
        NixStoreLogic.PkgRow row = found.rows.get(0);
        check("python314Packages.numpy".equals(row.attr) && "python3.14-numpy".equals(row.pname)
            && "2.5.5".equals(row.version) && !row.unfree && "Scientific tools for Python".equals(row.description),
            "converted row keeps name, version and description");

        Map<String, ChannelLogic.Package> pkgs = NixpkgsIndexLogic.lookup(index(),
            new HashSet<>(Arrays.asList("firefox", "hello", "vim")));
        check(pkgs.size() == 1, "only listed attributes with valid paths resolve");
        ChannelLogic.Package ff = pkgs.get("firefox");
        check(FIREFOX.equals(ff.out) && "162.0.2".equals(ff.version) && ff.drv.isEmpty(), "firefox by store path");

        System.out.println("NixpkgsIndexLogicTest: " + passed + " checks passed");
    }
}
