package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.StoreCatalogLogic;
import today.honkai.oronix.core.VerifiedFetch;

/** Host-side view of one official channel: its pointer, the root set in its Nix profile, and that root's contents. */
public final class ChannelStore {
    public static final class Channel {
        public final String root;
        public final long seq;
        /** The glibc version the root's packages are built against, or {@code ""} if the root does not say. */
        public final String glibc;
        public final Map<String, String> outputs;
        private final File dir;
        private StoreCatalogLogic.Catalog store;
        private Map<String, List<String>> templatePackages;

        Channel(String root, ChannelLogic.Root meta, Map<String, String> outputs, File dir) {
            this.root = root;
            this.seq = meta.seq;
            this.glibc = meta.glibc;
            this.outputs = Collections.unmodifiableMap(outputs);
            this.dir = dir;
        }

        /** Opens one of the JSON files in the root, such as {@link ChannelLogic#STORE_JSON}. */
        public InputStream open(String name) throws IOException {
            return openRootFile(dir, name);
        }

        public String output(String attr) throws IOException {
            String p = outputs.get(attr);
            if (p == null) throw new IOException("Channel lacks " + attr);
            return p;
        }

        /** The root's {@link ChannelLogic#STORE_JSON}, parsed on first use. */
        public StoreCatalogLogic.Catalog store() throws IOException {
            if (store == null) {
                try (InputStream in = open(ChannelLogic.STORE_JSON)) {
                    store = StoreCatalogLogic.parse(in);
                }
            }
            return store;
        }

        /** Template id → package attributes from the root's {@link ChannelLogic#TEMPLATES_JSON}, parsed on first use. */
        public Map<String, List<String>> templatePackages() throws IOException {
            if (templatePackages == null) {
                try (InputStream in = open(ChannelLogic.TEMPLATES_JSON)) {
                    templatePackages = ChannelLogic.parseTemplatePackages(in);
                }
            }
            return templatePackages;
        }

        /** The package named {@code attr}, or {@code null} when this root does not serve it. */
        public ChannelLogic.Package pkg(String attr) throws IOException {
            return ChannelLogic.resolvePackage(outputs, store(), attr);
        }
    }

    final ChannelLogic.Spec spec;
    private final Context ctx;
    private final File nixDir;
    private final String system;

    ChannelStore(Context ctx, ChannelLogic.Spec spec, File nixDir, String system) {
        this.ctx = ctx.getApplicationContext();
        this.spec = spec;
        this.nixDir = nixDir;
        this.system = system;
    }

    /** The channel currently set in its profile, or {@code null} before the first fetch. */
    public Channel current() throws IOException {
        File profile = hostFile(spec.profilePath());
        String gen = PosixFs.readlinkOrNull(profile);
        if (gen == null || gen.isEmpty()) return null;
        String root = PosixFs.readlinkOrNull(new File(profile.getParentFile(), gen));
        if (!NixCommonLogic.isValidStorePath(root)) return null;
        return read(root);
    }

    private File pointerCache() {
        return new File(ctx.getFilesDir(), "channel-pointer-" + spec.name);
    }

    /** Fetches the pointer and remembers it for offline update checks. */
    public String refreshPointer(HttpClient.CancelToken cancel) throws IOException {
        VerifiedFetch.FetchResult r = VerifiedFetch.fetchConditionalBytesWithMirrors(ctx, spec.pointerUrl(system),
            new VerifiedFetch.MirrorOptions()
                .requireHttpsCandidate(true)
                .allFailedMessage(I18n.t(S.channel_err_pointer, spec.name)),
            new VerifiedFetch.FetchOptions(ChannelLogic.MAX_POINTER_BYTES).identityEncoding(true),
            cancel);
        String root = ChannelLogic.parsePointer(r.utf8());
        PosixFs.writePrivateTextIfChanged(pointerCache(), root + "\n", 0600);
        return root;
    }

    /** The root the pointer announced at the last check, or {@code ""}. */
    public String cachedPointer() {
        String raw = PosixFs.readPrivateTextNoFollow(pointerCache(), ChannelLogic.MAX_POINTER_BYTES);
        try {
            return raw != null ? ChannelLogic.parsePointer(raw) : "";
        } catch (IOException e) {
            return "";
        }
    }

    Channel read(String root) throws IOException {
        File dir = hostFile(root);
        File channelJson = rootFile(dir, ChannelLogic.CHANNEL_JSON);
        ChannelLogic.Root meta = ChannelLogic.parseChannelJson(PosixFs.readTrimmed(channelJson), spec, system);
        try (InputStream in = openRootFile(dir, ChannelLogic.OUTPUTS_JSON)) {
            return new Channel(root, meta, ChannelLogic.parseOutputs(in), dir);
        }
    }

    private static File rootFile(File dir, String name) throws IOException {
        File f = new File(dir, name);
        if (!PosixFs.isValidRegularFile(f, ChannelLogic.MAX_JSON_BYTES)) {
            throw new IOException("Channel root lacks " + name);
        }
        return f;
    }

    private static InputStream openRootFile(File dir, String name) throws IOException {
        return new FileInputStream(rootFile(dir, name));
    }

    /** Host file of a guest {@code /nix/...} path inside shared {@code /nix}. */
    File hostFile(String guestNixPath) {
        return new File(nixDir, MirrorLogic.mapGuestNixSubpath(guestNixPath));
    }
}
