package today.honkai.oronix.gpu;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.PtyBridge;

/** Probes of the device's GPU renderer, SoC and kernel GPU nodes. */
public final class GpuDeviceProbe {
    private static final String[] SOC_SYSPROP_FALLBACKS = {
        "ro.soc.model",
        "ro.board.platform",
        "ro.hardware",
        "ro.boot.hardware"
    };

    private static volatile boolean gpuProbed;
    private static volatile String cachedGpuRenderer = "";
    private static volatile String cachedSocModel;
    private static volatile boolean ptyBridgeUnavailable;

    private GpuDeviceProbe() {}

    public static boolean isGpuProbed() {
        return gpuProbed;
    }

    public static String cachedGpuRenderer() {
        return cachedGpuRenderer;
    }

    private static boolean isMeaningfulSocValue(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return !s.isEmpty()
            && !"unknown".equalsIgnoreCase(s)
            && !"default".equalsIgnoreCase(s);
    }

    private static String readSystemPropertySafe(String key) {
        if (ptyBridgeUnavailable || key == null || key.isEmpty()) return "";
        try {
            String val = PtyBridge.getSystemProperty(key);
            return val != null ? val.trim() : "";
        } catch (UnsatisfiedLinkError | NoClassDefFoundError e) {
            ptyBridgeUnavailable = true;
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Resolves the device SoC identifier: uses {@link Build#SOC_MODEL} on Android 12+ (API 31+),
     * falling back to NDK {@code __system_property_get} ({@code ro.soc.model}, {@code ro.board.platform},
     * {@code ro.hardware}, {@code ro.boot.hardware}) and {@link Build#HARDWARE} on older Android releases
     * or when {@code Build.SOC_MODEL} is blank/unknown.
     */
    public static String deviceSocModel() {
        String cached = cachedSocModel;
        if (cached != null) return cached;

        String resolved = "";
        if (Build.VERSION.SDK_INT >= 31 && isMeaningfulSocValue(Build.SOC_MODEL)) {
            resolved = Build.SOC_MODEL.trim();
        }
        if (resolved.isEmpty()) {
            for (String key : SOC_SYSPROP_FALLBACKS) {
                String v = readSystemPropertySafe(key);
                if (isMeaningfulSocValue(v)) {
                    resolved = v;
                    break;
                }
            }
        }
        if (resolved.isEmpty() && isMeaningfulSocValue(Build.HARDWARE)) {
            resolved = Build.HARDWARE.trim();
        }
        cachedSocModel = resolved;
        return resolved;
    }

    /** Probes kernel GPU device nodes ({@code /dev/kgsl-3d0}, {@code /dev/mali0}) safely without crashing. */
    public static List<String> probeKernelDevices() {
        List<String> out = new ArrayList<>(2);
        try {
            File kgsl = new File("/dev/kgsl-3d0");
            if (kgsl.exists()) out.add("/dev/kgsl-3d0");
        } catch (Throwable ignored) {}
        try {
            File mali = new File("/dev/mali0");
            if (mali.exists()) out.add("/dev/mali0");
        } catch (Throwable ignored) {}
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    /** The device's GPU as drivers match it, parsed from {@code renderer}. */
    public static GpuCatalogLogic.GpuId gpuId(String renderer) {
        return GpuCatalogLogic.GpuId.parse(renderer, Build.MANUFACTURER);
    }

    /** {@link #gpuId} of the renderer probed so far ({@code ""} before the first probe). */
    public static GpuCatalogLogic.GpuId cachedGpuId() {
        return gpuId(cachedGpuRenderer);
    }

    public static String probeGpuRenderer() {
        if (gpuProbed) return cachedGpuRenderer;
        String r = "";
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (dpy != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
                int[] cfgAttr = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
                };
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] n = new int[1];
                if (EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, n, 0) && n[0] > 0) {
                    ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{ EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
                    surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0],
                        new int[]{ EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE }, 0);
                    if (ctx != EGL14.EGL_NO_CONTEXT && surf != EGL14.EGL_NO_SURFACE
                            && EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                        String s = GLES20.glGetString(GLES20.GL_RENDERER);
                        if (s != null) r = s.trim();
                        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
        }
        cachedGpuRenderer = r;
        gpuProbed = true;
        return r;
    }
}
