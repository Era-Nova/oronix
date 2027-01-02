package today.honkai.oronix.display;

import android.graphics.Bitmap;
import java.util.function.IntConsumer;
import today.honkai.oronix.platform.SessionManager;

public final class WaylandWindowRegistry {
    public static WindowTaskMatcher.PendingRegistration registerPendingLaunch(
            long generation, SessionManager.InstanceSession session, int token, String appKey,
            String wmClass, String execBase, String title, Bitmap icon, IntConsumer ready) {
        return () -> {};
    }
}
