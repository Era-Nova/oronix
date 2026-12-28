package today.honkai.oronix.distro;

import android.content.Context;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.MirrorsLogic;
import today.honkai.oronix.gpu.GpuCatalogLogic;

/**
 * Keeps the app on the compat rules, mirrors and GPU drivers of the packages channel root currently set. Before
 * the first channel fetch, and for a root without {@code mirrors.json}, the mirrors come from the APK asset;
 * without a channel there are no GPU drivers.
 */
public final class PackagesRootStore {
    private static final String TAG = "OronixPackagesRoot";

    private static String loadedRoot;
    private static volatile GpuCatalogLogic.GpuCatalog gpuCatalog;

    private PackagesRootStore() {}

    /** The current root's {@code gpu.json}, or {@code null} before the first channel fetch. */
    public static GpuCatalogLogic.GpuCatalog gpuCatalog() {
        return gpuCatalog;
    }

    /** Loads the root's {@code compat.json}, {@code mirrors.json} and {@code gpu.json} when the root changed. */
    public static synchronized void ensureLoaded(Context ctx) {
        ChannelStore.Channel channel;
        try {
            channel = SharedNixStore.channel(ctx, ChannelLogic.PACKAGES).current();
        } catch (IOException e) {
            Log.w(TAG, "Cannot read the packages channel: " + e.getMessage());
            channel = null;
        }
        String root = channel != null ? channel.root : "";
        if (root.equals(loadedRoot)) return;
        MirrorsLogic.setActive(loadMirrors(ctx, channel));
        AppCompatLogic.Rules rules = AppCompatLogic.EMPTY;
        if (channel != null) {
            try (InputStream in = channel.open(ChannelLogic.COMPAT_JSON)) {
                rules = AppCompatLogic.parse(in);
            } catch (IOException e) {
                Log.w(TAG, "Cannot load compat.json: " + e.getMessage());
            }
        }
        DesktopEntryLogic.setActiveRules(rules);
        gpuCatalog = loadGpuCatalog(channel);
        loadedRoot = root;
        AppCatalog.invalidateAll();
    }

    private static GpuCatalogLogic.GpuCatalog loadGpuCatalog(ChannelStore.Channel channel) {
        if (channel == null) return null;
        try (InputStream in = channel.open(GpuCatalogLogic.GPU_JSON)) {
            return GpuCatalogLogic.parse(in);
        } catch (IOException e) {
            Log.w(TAG, "Cannot load gpu.json: " + e.getMessage());
            return null;
        }
    }

    private static MirrorsLogic.Mirrors loadMirrors(Context ctx, ChannelStore.Channel channel) {
        if (channel != null) {
            try (InputStream in = channel.open(MirrorsLogic.MIRRORS_JSON)) {
                return MirrorsLogic.parse(in);
            } catch (IOException e) {
                Log.w(TAG, "Using the bundled mirrors.json: " + e.getMessage());
            }
        }
        try (InputStream in = ctx.getAssets().open(MirrorsLogic.ASSET_PATH)) {
            return MirrorsLogic.parse(in);
        } catch (IOException e) {
            throw new IllegalStateException("APK lacks a valid " + MirrorsLogic.ASSET_PATH, e);
        }
    }
}
