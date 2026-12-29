package today.honkai.oronix.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.ScrollView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.UiKit;

/**
 * Shared base Activity for standard Oronix screens.
 * Handles theme/palette setup, automatic dark-mode & I18n recreation, Wayland foreground
 * tracking, SubPage horizontal padding refresh, and leak-free progress/cancel teardown.
 */
public abstract class OronixActivity extends Activity {
    private static final String FALLBACK_VERSION = "0.7.0-rc1";

    protected UiKit.Palette p;
    protected int i18nVer;
    protected UiKit.SubPage page;

    private UiKit.ProgressDialog activeProgress;
    private HttpClient.CancelToken activeCancel;
    private boolean waylandForegroundTracked;
    private boolean oronixResumed;
    private boolean recreating;
    private int pendingScrollY = -1;
    private final Handler pageHandler = new Handler(Looper.getMainLooper());
    private boolean scheduledRenderPending;
    private long scheduledRenderTargetMs;
    private long deferRenderUntilMs;
    private final Runnable scheduledRenderTask = this::runScheduledRender;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (PrivacyController.isLocked()) {
            return;
        }
        recreating = false;
        if (shouldAutoRecreate()) {
            recreating = true;
            recreate();
            return;
        }
        if (tracksWaylandForeground()) {
            WaylandServer.setForeground(this, true);
            waylandForegroundTracked = true;
        }
        oronixResumed = true;
        onOronixResume();
    }

    @Override
    protected void onPause() {
        if (oronixResumed) {
            oronixResumed = false;
            onOronixPause();
        }
        if (waylandForegroundTracked) {
            waylandForegroundTracked = false;
            WaylandServer.setForeground(this, false);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        cancelScheduledPageRender();
        dismissTrackedProgress();
        if (activeCancel != null) {
            activeCancel.cancel();
            activeCancel = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (canAutoRecreate() && (themeOrLangChanged() || needsRecreateOnConfigChange(newConfig))) {
            recreating = true;
            recreate();
            return;
        }
        if (page != null) page.refreshHorizontalPadding();
        onOronixConfigurationChanged(newConfig);
    }

    /** Override to suppress automatic recreate during active async ops or unsaved edits. */
    protected boolean canAutoRecreate() {
        return true;
    }

    /** Override to disable Wayland foreground activity registration on secondary screens. */
    protected boolean tracksWaylandForeground() {
        return true;
    }

    /** Override when layout changes (such as grid column count) require recreating the Activity. */
    protected boolean needsRecreateOnConfigChange(Configuration newConfig) {
        return false;
    }

    protected void onOronixResume() {}
    protected void onOronixPause() {}
    protected void onOronixConfigurationChanged(Configuration newConfig) {}

    protected final UiKit.SubPage initSubPage(String title, String subtitle, boolean allowWide) {
        page = UiKit.subPageScaffold(this, p, title, subtitle, allowWide);
        return page;
    }

    /** Returns the SubPage vertical ScrollView, or {@code null} before {@link #initSubPage}. */
    protected final ScrollView subPageScroll() {
        return page != null ? page.scroll : null;
    }

    /** Clears {@code page.col}, invokes {@link #onRenderPage(FormBuilder)}, and restores scroll position. */
    protected final void renderPage() {
        cancelScheduledPageRender();
        int saved = beginScrollPreservingRender();
        if (saved == Integer.MIN_VALUE) return;
        try {
            onRenderPage(FormBuilder.into(this, p, page.col));
        } finally {
            endScrollPreservingRender(saved);
        }
    }

    /**
     * Protects an in-flight native {@code Switch} thumb animation by deferring any coalesced
     * {@link #scheduleRenderPage()} calls for {@link UiKit#SWITCH_ANIM_MS}.
     */
    protected final void deferBackgroundRendersForSwitch() {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        long until = SystemClock.uptimeMillis() + UiKit.SWITCH_ANIM_MS;
        if (until > deferRenderUntilMs) deferRenderUntilMs = until;
    }

    /** Coalesces background-triggered page rebuilds per frame, respecting active switch animation windows. */
    protected final void scheduleRenderPage() {
        if (!isAlive() || page == null) return;
        long now = SystemClock.uptimeMillis();
        long targetMs = Math.max(now, deferRenderUntilMs);
        if (scheduledRenderPending && scheduledRenderTargetMs >= targetMs) return;
        pageHandler.removeCallbacks(scheduledRenderTask);
        scheduledRenderPending = true;
        scheduledRenderTargetMs = targetMs;
        long delay = targetMs - now;
        if (delay > 0L) {
            pageHandler.postDelayed(scheduledRenderTask, delay);
        } else {
            pageHandler.post(scheduledRenderTask);
        }
    }

    /** Schedules a full {@link #renderPage()} after the active {@code Switch} slide animation settles. */
    protected final void renderPageAfterSwitch() {
        deferBackgroundRendersForSwitch();
        scheduleRenderPage();
    }

    private void runScheduledRender() {
        scheduledRenderPending = false;
        scheduledRenderTargetMs = 0L;
        deferRenderUntilMs = 0L;
        if (isAlive() && page != null) renderPage();
    }

    private void cancelScheduledPageRender() {
        pageHandler.removeCallbacks(scheduledRenderTask);
        scheduledRenderPending = false;
        scheduledRenderTargetMs = 0L;
        deferRenderUntilMs = 0L;
    }

    /** Override alongside {@link #renderPage()} to render a scroll-preserving {@link FormBuilder} SubPage. */
    protected void onRenderPage(FormBuilder form) {}

    /** Clears {@code page.col}, executes {@code body}, and restores the SubPage scroll offset. */
    protected final void renderPreservingScroll(Runnable body) {
        cancelScheduledPageRender();
        int saved = beginScrollPreservingRender();
        if (saved == Integer.MIN_VALUE) return;
        try {
            if (body != null) body.run();
        } finally {
            endScrollPreservingRender(saved);
        }
    }

    private int beginScrollPreservingRender() {
        if (!isAlive() || page == null) return Integer.MIN_VALUE;
        ScrollView sv = page.scroll;
        int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : (sv != null ? sv.getScrollY() : 0);
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();
        return savedScrollY;
    }

    private void endScrollPreservingRender(int savedScrollY) {
        ScrollView sv = page != null ? page.scroll : null;
        if (sv != null && savedScrollY > 0) {
            sv.post(() -> {
                int targetY = pendingScrollY;
                pendingScrollY = -1;
                if (targetY > 0 && isAlive() && page != null) {
                    sv.scrollTo(0, targetY);
                }
            });
        } else {
            pendingScrollY = -1;
        }
    }

    protected final void syncI18nVersion() {
        i18nVer = I18n.version();
    }

    protected final boolean isRecreating() {
        return recreating;
    }

    public final boolean isAlive() {
        return !isFinishing() && !isDestroyed();
    }

    protected final int dp(float v) {
        return UiKit.dp(this, v);
    }

    protected final String appVersionName() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Throwable ignored) {}
        return FALLBACK_VERSION;
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getPackageInfoLegacy(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(getPackageName(), 0);
    }

    private boolean themeOrLangChanged() {
        return p != null && (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer);
    }

    private boolean shouldAutoRecreate() {
        return canAutoRecreate() && themeOrLangChanged();
    }

    void trackProgress(UiKit.ProgressDialog pd) {
        if (activeProgress != null && activeProgress != pd) activeProgress.dismiss();
        activeProgress = pd;
    }

    void clearProgress(UiKit.ProgressDialog pd) {
        if (activeProgress == pd) activeProgress = null;
    }

    void dismissTrackedProgress() {
        if (activeProgress != null) {
            activeProgress.dismiss();
            activeProgress = null;
        }
    }

    protected final boolean hasActiveProgress() {
        return activeProgress != null && activeProgress.isShowing();
    }

    void trackCancel(HttpClient.CancelToken cancel) {
        activeCancel = cancel;
    }

    void clearCancel(HttpClient.CancelToken cancel) {
        if (activeCancel == cancel) activeCancel = null;
    }
}
