package today.honkai.oronix;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.desktop.DesktopHostActivity;
import today.honkai.oronix.desktop.DesktopWmLogic;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SystemRuntime;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.TerminalActivity;
import today.honkai.oronix.ui.LogActivity;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * Exported entry point for pinned desktop shortcuts and in-app launches.
 * Keeps the request alive if a different window briefly covers this activity.
 * Finish only after routing the requested window so Android can start it from the foreground.
 * Accepts only instanceId + appKey identifiers (never arbitrary shell commands).
 */
public final class ShortcutLaunchActivity extends Activity {
    public static final String ACTION_LAUNCH = "today.honkai.oronix.LAUNCH_APP";
    public static final String EXTRA_INSTANCE_ID = "instance_id";
    public static final String EXTRA_APP_KEY = "app_key";
    private static final long LAUNCH_TIMEOUT_MS = 25_000L;

    private enum LaunchState { LAUNCHING, WAITING_BG_WINDOW, COMPLETED, CANCELLED, FAILED }

    private final Handler main = new Handler(Looper.getMainLooper());
    private AppProcessRunner.Launch launch;
    private String instanceId;
    private AppCatalog.LinuxApp launchApp;
    private String exitZeroTail = "";
    private LaunchState state = LaunchState.LAUNCHING;
    private ProgressBar spinner;
    private TextView statusText;
    private TextView errorBox;
    private LinearLayout btnRow;
    private UiKit.Palette p;

    private boolean isActive() {
        return state == LaunchState.LAUNCHING || state == LaunchState.WAITING_BG_WINDOW;
    }

    private final Runnable timeoutTask = () -> {
        if (!isActive() || isFinishing()) return;
        showFailure(I18n.t(S.launch_timeout), "");
    };

    private final Runnable exitZeroTask = () -> {
        if (state != LaunchState.WAITING_BG_WINDOW || isFinishing()) return;
        showFailure(I18n.t(S.launch_exited_early, 0), exitZeroTail);
    };

    private void completeLaunch() {
        if (!isActive()) return;
        state = LaunchState.COMPLETED;
        main.removeCallbacks(timeoutTask);
        main.removeCallbacks(exitZeroTask);
        finish();
    }

    private void cancelLaunch() {
        if (!isActive()) return;
        state = LaunchState.CANCELLED;
        main.removeCallbacks(timeoutTask);
        main.removeCallbacks(exitZeroTask);
        if (launch != null) launch.cancel();
        finish();
    }

    private final AppProcessRunner.LaunchListener launchListener = new AppProcessRunner.LaunchListener() {
        @Override public void onLaunchWindow(int token) {
            if (launch != null && launch.token() == token) completeLaunch();
        }

        @Override
        public void onAppExited(int token, int exitCode, String tail) {
            if (launch == null || token != launch.token() || !isActive()) return;
            if (exitCode == 0) {
                if (WaylandTaskController.activateExistingWindow(ShortcutLaunchActivity.this, token)) return;
                /* Allow launchers that fork to background and exit 0 (e.g. ghidraRun) a short window. */
                state = LaunchState.WAITING_BG_WINDOW;
                exitZeroTail = tail != null ? tail : "";
                if (statusText != null) statusText.setText(I18n.t(S.launch_launcher_exited));
                main.removeCallbacks(exitZeroTask);
                main.postDelayed(exitZeroTask, 4000L);
                return;
            }
            if (exitCode == 137) {
                ReliabilityMonitor.Incident inc = ReliabilityMonitor.findRecentIncident(instanceId, 10_000L);
                String msg = inc != null
                    ? I18n.t(S.rel_launch_sigkill_summary, ReliabilityUi.verdictTitle(inc.diagnosis, inc.appExitHint))
                    : I18n.t(S.launch_exited_early, exitCode);
                showFailure(msg, tail, inc, true);
                return;
            }
            showFailure(I18n.t(S.launch_exited_early, exitCode), tail, null, false);
        }
        @Override
        public void onLaunchError(int token, String error) {
            if (launch == null || token != launch.token() || !isActive()) return;
            showFailure(error, "");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        if (!SystemRuntime.isReady(this)) {
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }

        Intent intent = getIntent();
        String instId = intent != null ? intent.getStringExtra(EXTRA_INSTANCE_ID) : null;
        String appKey = intent != null ? intent.getStringExtra(EXTRA_APP_KEY) : null;
        Uri data = intent != null ? intent.getData() : null;
        if (data != null && "oronix".equals(data.getScheme())) {
            if (instId == null) instId = data.getQueryParameter("instance");
            if (appKey == null) appKey = data.getQueryParameter("app");
        }

        Instance inst = InstanceStore.find(this, instId);
        AppCatalog.LinuxApp app = inst != null ? AppCatalog.findApp(inst, appKey) : null;
        if (inst == null || app == null) {
            Toast.makeText(this, I18n.t(S.launch_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        this.instanceId = inst.id;
        this.launchApp = app;

        if (app.terminal) {
            /* Independent document task prevents inheriting ShortcutLaunchActivity's excludeFromRecents="true". */
            WaylandTaskController.startActivityOnCallerDisplay(
                this, TerminalActivity.buildDedicatedIntent(this, inst.id, app.key));
            finish();
            return;
        }
        final String desktopWmCmd = app.desktopWm ? DesktopWmLogic.normalizeDesktopWm(app.execClean) : "";
        if (app.desktopWm) {
            if (!DesktopWmLogic.isEnabled(desktopWmCmd)) {
                Toast.makeText(this, I18n.t(S.launch_not_found), Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
        } else if (WaylandServer.launchPendingBalWindow(this, inst.id, app.key, app.wmClass, app.execBase)) {
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(p.bg);
        UiKit.applySystemBarInsets(root, (l, t, r, b) -> root.setPadding(l + dp(24), t + dp(24), r + dp(24), b + dp(24)));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 24f));
        card.setPadding(dp(28), dp(28), dp(28), dp(24));

        ImageView icon = new ImageView(this);
        Bitmap bmp = AppCatalog.getCachedIcon(this, inst, app);
        icon.setImageBitmap(bmp != null ? bmp : AppCatalog.makeMonogram(app.name, 128));
        UiKit.clipRounded(icon, dp(14));
        card.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));

        TextView title = UiKit.text(this, I18n.t(S.launch_starting, app.name), 18f, p.textPrimary, UiKit.SANS_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(16), 0, dp(4));
        card.addView(title);

        statusText = UiKit.text(this, inst.name + " · " + inst.id, 13f, p.textSecondary, UiKit.SANS);
        statusText.setGravity(Gravity.CENTER);
        card.addView(statusText);

        spinner = new ProgressBar(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(28), dp(28));
        slp.topMargin = dp(20);
        slp.bottomMargin = dp(18);
        card.addView(spinner, slp);

        errorBox = UiKit.text(this, "", 11.5f, p.textSecondary, Typeface.MONOSPACE);
        errorBox.setBackground(UiKit.roundRect(this, p.bg, 12f));
        errorBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        errorBox.setMaxLines(10);
        errorBox.setVerticalScrollBarEnabled(true);
        errorBox.setMovementMethod(new ScrollingMovementMethod());
        errorBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(14);
        elp.bottomMargin = dp(16);
        card.addView(errorBox, elp);

        btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);
        LinearLayout cancel = UiKit.tonalButton(this, I18n.t(S.common_cancel), 0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
        cancel.setOnClickListener(v -> cancelLaunch());
        btnRow.addView(cancel);
        card.addView(btnRow);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
            Math.min(dp(360), ViewGroup.LayoutParams.MATCH_PARENT), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        clp.width = dp(Math.min(360, Math.max(280, UiKit.screenWidthDp(this) - 48)));
        root.addView(card, clp);
        setContentView(root);

        AppCatalog.loadIconAsync(this, inst, app, loaded -> {
            if (!isDestroyed() && loaded != null) icon.setImageBitmap(loaded);
        });

        if (app.desktopWm) {
            WaylandServer.setForeground(this, true);
            main.postDelayed(timeoutTask, LAUNCH_TIMEOUT_MS);
            LinuxService.ensureInstanceRunning(this, inst.id, session -> {
                if (!isActive() || isFinishing() || isDestroyed()) return;
                if (session != null) prepareDesktop(session, desktopWmCmd);
                else showFailure(I18n.t(S.svc_err_inst_start_failed), "");
            });
            return;
        }

        AppProcessRunner.addLaunchListener(launchListener);
        WaylandServer.setForeground(this, true);
        launch = LinuxService.launchApp(this, inst.id, app.key);
        main.postDelayed(timeoutTask, LAUNCH_TIMEOUT_MS);
    }

    private void prepareDesktop(SessionManager.InstanceSession session, String wmCmd) {
        session.prepareDesktop(desktopId -> {
            if (!isActive() || isFinishing() || isDestroyed()) return;
            if (desktopId == null) {
                showFailure(I18n.t(S.svc_err_wayland), "");
                return;
            }
            Intent i = DesktopHostActivity.buildIntent(this, instanceId, wmCmd, launchApp.name, launchApp.key,
                desktopId);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            WaylandTaskController.startActivityOnCallerDisplay(this, i);
            completeLaunch();
        });
    }

    private void showFailure(String msg, String tail) {
        showFailure(msg, tail, null, false);
    }

    private void showFailure(String msg, String tail, ReliabilityMonitor.Incident sigkillInc, boolean isSigkill) {
        if (!isActive()) return;
        state = LaunchState.FAILED;
        if (launch != null) launch.withdrawWindowRequest();
        main.removeCallbacks(timeoutTask);
        main.removeCallbacks(exitZeroTask);
        spinner.setVisibility(View.GONE);
        statusText.setText(msg);
        statusText.setTextColor(p.danger);
        if (tail != null && !tail.isEmpty()) {
            errorBox.setText(tail);
            errorBox.setVisibility(View.VISIBLE);
            errorBox.post(() -> {
                Layout lay = errorBox.getLayout();
                if (lay == null) return;
                int over = lay.getLineTop(errorBox.getLineCount())
                    - (errorBox.getHeight() - errorBox.getTotalPaddingTop() - errorBox.getTotalPaddingBottom());
                if (over > 0) errorBox.scrollTo(0, over);
            });
        }
        btnRow.removeAllViews();
        if (isSigkill) {
            LinearLayout diagBtn = UiKit.tonalButton(this, I18n.t(S.rel_btn_diagnose_fix), 0,
                p.dangerSoft, p.danger, p.surfacePressed);
            diagBtn.setOnClickListener(v -> {
                if (sigkillInc != null) {
                    ReliabilityUi.showSigkillDialog(this, p, sigkillInc);
                } else {
                    startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_RELIABILITY));
                }
            });
            btnRow.addView(diagBtn);
        }
        LinearLayout logBtn = UiKit.tonalButton(this, I18n.t(S.launch_view_logs), 0, p.accentSoft, p.accentText, p.accentPressed);
        logBtn.setOnClickListener(v -> {
            Intent i = new Intent(this, LogActivity.class);
            i.putExtra(LogActivity.EXTRA_INSTANCE_ID, instanceId);
            i.putExtra(LogActivity.EXTRA_CATEGORY, AppLogStore.CAT_APP);
            startActivity(i);
            finish();
        });
        LinearLayout closeBtn = UiKit.tonalButton(this, I18n.t(S.common_close), 0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
        closeBtn.setOnClickListener(v -> finish());
        btnRow.addView(logBtn, UiKit.lpWrap(this, btnRow.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
        btnRow.addView(closeBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isActive()) WaylandServer.setForeground(this, true);
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(timeoutTask);
        main.removeCallbacks(exitZeroTask);
        AppProcessRunner.removeLaunchListener(launchListener);
        if (isActive() && launch != null) launch.withdrawWindowRequest();
        super.onDestroy();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
