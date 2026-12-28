package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.NixpkgsIndexLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.platform.GuestCommandRunner;

/**
 * Host side of the nixpkgs index channel. The root of the revision a nixpkgs source is locked to is
 * kept alive by the source's GC root; the source state itself only records the revision.
 */
final class NixpkgsIndexStore {
    private static final ChannelLogic.Spec SPEC = ChannelLogic.NIXPKGS_INDEX;

    /** A fetched index root and the nixpkgs revision it indexes. */
    static final class Root {
        final String path;
        final NixpkgsIndexLogic.Meta meta;
        private final File dir;

        Root(String path, NixpkgsIndexLogic.Meta meta, File dir) {
            this.path = path;
            this.meta = meta;
            this.dir = dir;
        }

        InputStream openIndex() throws IOException {
            File f = new File(dir, NixpkgsIndexLogic.INDEX_TSV_GZ);
            if (!PosixFs.isValidRegularFile(f, NixpkgsIndexLogic.MAX_INDEX_BYTES)) {
                throw new IOException("Index root lacks " + NixpkgsIndexLogic.INDEX_TSV_GZ);
            }
            return new GZIPInputStream(new FileInputStream(f), 65536);
        }
    }

    private NixpkgsIndexStore() {}

    private static String gcRootName(String sourceId) {
        return "nixpkgs-index-" + sourceId;
    }

    /**
     * Fetches the root the pointer {@code revOrLatest} announces, or returns {@code null} when the channel
     * has not indexed that revision. The root must carry the channel signature, be input-addressed, and
     * index the requested revision.
     */
    static Root fetch(Context ctx, Instance inst, String revOrLatest,
                      HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        String system = NixStoreRepo.currentSystem();
        String path = fetchPointer(ctx, NixpkgsIndexLogic.pointerFile(system, revOrLatest), cancel);
        if (path == null) return null;
        Root root = read(ctx, path, system);
        if (root == null) {
            if (onStatus != null) onStatus.accept(I18n.t(S.channel_stage_fetch, SPEC.name));
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdChecked(ctx, inst.rootfsDir(),
                        inst.effectiveProxy(ctx), ChannelLogic.buildFetchRootCmd(SPEC, path,
                            NixCommonLogic.FLAKE_FETCH_CONNECT_TIMEOUT_SEC, NixCommonLogic.FLAKE_FETCH_STALLED_TIMEOUT_SEC),
                        cancel, null);
                    if (!ChannelLogic.isInputAddressed(ChannelLogic.lastLine(r.output))) {
                        throw new IOException(I18n.t(S.channel_err_content_addressed, SPEC.name));
                    }
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            root = read(ctx, path, system);
            if (root == null) throw new IOException("Index root missing after fetch: " + path);
        }
        if (!NixpkgsIndexLogic.LATEST.equals(revOrLatest) && !revOrLatest.equals(root.meta.rev)) {
            throw new IOException("Index root for " + revOrLatest + " indexes " + root.meta.rev);
        }
        return root;
    }

    /** Keeps {@code root} as the index of the revision {@code sourceId} is locked to. */
    static void pin(Context ctx, String sourceId, Root root) {
        SharedNixStore.pinSharedGcRoot(ctx, gcRootName(sourceId), root.path);
    }

    /** Drops the index of a source that is now locked to a revision without one. */
    static void unpin(Context ctx, String sourceId) {
        SharedNixStore.unpinSharedGcRoot(ctx, gcRootName(sourceId));
    }

    /** The pinned index of the revision {@code st} is locked to, or {@code null} when it has none. */
    static Root current(Context ctx, NixStoreLogic.SourceState st) {
        String path = SharedNixStore.readSharedGcRoot(ctx, gcRootName(st.sourceId));
        if (path.isEmpty()) return null;
        try {
            Root root = read(ctx, path, NixStoreRepo.currentSystem());
            return root != null && root.meta.rev.equals(st.rev) ? root : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The packages of {@code attrs} in the index of the revision {@code st} is locked to. */
    static Map<String, ChannelLogic.Package> lookup(Context ctx, NixStoreLogic.SourceState st, Set<String> attrs)
            throws IOException {
        Root root = current(ctx, st);
        if (root == null || attrs.isEmpty()) return Collections.emptyMap();
        try (InputStream in = root.openIndex()) {
            return NixpkgsIndexLogic.lookup(in, attrs);
        }
    }

    /** Writes the search index of {@code root} to {@code out}; returns its row count. */
    static int writeSearchIndex(Root root, File out) throws IOException {
        File part = new File(out.getPath() + ".part");
        try {
            int rows;
            try (InputStream in = root.openIndex(); FileOutputStream fos = new FileOutputStream(part)) {
                rows = NixpkgsIndexLogic.writeSearchIndex(in, fos);
            }
            if (rows <= 0 || !part.renameTo(out)) throw new IOException(I18n.t(S.repo_err_save_index));
            return rows;
        } finally {
            part.delete();
        }
    }

    private static String fetchPointer(Context ctx, String file, HttpClient.CancelToken cancel) throws IOException {
        try {
            VerifiedFetch.FetchResult r = VerifiedFetch.fetchConditionalBytesWithMirrors(ctx, SPEC.pointerUrl(file),
                new VerifiedFetch.MirrorOptions()
                    .requireHttpsCandidate(true)
                    .skipCooldownOnError(NixpkgsIndexStore::isNotFound)
                    .allFailedMessage(I18n.t(S.channel_err_pointer, SPEC.name)),
                new VerifiedFetch.FetchOptions(ChannelLogic.MAX_POINTER_BYTES).identityEncoding(true),
                cancel);
            return ChannelLogic.parsePointer(r.utf8());
        } catch (HttpClient.HttpStatusException e) {
            if (isNotFound(e)) return null;
            throw e;
        }
    }

    private static boolean isNotFound(IOException e) {
        return e instanceof HttpClient.HttpStatusException && ((HttpClient.HttpStatusException) e).statusCode == 404;
    }

    /** The root at {@code path} if it is in the shared store, else {@code null}. */
    private static Root read(Context ctx, String path, String system) throws IOException {
        File dir = new File(SharedNixStore.sharedNixDir(ctx), MirrorLogic.mapGuestNixSubpath(path));
        File channelJson = new File(dir, ChannelLogic.CHANNEL_JSON);
        File nixpkgsJson = new File(dir, NixpkgsIndexLogic.NIXPKGS_JSON);
        if (!PosixFs.isValidRegularFile(channelJson, ChannelLogic.MAX_JSON_BYTES)
                || !PosixFs.isValidRegularFile(nixpkgsJson, ChannelLogic.MAX_JSON_BYTES)) {
            return null;
        }
        ChannelLogic.parseChannelJson(PosixFs.readTrimmed(channelJson), SPEC, system);
        return new Root(path, NixpkgsIndexLogic.parseNixpkgsJson(PosixFs.readTrimmed(nixpkgsJson)), dir);
    }
}
