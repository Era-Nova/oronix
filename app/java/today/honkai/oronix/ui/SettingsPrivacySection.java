package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.PrivacyModeLogic;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.widget.UiKit;

/**
 * Controller for {@link SettingsSectionActivity#SECTION_PRIVACY}:
 * two focused instant-save cards covering device-local App Lock (native biometrics / device
 * credential with relaxation & disable protection) and Screen & Data Protection (FLAG_SECURE,
 * notification redaction, locked SAF / export gating, and an honest threat-boundary footer).
 */
final class SettingsPrivacySection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;
    private boolean authInFlight;

    SettingsPrivacySection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    static String summary(Context ctx) {
        if (ctx == null) return I18n.t(S.privacy_summary_off);
        PrivacyModeLogic.SummaryState state = PrivacyModeLogic.classifySummary(
            PrefsStore.isPrivacyAppLockEnabled(ctx),
            PrivacyController.isDeviceSecure(ctx),
            PrefsStore.getPrivacyRelockTimeoutMs(ctx),
            PrefsStore.isPrivacyScreenSecureEnabled(ctx),
            PrefsStore.isPrivacyHideNotificationsEnabled(ctx));
        switch (state) {
            case LOCKED_IMMEDIATE:
                return I18n.t(S.privacy_summary_locked_immediate);
            case LOCKED_1M:
                return I18n.t(S.privacy_summary_locked_1m);
            case LOCKED_5M:
                return I18n.t(S.privacy_summary_locked_5m);
            case LOCKED_SCREEN_OFF:
                return I18n.t(S.privacy_summary_locked_screen_off);
            case NO_SCREEN_LOCK:
                return I18n.t(S.privacy_summary_no_lock);
            case SCREEN_PROTECTION:
                return I18n.t(S.privacy_summary_screen_protection);
            case HIDE_NOTIFICATIONS:
                return I18n.t(S.privacy_summary_hide_notif);
            case OFF:
            default:
                return I18n.t(S.privacy_summary_off);
        }
    }

    @Override
    public void onResume(String section) {
        Activity act = host.activity();
        PrivacyController.refreshPolicyFromPrefs(act);
        host.render();
    }

    @Override
    public void onDestroy(String section) {
        authInFlight = false;
    }

    @Override
    public void render(String section, FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.privacy_title));
        host.page().setSubtitle(null);

        boolean appLock = PrefsStore.isPrivacyAppLockEnabled(act);
        boolean deviceSecure = PrivacyController.isDeviceSecure(act);
        long timeoutMs = PrefsStore.getPrivacyRelockTimeoutMs(act);
        boolean lockScreenOff = PrefsStore.isPrivacyLockOnScreenOffEnabled(act);
        boolean screenSecure = PrefsStore.isPrivacyScreenSecureEnabled(act);
        boolean hideNotif = PrefsStore.isPrivacyHideNotificationsEnabled(act);
        boolean protectExports = PrefsStore.isPrivacyProtectExportsEnabled(act);

        /* Card 1: App Lock */
        form.section(I18n.t(S.privacy_sec_app_lock), 6, card -> {
            if (appLock && !deviceSecure) {
                card.custom(buildNoScreenLockBanner(act, p), true);
            }
            card.toggle(I18n.t(S.privacy_app_lock_title), I18n.t(S.privacy_app_lock_sub),
                appLock, (row, on) -> onAppLockToggled(act, p, row, on));
            if (appLock) {
                card.nav(I18n.t(S.privacy_timeout_title), null, timeoutLabel(timeoutMs),
                    () -> showTimeoutPicker(act, p, timeoutMs));
                card.toggle(I18n.t(S.privacy_lock_screen_off_title), null,
                    lockScreenOff, (row, on) -> onLockScreenOffToggled(act, row, on));
                if (deviceSecure) {
                    LinearLayout lockBtn = UiKit.compactTonalButton(act, I18n.t(S.privacy_lock_now_btn), 0,
                        p.accentSoft, p.accentText, p.accentPressed);
                    Runnable lockNow = () -> PrivacyController.lockNow(act);
                    lockBtn.setOnClickListener(v -> lockNow.run());
                    card.row(I18n.t(S.privacy_lock_now_title), null, lockBtn, lockNow);
                }
            }
        });

        /* Card 2: Screen & Data Protection */
        form.section(I18n.t(S.privacy_sec_protection), card -> card
            .toggle(I18n.t(S.privacy_screen_secure_title), I18n.t(S.privacy_screen_secure_sub),
                screenSecure, on -> {
                    PrefsStore.setPrivacyScreenSecureEnabled(act, on);
                    PrivacyController.refreshPolicyFromPrefs(act);
                    PrivacyController.syncActiveWindowsSecureFlag();
                    if (on && hasRunningLinuxOrDesktopWindows()) {
                        Toast.makeText(act, I18n.t(S.privacy_secure_reopen_toast), Toast.LENGTH_LONG).show();
                    }
                })
            .toggle(I18n.t(S.privacy_hide_notif_title), I18n.t(S.privacy_hide_notif_sub),
                hideNotif, on -> {
                    PrefsStore.setPrivacyHideNotificationsEnabled(act, on);
                    PrivacyController.refreshPolicyFromPrefs(act);
                })
            .toggle(I18n.t(S.privacy_protect_exports_title), I18n.t(S.privacy_protect_exports_sub),
                protectExports, (row, on) -> onProtectExportsToggled(act, row, on)))
            .footer(I18n.t(S.privacy_threat_footer));
    }

    private LinearLayout buildNoScreenLockBanner(Activity act, UiKit.Palette p) {
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(host.dpPx(14), host.dpPx(14), host.dpPx(14), host.dpPx(12));

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(UiKit.roundRectStroke(act, p.amberSoft, p.amberStroke, 1f, 14f));
        box.setPadding(host.dpPx(14), host.dpPx(12), host.dpPx(14), host.dpPx(12));

        TextView titleTv = UiKit.text(act, I18n.t(S.privacy_no_lock_banner_title), 14f, p.amberText, UiKit.SANS_BOLD);
        box.addView(titleTv);

        TextView msgTv = UiKit.text(act, I18n.t(S.privacy_no_lock_banner_msg), 12.5f, p.amberText, UiKit.SANS);
        msgTv.setLineSpacing(host.dpPx(2), 1f);
        msgTv.setPadding(0, host.dpPx(4), 0, host.dpPx(10));
        box.addView(msgTv);

        LinearLayout btn = UiKit.compactTonalButton(act, I18n.t(S.privacy_btn_security_settings), 0,
            p.surface, p.amberText, p.surfacePressed);
        btn.setOnClickListener(v -> SystemSettingsIntents.openSecuritySettings(act));
        box.addView(btn, UiKit.lpWrap(act, 0, 0, 0, 0));

        wrap.addView(box, UiKit.lpMatchWrap(act, 0, 0));
        return wrap;
    }

    private void onAppLockToggled(Activity act, UiKit.Palette p, UiKit.SettingsRowViews row, boolean on) {
        if (on) {
            /* Keep switch visually OFF until device security & authentication succeed. */
            row.setSwitchCheckedSilent(false);
            if (!PrivacyController.isDeviceSecure(act)) {
                UiKit.styledConfirmDialog(act, p,
                    I18n.t(S.privacy_no_lock_dialog_title),
                    I18n.t(S.privacy_no_lock_dialog_msg),
                    I18n.t(S.privacy_btn_security_settings),
                    false,
                    () -> SystemSettingsIntents.openSecuritySettings(act));
                return;
            }
            if (!PrivacyController.canAuthenticate(act)) {
                Toast.makeText(act, I18n.t(S.privacy_auth_unavailable_toast), Toast.LENGTH_LONG).show();
                return;
            }
            runProtectedChange(act, I18n.t(S.privacy_auth_enable_title), I18n.t(S.privacy_auth_enable_sub), () -> {
                PrefsStore.setPrivacyAppLockEnabled(act, true);
                PrivacyController.refreshPolicyFromPrefs(act);
                host.render();
            });
            return;
        }
        if (PrivacyController.isDeviceSecure(act)) {
            /* Keep switch visually ON until identity verification succeeds. */
            row.setSwitchCheckedSilent(true);
            runProtectedChange(act, I18n.t(S.privacy_auth_disable_title), I18n.t(S.privacy_auth_disable_sub), () -> {
                PrefsStore.setPrivacyAppLockEnabled(act, false);
                PrivacyController.refreshPolicyFromPrefs(act);
                host.render();
            });
            return;
        }
        PrefsStore.setPrivacyAppLockEnabled(act, false);
        PrivacyController.refreshPolicyFromPrefs(act);
        host.renderAfterSwitch();
    }

    private void showTimeoutPicker(Activity act, UiKit.Palette p, long curTimeout) {
        long normCur = PrivacyModeLogic.normalizeTimeoutMs(curTimeout);
        SelectionDialog.Builder b = SelectionDialog.builder(act, p, I18n.t(S.privacy_timeout_title))
            .selectedKey(Long.toString(normCur));
        for (long optMs : PrivacyModeLogic.RELOCK_TIMEOUT_OPTIONS) {
            b.addOption(Long.toString(optMs), timeoutLabel(optMs), null);
        }
        b.onSelect(opt -> {
            if (opt == null) return;
            long nextMs;
            try {
                nextMs = PrivacyModeLogic.normalizeTimeoutMs(Long.parseLong(opt.key));
            } catch (NumberFormatException ignored) {
                return;
            }
            if (nextMs == normCur) return;
            Runnable apply = () -> {
                PrefsStore.setPrivacyRelockTimeoutMs(act, nextMs);
                PrivacyController.refreshPolicyFromPrefs(act);
                host.render();
            };
            if (PrivacyModeLogic.isTimeoutRelaxed(normCur, nextMs) && PrivacyController.isDeviceSecure(act)) {
                runProtectedChange(act, I18n.t(S.privacy_auth_change_title),
                    I18n.t(S.privacy_auth_relax_timeout_sub), apply);
            } else {
                apply.run();
            }
        }).show();
    }

    private void onLockScreenOffToggled(Activity act, UiKit.SettingsRowViews row, boolean on) {
        if (!on && PrivacyController.isDeviceSecure(act)) {
            row.setSwitchCheckedSilent(true);
            runProtectedChange(act, I18n.t(S.privacy_auth_change_title),
                I18n.t(S.privacy_auth_disable_screen_off_sub), () -> {
                    PrefsStore.setPrivacyLockOnScreenOffEnabled(act, false);
                    PrivacyController.refreshPolicyFromPrefs(act);
                    if (row.isAttached()) row.setSwitchCheckedSilent(false);
                    else host.render();
                });
            return;
        }
        PrefsStore.setPrivacyLockOnScreenOffEnabled(act, on);
        PrivacyController.refreshPolicyFromPrefs(act);
    }

    private void onProtectExportsToggled(Activity act, UiKit.SettingsRowViews row, boolean on) {
        if (!on && PrefsStore.isPrivacyAppLockEnabled(act) && PrivacyController.isDeviceSecure(act)) {
            row.setSwitchCheckedSilent(true);
            runProtectedChange(act, I18n.t(S.privacy_auth_change_title),
                I18n.t(S.privacy_auth_disable_exports_sub), () -> {
                    PrefsStore.setPrivacyProtectExportsEnabled(act, false);
                    PrivacyController.refreshPolicyFromPrefs(act);
                    if (row.isAttached()) row.setSwitchCheckedSilent(false);
                    else host.render();
                });
            return;
        }
        PrefsStore.setPrivacyProtectExportsEnabled(act, on);
        PrivacyController.refreshPolicyFromPrefs(act);
    }

    private void runProtectedChange(Activity act, String title, String subtitle, Runnable onAuthed) {
        if (authInFlight) return;
        authInFlight = true;
        PrivacyController.requireSensitiveAuth(act, title, subtitle,
            () -> {
                authInFlight = false;
                if (!host.isAlive()) return;
                onAuthed.run();
            },
            () -> authInFlight = false);
    }

    private static boolean hasRunningLinuxOrDesktopWindows() {
        return WaylandServer.windowCount() > 0
            || WaylandWindowRegistry.isDesktopHostActive()
            || ExternalDisplayController.isProjecting();
    }

    private static String timeoutLabel(long timeoutMs) {
        long norm = PrivacyModeLogic.normalizeTimeoutMs(timeoutMs);
        if (norm == PrivacyModeLogic.TIMEOUT_IMMEDIATE) return I18n.t(S.privacy_timeout_immediate);
        if (norm == PrivacyModeLogic.TIMEOUT_5M) return I18n.t(S.privacy_timeout_5m);
        if (norm == PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY) return I18n.t(S.privacy_timeout_screen_off);
        return I18n.t(S.privacy_timeout_1m);
    }
}
