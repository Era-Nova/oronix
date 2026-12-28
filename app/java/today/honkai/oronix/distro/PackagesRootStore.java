package today.honkai.oronix.distro;

import android.content.Context;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.MirrorsLogic;

/**
 * Keeps the app on the compat rules and mirrors of the packages channel root currently set. Before the first
 * channel fetch, and for a root without {@code mirrors.json}, the mirrors come from the APK asset.
 */
public final class PackagesRootStore {
    private static final String TAG = "OronixPackagesRoot";

    private static String loadedRoot;

    private PackagesRootStore() {}

    /** Loads the root's {@code compat.json} and {@code mirrors.json} when the root changed since the last load. */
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
        loadedRoot = root;
        AppCatalog.invalidateAll();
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
