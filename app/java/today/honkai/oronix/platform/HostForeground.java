package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** Tracks whether any Oronix Activity is started. */
public final class HostForeground {
    /* Written on the main thread only; read from API worker threads. */
    private static volatile int startedActivities;

    private HostForeground() {}

    /** Call once from {@code OronixApp.onCreate()}, before any Activity starts. */
    public static void init(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity activity) { startedActivities++; }
            @Override public void onActivityStopped(Activity activity) { startedActivities--; }
            @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
            @Override public void onActivityResumed(Activity activity) {}
            @Override public void onActivityPaused(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
            @Override public void onActivityDestroyed(Activity activity) {}
        });
    }

    public static boolean isForeground() {
        return startedActivities > 0;
    }
}
