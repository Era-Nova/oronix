package today.honkai.oronix.distro;

import android.content.Context;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import today.honkai.oronix.core.ChannelLogic;

/** Keeps the launch code on the app compatibility rules of the packages channel root currently set. */
public final class AppCompatStore {
    private static final String TAG = "OronixCompat";

    private static String loadedRoot = "";

    private AppCompatStore() {}

    /** Loads {@code compat.json} from the current channel root when that root changed since the last load. */
    public static synchronized void ensureLoaded(Context ctx) {
        try {
            ChannelStore.Channel channel = SharedNixStore.channel(ctx, ChannelLogic.PACKAGES).current();
            String root = channel != null ? channel.root : "";
            if (root.equals(loadedRoot)) return;
            AppCompatLogic.Rules rules = AppCompatLogic.EMPTY;
            if (channel != null) {
                try (InputStream in = channel.open(ChannelLogic.COMPAT_JSON)) {
                    rules = AppCompatLogic.parse(in);
                }
            }
            DesktopEntryLogic.setActiveRules(rules);
            loadedRoot = root;
            AppCatalog.invalidateAll();
        } catch (IOException e) {
            Log.w(TAG, "Cannot load compat.json: " + e.getMessage());
        }
    }
}
