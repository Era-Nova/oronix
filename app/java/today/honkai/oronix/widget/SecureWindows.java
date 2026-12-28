package today.honkai.oronix.widget;

import android.util.Log;
import android.view.Window;
import android.view.WindowManager;
import today.honkai.oronix.core.PrivacyModeLogic;

/** The screen-capture policy for app windows: whether {@code FLAG_SECURE} is on. */
public final class SecureWindows {
    private static final String TAG = "OronixPrivacy";

    private static volatile boolean enabled;

    private SecureWindows() {}

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    /** Sets or clears {@code FLAG_SECURE} on {@code window}; {@code forceSecure} keeps it set regardless of the policy. */
    public static void apply(Window window, boolean forceSecure) {
        if (window == null) return;
        try {
            if (PrivacyModeLogic.shouldApplyScreenSecure(enabled, forceSecure)) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "apply FLAG_SECURE failed: " + t.getMessage());
        }
    }
}
