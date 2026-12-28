package today.honkai.oronix.gpu;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import java.util.function.Supplier;
import today.honkai.oronix.WaylandServer;

/** The process can outlive a bound Service instance, including during a rapid unbind/rebind. */
public final class GpuProbeService extends Service {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final GpuProbeLogic.Lifetime LIFETIME = new GpuProbeLogic.Lifetime(
        MAIN::postDelayed, MAIN::removeCallbacks, () -> Process.killProcess(Process.myPid()));
    private boolean bound;

    private final GpuProbeProtocol.ServiceStub binder = new GpuProbeProtocol.ServiceStub() {
        @Override String probeSystemVulkan() {
            return execute(WaylandServer::probeSystemVulkan);
        }

        @Override String preflight(int targetMode, String driverPath) {
            if (targetMode == GpuProbeLogic.CUSTOM_ICD) {
                GpuDriverStore.Installed host = GpuDriverStore.host(GpuProbeService.this);
                if (host == null || !host.file.getAbsolutePath().equals(driverPath)) {
                    throw new IllegalArgumentException("Unmanaged host GPU driver");
                }
            }
            return execute(() -> WaylandServer.preflightHostGpuForProbe(driverPath, targetMode));
        }
    };

    @Override public IBinder onBind(Intent intent) {
        if (!(getPackageName() + ":gpu_probe").equals(Application.getProcessName())) return null;
        if (!bound) LIFETIME.bind();
        bound = true;
        return binder;
    }

    @Override public boolean onUnbind(Intent intent) {
        releaseBinding();
        return false;
    }

    @Override public void onDestroy() {
        releaseBinding();
        super.onDestroy();
    }

    private void releaseBinding() {
        if (bound) LIFETIME.unbind();
        bound = false;
    }

    private static String execute(Supplier<String> operation) {
        LIFETIME.beginCall();
        try {
            return operation.get();
        } finally {
            LIFETIME.endCall();
        }
    }
}
