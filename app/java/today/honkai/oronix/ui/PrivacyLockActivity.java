package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.ShortcutLaunchActivity;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.widget.UiKit;

/**
 * Full-screen {@code FLAG_SECURE} Privacy Mode lock gate (and API 29 Keyguard credential bridge).
 *
 * Uses {@code launchMode="singleTop"} (never {@code singleTask}) so it covers the caller's exact
 * task stack cleanly, auto-prompts native {@link BiometricPrompt} on first window focus, handles
 * Back via {@code moveTaskToBack(true)}, closes residual instances on unlock, and replays any
 * deferred {@link ShortcutLaunchActivity} Intent once verified.
 */
public final class PrivacyLockActivity extends Activity {
    public static final String EXTRA_PENDING_SHORTCUT_INTENT = "pending_shortcut_intent";
    public static final String EXTRA_AUTH_REQUEST_ID = "auth_request_id";
    public static final String EXTRA_AUTH_TITLE = "auth_title";
    public static final String EXTRA_AUTH_SUBTITLE = "auth_subtitle";

    private static final int REQ_KEYGUARD_CONFIRM = 901;

    private UiKit.Palette p;
    private TextView titleView;
    private TextView statusView;
    private LinearLayout unlockBtn;

    private int authRequestId;
    private String authTitle;
    private String authSubtitle;
    private boolean authResultDelivered;
    private Intent pendingShortcutIntent;

    private boolean autoPrompted;
    private boolean authInFlight;
    private boolean keyguardInFlight;
    private CancellationSignal activeCancel;
    private Object backCb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        if (w != null) {
            w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        p = UiKit.applyThemeAndBars(this);

        readIntentExtras(getIntent());

        if (authRequestId == 0 && !PrivacyController.isLocked()) {
            replayPendingShortcutAndFinish();
            return;
        }

        buildUi();
        registerBackCallback();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (authRequestId == 0) {
            Intent nextShortcut = readShortcutExtra(intent);
            if (nextShortcut != null) {
                pendingShortcutIntent = nextShortcut;
            }
            if (!PrivacyController.isLocked()) {
                replayPendingShortcutAndFinish();
            }
        }
    }

    private void readIntentExtras(Intent intent) {
        if (intent == null) return;
        authRequestId = intent.getIntExtra(EXTRA_AUTH_REQUEST_ID, 0);
        authTitle = intent.getStringExtra(EXTRA_AUTH_TITLE);
        authSubtitle = intent.getStringExtra(EXTRA_AUTH_SUBTITLE);
        pendingShortcutIntent = readShortcutExtra(intent);
    }

    private static Intent readShortcutExtra(Intent intent) {
        if (intent == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(EXTRA_PENDING_SHORTCUT_INTENT, Intent.class);
        }
        return readShortcutExtraLegacy(intent);
    }

    @SuppressWarnings("deprecation")
    private static Intent readShortcutExtraLegacy(Intent intent) {
        return intent.getParcelableExtra(EXTRA_PENDING_SHORTCUT_INTENT);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(p.bg);
        UiKit.applySystemBarInsets(root, (l, t, r, b) ->
            root.setPadding(l + dp(24), t + dp(24), r + dp(24), b + dp(24)));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 24f));
        card.setPadding(dp(28), dp(30), dp(28), dp(26));

        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(UiKit.roundRect(this, p.accentSoft, 999f));
        ImageView shield = new ImageView(this);
        shield.setImageResource(R.drawable.ic_shield);
        shield.setImageTintList(ColorStateList.valueOf(p.accent));
        badge.addView(shield, new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER));
        card.addView(badge, new LinearLayout.LayoutParams(dp(56), dp(56)));

        String displayTitle = (authRequestId > 0 && authTitle != null && !authTitle.isEmpty())
            ? authTitle
            : I18n.t(S.privacy_lock_title);
        titleView = UiKit.text(this, displayTitle, 19f, p.textPrimary, UiKit.SANS_BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, dp(16), 0, dp(6));
        card.addView(titleView);

        String displaySub = (authRequestId > 0 && authSubtitle != null && !authSubtitle.isEmpty())
            ? authSubtitle
            : I18n.t(S.privacy_lock_sub);
        statusView = UiKit.text(this, displaySub, 13.5f, p.textSecondary, UiKit.SANS);
        statusView.setGravity(Gravity.CENTER);
        statusView.setLineSpacing(dp(2), 1f);
        card.addView(statusView);

        unlockBtn = UiKit.tonalButton(this, I18n.t(S.privacy_lock_btn_unlock), 0,
            p.accentSoft, p.accentText, p.accentPressed);
        unlockBtn.setOnClickListener(v -> triggerAuth());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(22);
        card.addView(unlockBtn, blp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
            dp(Math.min(360, Math.max(280, UiKit.screenWidthDp(this) - 48))),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER);
        root.addView(card, clp);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (authRequestId == 0 && !PrivacyController.isLocked()) {
            replayPendingShortcutAndFinish();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !autoPrompted && !authInFlight && !isFinishing() && !isDestroyed()) {
            autoPrompted = true;
            getWindow().getDecorView().post(this::triggerAuth);
        }
    }

    @Override
    protected void onStop() {
        if (!keyguardInFlight) {
            cancelActivePrompt();
            authInFlight = false;
            autoPrompted = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelActivePrompt();
        unregisterBackCallback();
        if (authRequestId > 0 && !authResultDelivered && isFinishing()) {
            authResultDelivered = true;
            PrivacyController.completePendingSensitiveAuth(authRequestId, false);
        }
        super.onDestroy();
    }

    /** Called by {@link PrivacyController} when another task's lock screen unlocks the session. */
    public void finishOnExternalUnlock() {
        if (authRequestId > 0 || isFinishing() || isDestroyed()) return;
        cancelActivePrompt();
        replayPendingShortcutAndFinish();
    }

    private void triggerAuth() {
        if (authInFlight || isFinishing() || isDestroyed()) return;

        if (authRequestId > 0) {
            if (!PrivacyController.isDeviceSecure(this)) {
                finishSensitiveBridge(true);
                return;
            }
            String title = (authTitle != null && !authTitle.isEmpty())
                ? authTitle : I18n.t(S.privacy_auth_unlock_title);
            String sub = (authSubtitle != null && !authSubtitle.isEmpty())
                ? authSubtitle : I18n.t(S.privacy_auth_unlock_sub);
            launchKeyguardConfirm(title, sub);
            return;
        }

        if (!PrivacyController.isLocked()) {
            replayPendingShortcutAndFinish();
            return;
        }

        /* Anti-deadlock: if device screen lock was removed, release lock immediately. */
        if (!PrivacyController.canAuthenticate(this)) {
            PrivacyController.onLockScreenUnlocked(this);
            replayPendingShortcutAndFinish();
            return;
        }

        String title = I18n.t(S.privacy_auth_unlock_title);
        String sub = I18n.t(S.privacy_auth_unlock_sub);
        if (statusView != null) {
            statusView.setText(I18n.t(S.privacy_lock_sub));
            statusView.setTextColor(p.textSecondary);
        }

        authInFlight = true;
        BiometricPrompt.AuthenticationCallback cb = new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                authInFlight = false;
                activeCancel = null;
                if (isFinishing() || isDestroyed()) return;
                PrivacyController.onLockScreenUnlocked(PrivacyLockActivity.this);
                replayPendingShortcutAndFinish();
            }

            @Override
            public void onAuthenticationError(int errorCode, CharSequence errString) {
                authInFlight = false;
                activeCancel = null;
                if (isFinishing() || isDestroyed()) return;
                if (!PrivacyController.isDeviceSecure(PrivacyLockActivity.this)) {
                    PrivacyController.onLockScreenUnlocked(PrivacyLockActivity.this);
                    replayPendingShortcutAndFinish();
                    return;
                }
                if (Build.VERSION.SDK_INT < 30 && PrivacyController.isBiometricFallbackError(errorCode)) {
                    launchKeyguardConfirm(title, sub);
                    return;
                }
                if (statusView != null) {
                    boolean userCanceled = errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                        || errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                    statusView.setText((!userCanceled && errString != null && errString.length() > 0)
                        ? errString.toString()
                        : I18n.t(S.privacy_auth_failed_retry));
                    statusView.setTextColor(userCanceled ? p.textSecondary : p.danger);
                }
            }
        };

        try {
            CancellationSignal cancel = PrivacyController.startLockPrompt(this, title, sub, cb);
            if (cancel != null) {
                activeCancel = cancel;
                return;
            }
        } catch (Throwable ignored) {}

        authInFlight = false;
        if (Build.VERSION.SDK_INT < 30 && PrivacyController.isDeviceSecure(this)) {
            launchKeyguardConfirm(title, sub);
        } else if (!PrivacyController.isDeviceSecure(this)) {
            PrivacyController.onLockScreenUnlocked(this);
            replayPendingShortcutAndFinish();
        }
    }

    @SuppressWarnings("deprecation")
    private void launchKeyguardConfirm(String title, String sub) {
        Intent confirm = PrivacyController.createApi29CredentialIntent(this, title, sub);
        if (confirm == null) {
            if (authRequestId > 0) {
                finishSensitiveBridge(!PrivacyController.isDeviceSecure(this));
            } else if (!PrivacyController.isDeviceSecure(this)) {
                PrivacyController.onLockScreenUnlocked(this);
                replayPendingShortcutAndFinish();
            }
            return;
        }
        authInFlight = true;
        keyguardInFlight = true;
        try {
            startActivityForResult(confirm, REQ_KEYGUARD_CONFIRM);
        } catch (Throwable t) {
            authInFlight = false;
            keyguardInFlight = false;
            if (authRequestId > 0) {
                finishSensitiveBridge(false);
            } else if (statusView != null) {
                statusView.setText(I18n.t(S.privacy_auth_failed_retry));
                statusView.setTextColor(p.danger);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_KEYGUARD_CONFIRM) return;
        authInFlight = false;
        keyguardInFlight = false;
        if (authRequestId > 0) {
            finishSensitiveBridge(resultCode == RESULT_OK);
            return;
        }
        if (resultCode == RESULT_OK) {
            PrivacyController.onLockScreenUnlocked(this);
            replayPendingShortcutAndFinish();
        } else if (statusView != null) {
            statusView.setText(I18n.t(S.privacy_auth_failed_retry));
            statusView.setTextColor(p.textSecondary);
        }
    }

    private void finishSensitiveBridge(boolean success) {
        if (!authResultDelivered) {
            authResultDelivered = true;
            PrivacyController.completePendingSensitiveAuth(authRequestId, success);
        }
        finishWithoutAnim();
    }

    private void replayPendingShortcutAndFinish() {
        Intent replay = buildValidatedShortcutReplay(pendingShortcutIntent);
        pendingShortcutIntent = null;
        if (replay != null) {
            PrivacyController.beginExternalIntentGrace(3_000L);
            try {
                startActivity(replay);
            } catch (Throwable ignored) {
                PrivacyController.clearExternalIntentGrace();
            }
        }
        finishWithoutAnim();
    }

    /** Rebuilds a safe internal Intent targeting only {@link ShortcutLaunchActivity}. */
    private Intent buildValidatedShortcutReplay(Intent raw) {
        if (raw == null) return null;
        Intent safe = new Intent(this, ShortcutLaunchActivity.class);
        if (raw.getAction() != null) safe.setAction(raw.getAction());
        if (raw.getData() != null) safe.setData(raw.getData());
        if (raw.hasExtra(ShortcutLaunchActivity.EXTRA_INSTANCE_ID)) {
            safe.putExtra(ShortcutLaunchActivity.EXTRA_INSTANCE_ID,
                raw.getStringExtra(ShortcutLaunchActivity.EXTRA_INSTANCE_ID));
        }
        if (raw.hasExtra(ShortcutLaunchActivity.EXTRA_APP_KEY)) {
            safe.putExtra(ShortcutLaunchActivity.EXTRA_APP_KEY,
                raw.getStringExtra(ShortcutLaunchActivity.EXTRA_APP_KEY));
        }
        return safe;
    }

    private void finishWithoutAnim() {
        if (isFinishing() || isDestroyed()) return;
        finish();
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        } else {
            overridePendingTransitionLegacy();
        }
    }

    @SuppressWarnings("deprecation")
    private void overridePendingTransitionLegacy() {
        overridePendingTransition(0, 0);
    }

    private void cancelActivePrompt() {
        CancellationSignal c = activeCancel;
        activeCancel = null;
        if (c != null) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
    }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null || isDestroyed()) return;
        OnBackInvokedCallback cb = this::handleBack;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        backCb = cb;
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb == null) return;
        try {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb);
        } catch (Throwable ignored) {}
        backCb = null;
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (authRequestId > 0) {
            finishSensitiveBridge(false);
            return;
        }
        moveTaskToBack(true);
    }

    private int dp(float v) {
        return UiKit.dp(this, v);
    }
}
