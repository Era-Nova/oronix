package today.honkai.oronix;

import android.app.Application;
import android.content.res.Configuration;
import today.honkai.oronix.core.GuestScriptSync;
import today.honkai.oronix.core.MirrorCatalogStore;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.PlatformX11SessionAccess;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.x11.X11SessionAccess;

public final class OronixApp extends Application {
    private boolean isMainProcess() {
        return getPackageName().equals(Application.getProcessName());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (!isMainProcess()) return;
        X11SessionAccess.install(new PlatformX11SessionAccess());
        I18nAndroid.init(this);
        MirrorCatalogStore.warmAsync(this);
        PrivacyController.init(this);
        GuestScriptSync.init(this);
        ReliabilityMonitor.init(this);
        SharedNixStore.sharedNixDir(this);
        AppCompatStore.ensureLoaded(this);
        SessionManager.cleanupStaleRuntimeDirsAsync(this);
        InstanceProvisioner.purgeLegacyBootstrapAsync(this);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!isMainProcess()) return;
        I18nAndroid.onSystemConfigChanged(this, newConfig);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (!isMainProcess()) return;
        ReliabilityMonitor.onMemoryTrim(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (!isMainProcess()) return;
        ReliabilityMonitor.onMemoryTrim(ReliabilityMonitor.TRIM_COMPLETE);
    }
}
