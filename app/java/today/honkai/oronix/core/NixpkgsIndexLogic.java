package today.honkai.oronix.core;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The nixpkgs index channel: one root per indexed nixpkgs revision, listing every attribute with its
 * package name, version, description and store path. A client that locks that revision installs by
 * store path and searches the index without evaluating nixpkgs.
 */
public final class NixpkgsIndexLogic {
    public static final String NIXPKGS_JSON = "nixpkgs.json";
    /** Gzip-compressed, so the store paths it lists are no references of the root. */
    public static final String INDEX_TSV_GZ = "index.tsv.gz";
    public static final long MAX_INDEX_BYTES = 64L * 1024L * 1024L;
    /** Pointer of the newest indexed revision of the followed branch. */
    public static final String LATEST = "latest";

    private NixpkgsIndexLogic() {}

    /** Pointer file of {@code revOrLatest} on {@code system}. */
    public static String pointerFile(String system, String revOrLatest) {
        return system + "/" + revOrLatest;
    }

    /** The nixpkgs revision a root indexes; {@code narHash} is the hash of its GitHub source tree. */
    public static final class Meta {
        public final String rev;
        public final String narHash;
        public final String glibc;

        Meta(String rev, String narHash, String glibc) {
            this.rev = rev;
            this.narHash = narHash;
            this.glibc = glibc;
        }
    }

    public static Meta parseNixpkgsJson(String json) throws IOException {
        if (json == null || json.isEmpty()) throw new IOException("Empty nixpkgs.json");
        JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        String rev = "", narHash = "", glibc = "";
        js.expect('{');
        boolean first = true;
        while (!js.tryConsume('}')) {
            if (!first) js.expect(',');
            first = false;
            String key = js.readString();
            js.expect(':');
            if ("rev".equals(key)) rev = js.readString();
            else if ("narHash".equals(key)) narHash = js.readString();
            else if ("glibc".equals(key)) glibc = js.readString();
            else js.skipValue(0);
        }
        if (!NixStoreLogic.isValidRev(rev)) throw new IOException("Invalid nixpkgs rev in index root");
        if (!NixStoreLogic.isValidNarHash(narHash)) throw new IOException("Invalid nixpkgs narHash in index root");
        return new Meta(rev, narHash, glibc);
    }

    /** Copies the index into the search index format of {@link NixStoreLogic#searchIndex}; returns the row count. */
    public static int writeSearchIndex(InputStream index, OutputStream out) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(index, StandardCharsets.UTF_8), 65536);
        BufferedOutputStream bos = new BufferedOutputStream(out, 65536);
        int rows = 0;
        String line;
        while ((line = br.readLine()) != null) {
            String[] f = line.split("\t", -1);
            if (f.length != 5 || f[0].isEmpty()) continue;
            bos.write((f[0] + '\t' + f[1] + '\t' + f[2] + "\t0\t" + f[3] + '\n').getBytes(StandardCharsets.UTF_8));
            rows++;
        }
        bos.flush();
        return rows;
    }

    /** The packages of {@code attrs} that the index lists. */
    public static Map<String, ChannelLogic.Package> lookup(InputStream index, Set<String> attrs) throws IOException {
        Map<String, ChannelLogic.Package> out = new HashMap<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(index, StandardCharsets.UTF_8), 65536);
        String line;
        while (out.size() < attrs.size() && (line = br.readLine()) != null) {
            int tab = line.indexOf('\t');
            if (tab <= 0 || !attrs.contains(line.substring(0, tab))) continue;
            String[] f = line.split("\t", -1);
            if (f.length != 5 || !NixCommonLogic.isValidStorePath(f[4])) continue;
            out.put(f[0], new ChannelLogic.Package(f[0], f[4], "", f[2]));
        }
        return out;
    }
}
