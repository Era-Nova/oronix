package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.ui.LogActivity;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * UI components for rc=137 SIGKILL diagnosis, battery whitelist guidance,
 * operation error diagnosis routing, and the Settings -> Reliability section.
 */
public final class ReliabilityUi {
    private static final long HEAVY_WARN_COOLDOWN_MS = 60_000L;
    private static final AtomicLong LAST_HEAVY_WARN_MS = new AtomicLong(0L);

    private ReliabilityUi() {}

    public static String verdictTitle(ReliabilityLogic.Diagnosis diag, ReliabilityLogic.AppExitHint hint) {
        return I18n.t(verdictCopyId(diag, hint, false));
    }

    private static int verdictCopyId(ReliabilityLogic.Diagnosis diag, ReliabilityLogic.AppExitHint hint, boolean explain) {
        if (hint != null) {
            switch (hint) {
                case OOM: return explain ? S.rel_diag_explain_app_oom : S.rel_verdict_app_oom;
                case BATTERY_OR_FREEZER:
                    if (diag != null && diag.confidence == ReliabilityLogic.Confidence.LOW) {
                        break;
                    }
                    return explain ? S.rel_diag_explain_app_battery : S.rel_verdict_app_battery;
                case OEM_BG_KILL: return explain ? S.rel_diag_explain_app_oem_bg : S.rel_verdict_app_oem_bg;
                case OEM_WAKELOCK_KILL: return explain ? S.rel_diag_explain_app_oem_wakelock : S.rel_verdict_app_oem_wakelock;
                case OEM_SWIPE_FORCE_STOP: return explain ? S.rel_diag_explain_app_oem_swipe : S.rel_verdict_app_oem_swipe;
                default: break;
            }
        }
        if (diag == null) return explain ? S.rel_diag_explain_unknown : S.rel_verdict_unknown;
        switch (diag.verdict) {
            case PHANTOM_PROCESS_LIKELY: return explain ? S.rel_diag_explain_phantom : S.rel_verdict_phantom;
            case OOM_LMKD_LIKELY: return explain ? S.rel_diag_explain_oom : S.rel_verdict_oom;
            case OEM_BG_KILL: return explain ? S.rel_diag_explain_app_oem_bg : S.rel_verdict_app_oem_bg;
            case OEM_WAKELOCK_KILL: return explain ? S.rel_diag_explain_app_oem_wakelock : S.rel_verdict_app_oem_wakelock;
            case OEM_SWIPE_FORCE_STOP: return explain ? S.rel_diag_explain_app_oem_swipe : S.rel_verdict_app_oem_swipe;
            default: return explain ? S.rel_diag_explain_unknown : S.rel_verdict_unknown;
        }
    }

    static String terminalBannerText(ReliabilityMonitor.Incident inc) {
        if (inc == null || inc.diagnosis == null) return I18n.t(S.rel_banner_term_unknown);
        switch (inc.diagnosis.verdict) {
            case PHANTOM_PROCESS_LIKELY: return I18n.t(S.rel_banner_term_phantom);
            case OOM_LMKD_LIKELY: return I18n.t(S.rel_banner_term_oom);
            default: return I18n.t(S.rel_banner_term_unknown);
        }
    }

    public static String phantomShortStatusLabel(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) {
            return computeHealthBadgeLabel(ReliabilityMonitor.sampleComputeHealth(ctx));
        }
        int st = ReliabilityMonitor.readPhantomMonitorSetting(ctx);
        if (st == ReliabilityLogic.PHANTOM_SETTING_DISABLED) return I18n.t(S.rel_phantom_status_off);
        if (st == ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT) return I18n.t(S.rel_phantom_status_on);
        return I18n.t(S.rel_phantom_status_unknown, Build.VERSION.SDK_INT);
    }

    static String thermalStatusLabel(int thermalStatus) {
        switch (thermalStatus) {
            case ReliabilityLogic.THERMAL_NONE: return I18n.t(S.rel_thermal_none);
            case ReliabilityLogic.THERMAL_LIGHT: return I18n.t(S.rel_thermal_light);
            case ReliabilityLogic.THERMAL_MODERATE: return I18n.t(S.rel_thermal_moderate);
            case ReliabilityLogic.THERMAL_SEVERE: return I18n.t(S.rel_thermal_severe);
            case ReliabilityLogic.THERMAL_CRITICAL:
            case ReliabilityLogic.THERMAL_EMERGENCY:
            case ReliabilityLogic.THERMAL_SHUTDOWN: return I18n.t(S.rel_thermal_critical);
            default: return I18n.t(S.rel_thermal_unknown);
        }
    }

    static String computeHealthBadgeLabel(ReliabilityLogic.ComputeStatus st) {
        ReliabilityLogic.ComputeHealth lvl = st != null ? st.level : ReliabilityLogic.ComputeHealth.OK;
        switch (lvl) {
            case LOW_RAM: return I18n.t(S.rel_health_low_ram);
            case THROTTLING: return I18n.t(S.rel_health_throttling);
            case WARM: return I18n.t(S.rel_health_warm);
            default: return I18n.t(S.rel_health_ok);
        }
    }

    public static LinearLayout computeHealthPill(Context ctx, UiKit.Palette p, ReliabilityLogic.ComputeStatus st) {
        ReliabilityLogic.ComputeHealth lvl = st != null ? st.level : ReliabilityLogic.ComputeHealth.OK;
        int bg, fg;
        if (lvl == ReliabilityLogic.ComputeHealth.LOW_RAM || lvl == ReliabilityLogic.ComputeHealth.THROTTLING) {
            bg = p.dangerSoft; fg = p.danger;
        } else if (lvl == ReliabilityLogic.ComputeHealth.WARM) {
            bg = p.amberSoft;
            fg = p.amberText;
        } else {
            bg = p.greenPill; fg = p.greenPillText;
        }
        return UiKit.pill(ctx, computeHealthBadgeLabel(st), bg, fg, 0, 22, 11f, 999f);
    }

    static void maybeWarnHeavyWorkload(Context ctx) {
        Context c = ctx.getApplicationContext();
        if (c == null) return;
        ReliabilityLogic.ComputeStatus st = ReliabilityMonitor.sampleComputeHealth(c);
        if (st == null || !st.shouldWarn()) return;
        long now = SystemClock.elapsedRealtime();
        long prev = LAST_HEAVY_WARN_MS.get();
        if (prev > 0L && (now - prev) < HEAVY_WARN_COOLDOWN_MS) return;
        if (!LAST_HEAVY_WARN_MS.compareAndSet(prev, now)) return;

        final String msg;
        if (st.lowRam) {
            String free = st.availMemBytes > 0L ? InstanceStore.formatBytes(st.availMemBytes) : "?";
            msg = I18n.t(st.thermalThrottling ? S.rel_warn_low_ram_and_thermal : S.rel_warn_low_ram, free);
        } else {
            msg = I18n.t(S.rel_warn_thermal_throttling);
        }
        c.getMainExecutor().execute(() -> {
            try {
                Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {}
        });
    }

    public static String formatComputeHealthSummary(ReliabilityLogic.ComputeStatus st, boolean compact) {
        String ramPart;
        if (st != null && st.availMemBytes > 0L) {
            ramPart = (!compact && st.totalMemBytes > 0L)
                ? I18n.t(S.rel_health_ram_of_total,
                    InstanceStore.formatBytes(st.availMemBytes), InstanceStore.formatBytes(st.totalMemBytes))
                : I18n.t(S.rel_health_ram_free, InstanceStore.formatBytes(st.availMemBytes));
        } else {
            ramPart = I18n.t(S.rel_health_ram_unknown);
        }
        if (st != null && st.thermalStatus >= 0) {
            return ramPart + " · " + I18n.t(S.rel_health_thermal, thermalStatusLabel(st.thermalStatus));
        }
        return ramPart;
    }

    public static String wakeLockShortStatus(boolean enabled, boolean held) {
        if (!enabled) return I18n.t(S.rel_wakelock_short_off);
        return I18n.t(held ? S.rel_wakelock_short_active : S.rel_wakelock_short_standby);
    }

    public static GuestCommandRunner.GuestCommandException findGuestCommandException(Throwable t) {
        int depth = 0;
        for (Throwable cur = t; cur != null && depth++ < 8; cur = cur.getCause()) {
            if (cur instanceof GuestCommandRunner.GuestCommandException) {
                return (GuestCommandRunner.GuestCommandException) cur;
            }
        }
        return null;
    }

    /* ======================== HOME CARDS ======================== */

    public static boolean maybeAddIncidentCard(Activity act, UiKit.Palette p, LinearLayout col, Runnable onChanged) {
        ReliabilityMonitor.Incident inc = actionableIncident();
        if (inc == null) return false;
        col.addView(UiKit.actionCard(act, p, p.danger, 0, 0,
            verdictTitle(inc.diagnosis, inc.appExitHint),
            I18n.t(inc.isAppPostMortem() ? S.rel_home_postmortem_badge : S.rel_home_incident_badge),
            p.dangerSoft, p.danger,
            I18n.t(S.rel_home_incident_sub, inc.sourceLabel, inc.diagnosis.telemetrySummary),
            I18n.t(S.rel_btn_diagnose_fix), R.drawable.ic_shield, () -> showSigkillDialog(act, p, inc, onChanged),
            I18n.t(S.rel_btn_dismiss), () -> {
                ReliabilityMonitor.acknowledgeIncident(inc.id);
                if (onChanged != null) onChanged.run();
            }), UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddBatteryGuide(Activity act, UiKit.Palette p, LinearLayout col,
                                               int instanceCount, int runningCount,
                                               boolean hasStorageGuide, boolean hasTurnipGuide,
                                               Runnable onOpenSettings, Runnable onDismissed) {
        if (!ReliabilityLogic.shouldShowBatteryGuide(
                SystemSettingsIntents.isIgnoringBatteryOptimizations(act),
                PrefsStore.isBatteryHintDismissed(act),
                instanceCount, runningCount, hasStorageGuide, hasTurnipGuide)) {
            return false;
        }
        col.addView(UiKit.actionCard(act, p, 0, 0, 0,
            I18n.t(S.rel_battery_guide_title), I18n.t(S.rel_battery_guide_badge),
            p.accentSoft, p.accentText, I18n.t(S.rel_battery_guide_msg),
            I18n.t(S.main_go_enable), R.drawable.ic_shield, () -> {
                if (onOpenSettings != null) onOpenSettings.run();
                else SystemSettingsIntents.openBatteryOptimizationSettings(act);
            },
            I18n.t(S.main_not_now), () -> {
                PrefsStore.setBatteryHintDismissed(act, true);
                if (onDismissed != null) onDismissed.run();
            }), UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    /* ======================== DIAGNOSIS & ERROR DIALOGS ======================== */

    public static void showSigkillDialog(Activity act, UiKit.Palette p, ReliabilityMonitor.Incident inc) {
        showSigkillDialog(act, p, inc, null);
    }

    static void showSigkillDialog(Activity act, UiKit.Palette p, ReliabilityMonitor.Incident inc,
                                  Runnable onDismiss) {
        if (isDead(act) || inc == null || inc.diagnosis == null) return;
        ReliabilityLogic.Diagnosis diag = inc.diagnosis;
        LinearLayout body = vBox(act);

        /* Verdict & confidence header */
        LinearLayout verdictBox = vBox(act);
        verdictBox.setBackground(UiKit.roundRect(act, p.bg, 14f));
        int vp = dp(act, 12);
        verdictBox.setPadding(vp, vp, vp, vp);

        LinearLayout vHead = UiKit.buttonRow(act);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vlp.setMarginEnd(dp(act, 6));
        vHead.addView(UiKit.text(act, verdictTitle(diag, inc.appExitHint), 14.5f, p.textPrimary, UiKit.SANS_BOLD), vlp);

        int confBg, confFg, confStr;
        if (diag.confidence == ReliabilityLogic.Confidence.HIGH) {
            confBg = p.dangerSoft; confFg = p.danger; confStr = S.rel_confidence_high;
        } else if (diag.confidence == ReliabilityLogic.Confidence.MEDIUM) {
            confBg = p.accentSoft; confFg = p.accentText; confStr = S.rel_confidence_medium;
        } else {
            confBg = p.surfaceMuted; confFg = p.textSecondary; confStr = S.rel_confidence_low;
        }
        vHead.addView(UiKit.pill(act, I18n.t(confStr), confBg, confFg, 0, 20, 10.5f, 999f));
        verdictBox.addView(vHead);

        if (!inc.sourceLabel.isEmpty()) {
            TextView srcTv = UiKit.text(act, I18n.t(S.rel_diag_sub_source, inc.sourceLabel),
                12f, p.textTertiary, UiKit.SANS_MED);
            srcTv.setPadding(0, dp(act, 4), 0, 0);
            verdictBox.addView(srcTv);
        }

        TextView expTv = UiKit.text(act, I18n.t(verdictCopyId(diag, inc.appExitHint, true)),
            13f, p.textSecondary, UiKit.SANS);
        expTv.setLineSpacing(dp(act, 2), 1f);
        expTv.setPadding(0, dp(act, 6), 0, 0);
        verdictBox.addView(expTv);
        body.addView(verdictBox, UiKit.lpMatchWrap(act, 0, 10));

        /* Actionable Fixes (decoupled from verdict) */
        boolean showOemBgFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_BG_KILL
            || diag.verdict == ReliabilityLogic.Verdict.OEM_BG_KILL;
        boolean showOemWakeLockFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL
            || diag.verdict == ReliabilityLogic.Verdict.OEM_WAKELOCK_KILL;
        boolean showOemSwipeFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP
            || diag.verdict == ReliabilityLogic.Verdict.OEM_SWIPE_FORCE_STOP;
        if (showOemBgFix || showOemWakeLockFix || showOemSwipeFix
                || diag.showPhantomFix || diag.showBatteryOptFix || diag.showOomTips) {
            TextView secAct = UiKit.text(act, I18n.t(S.rel_diag_sec_actions),
                12.5f, p.textSecondary, UiKit.SANS_BOLD);
            secAct.setPadding(dp(act, 2), dp(act, 2), dp(act, 2), dp(act, 6));
            body.addView(secAct);
        }

        View.OnClickListener openAppInfo = v -> openAppInfoSettings(act);
        String appInfoLbl = I18n.t(S.rel_btn_open_app_info);
        if (showOemBgFix) {
            addActionCard(act, p, body, S.rel_diag_fix_oem_bg_title, S.rel_diag_fix_oem_bg_sub, appInfoLbl, openAppInfo);
        }
        if (showOemWakeLockFix) {
            addActionCard(act, p, body, S.rel_diag_fix_oem_wakelock_title, S.rel_diag_fix_oem_wakelock_sub, appInfoLbl, openAppInfo);
        }
        if (showOemSwipeFix) {
            addActionCard(act, p, body, S.rel_diag_fix_oem_swipe_title, S.rel_diag_fix_oem_swipe_sub, appInfoLbl, openAppInfo);
        }
        if (diag.showPhantomFix) {
            LinearLayout card = addActionCard(act, p, body, S.rel_diag_fix_phantom_title,
                diag.useLegacyApi31Adb ? S.rel_diag_fix_phantom_sub_31 : S.rel_diag_fix_phantom_sub_32, null, null);
            int cmdSdk = Build.VERSION.SDK_INT >= 31 ? Build.VERSION.SDK_INT : 32;
            String adbCmd = ReliabilityLogic.adbPhantomFixCommand(cmdSdk);
            if (!adbCmd.isEmpty()) {
                card.addView(monoBox(act, adbCmd, 11.5f, p.textPrimary, p.surface, 8f, 8, 6),
                    UiKit.lpMatchWrap(act, 8, 0));
            }
            addAdbButtonsRow(act, p, card, !diag.useLegacyApi31Adb, true, cmdSdk, 10);
        }
        if (diag.showBatteryOptFix) {
            addActionCard(act, p, body, S.rel_diag_fix_battery_title, S.rel_diag_fix_battery_sub,
                I18n.t(S.rel_btn_open_battery), v -> SystemSettingsIntents.openBatteryOptimizationSettings(act));
        }
        if (diag.showOomTips) {
            addActionCard(act, p, body, S.rel_diag_fix_oom_title, S.rel_diag_fix_oom_sub, null, null);
        }

        /* Telemetry footer */
        TextView telHdr = UiKit.text(act, I18n.t(S.rel_diag_sec_telemetry), 12f, p.textTertiary, UiKit.SANS_MED);
        telHdr.setPadding(dp(act, 2), dp(act, 4), dp(act, 2), dp(act, 4));
        body.addView(telHdr);

        boolean noteAlreadyInSummary = !inc.detailNote.isEmpty()
            && diag.telemetrySummary.endsWith("exitDesc=" + inc.detailNote);
        String telText = (inc.detailNote.isEmpty() || noteAlreadyInSummary) ? diag.telemetrySummary
            : (diag.telemetrySummary.isEmpty() ? inc.detailNote : diag.telemetrySummary + "\n\n" + inc.detailNote);
        body.addView(monoBox(act, telText, 11f, p.textSecondary, p.bg, 10f, 10, 8), UiKit.lpMatchWrap(act, 0, 0));

        UiKit.StyledDialog sd = scrollDialog(act, p,
            I18n.t(inc.isAppPostMortem() ? S.rel_diag_postmortem_title : S.rel_diag_dialog_title), body, 0.65f);
        sd.addAction(I18n.t(S.rel_btn_open_reliability), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
            sd.dismiss();
            act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_RELIABILITY));
        });
        sd.addPrimaryAction(p, I18n.t(S.common_close), () -> {
            ReliabilityMonitor.acknowledgeIncident(inc.id);
            sd.dismiss();
            if (onDismiss != null) onDismiss.run();
        });
        sd.show();
    }

    public static void showOperationErrorDialog(Activity act, UiKit.Palette p, String title,
                                                Throwable error, Runnable onDismiss) {
        if (isDead(act)) return;
        String msg = (error != null && error.getMessage() != null && !error.getMessage().isEmpty())
            ? error.getMessage()
            : (error != null ? error.toString() : I18n.t(S.tapply_unknown_error));

        GuestCommandRunner.GuestCommandException gce = findGuestCommandException(error);
        boolean isSigkill = gce != null && gce.exitCode == 137
            && (gce.diagnosis == null || gce.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED);

        LinearLayout body = vBox(act);
        TextView msgTv = UiKit.text(act, msg, 13.5f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(act, 2.5f), 1f);
        body.addView(msgTv);

        ReliabilityMonitor.Incident sigInc = null;
        if (isSigkill) {
            sigInc = gce.incident;
            if (sigInc == null && gce.diagnosis != null) {
                sigInc = new ReliabilityMonitor.Incident(0L, System.currentTimeMillis(),
                    "guest", "", 137, true, gce.diagnosis, ReliabilityLogic.AppExitHint.NONE, msg);
            }
            if (sigInc == null) sigInc = ReliabilityMonitor.findRecentIncident(null, 15_000L);
            if (sigInc != null) {
                TextView hintTv = UiKit.text(act,
                    I18n.t(S.rel_op_err_sigkill_hint, verdictTitle(sigInc.diagnosis, sigInc.appExitHint)),
                    13f, p.danger, UiKit.SANS_MED);
                hintTv.setBackground(UiKit.roundRect(act, p.dangerSoft, 10f));
                hintTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
                body.addView(hintTv, UiKit.lpMatchWrap(act, 10, 0));
            }
        }

        UiKit.StyledDialog sd = scrollDialog(act, p, title, body, 0.55f);
        if (onDismiss != null) sd.dialog.setCancelable(false);
        final ReliabilityMonitor.Incident finalInc = sigInc;
        if (finalInc != null) {
            sd.addDangerAction(p, I18n.t(S.rel_btn_diagnose_fix), () -> {
                sd.dismiss();
                showSigkillDialog(act, p, finalInc, onDismiss);
            });
        }
        sd.addPrimaryAction(p, I18n.t(S.common_ok), () -> {
            sd.dismiss();
            if (onDismiss != null) onDismiss.run();
        });
        sd.show();
    }

    /* ======================== SETTINGS -> RELIABILITY SECTION ======================== */

    public static void renderReliabilitySection(Activity act, UiKit.Palette p, UiKit.SubPage page, Runnable onRefresh) {
        page.setTitle(I18n.t(S.rel_page_title));
        page.setSubtitle(I18n.t(S.rel_page_sub));

        int sdk = Build.VERSION.SDK_INT;
        int setting = ReliabilityMonitor.readPhantomMonitorSetting(act);
        FormBuilder fb = FormBuilder.into(act, p, page.col);

        /* 1. Phantom Process Limit & Live Process Count */
        fb.section(I18n.t(S.rel_sec_phantom), card -> {
            String stLabel, stSub;
            int pillBg, pillFg;
            if (sdk < 31 || setting == ReliabilityLogic.PHANTOM_SETTING_DISABLED) {
                stLabel = I18n.t(S.rel_phantom_status_off);
                stSub = I18n.t(sdk < 31 ? S.rel_phantom_status_sub_legacy : S.rel_phantom_status_sub_off);
                pillBg = p.greenPill; pillFg = p.greenPillText;
            } else if (sdk == 31 || setting == ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT) {
                stLabel = sdk == 31 ? I18n.t(S.rel_phantom_status_unknown, sdk) : I18n.t(S.rel_phantom_status_on);
                stSub = I18n.t(sdk == 31 ? S.rel_phantom_status_sub_api31 : S.rel_phantom_status_sub_on);
                pillBg = p.dangerSoft; pillFg = p.danger;
            } else {
                stLabel = I18n.t(S.rel_phantom_status_unknown, sdk);
                stSub = I18n.t(S.rel_phantom_status_sub_on);
                pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            }
            card.info(I18n.t(S.rel_phantom_status_title), stSub, statusPill(act, stLabel, pillBg, pillFg));

            final boolean capActive = ReliabilityLogic.isPhantomCapEnforced(sdk, setting);
            int liveProcs = ReliabilityMonitor.latestChildProcessCount();
            int peakProcs = Math.max(liveProcs, ReliabilityMonitor.recentPeakChildProcs());
            LinearLayout procPill = statusPill(act, "", p.surfaceMuted, p.textSecondary);
            LinearLayout procRow = UiKit.settingsRow(act, p, I18n.t(S.rel_procs_live_title), " ", procPill, null);
            bindProcMetrics(act, p, capActive, procRow, procPill, liveProcs, peakProcs);
            card.custom(procRow);
            ReliabilityMonitor.sampleChildProcessCountAsync(act, (freshLive, freshPeak) -> {
                if (!isDead(act)) bindProcMetrics(act, p, capActive, procRow, procPill, freshLive, freshPeak);
            });

            if (sdk >= 31) {
                LinearLayout actionsBox = vBox(act);
                actionsBox.setPadding(dp(act, 18), dp(act, 12), dp(act, 16), dp(act, 14));
                actionsBox.addView(UiKit.text(act, I18n.t(S.rel_adb_cmd_label, sdk),
                    12f, p.textSecondary, UiKit.SANS_MED));
                actionsBox.addView(monoBox(act, ReliabilityLogic.adbPhantomFixCommand(sdk),
                    12f, p.textPrimary, p.bg, 10f, 10, 8), UiKit.lpMatchWrap(act, 6, 12));
                addAdbButtonsRow(act, p, actionsBox, sdk >= 32, false, sdk, 0);
                card.custom(actionsBox);
            }
        });

        /* 2. Battery Optimization & OEM Autostart */
        boolean battIgnored = SystemSettingsIntents.isIgnoringBatteryOptimizations(act);
        boolean keepAwake = PrefsStore.isKeepCpuAwakeEnabled(act);
        String wakeSub = formatWakeLockSubtitle(keepAwake);
        ReliabilityLogic.ComputeStatus health = ReliabilityMonitor.sampleComputeHealth(act);
        fb.section(I18n.t(S.rel_sec_battery), card -> card
                .row(I18n.t(S.rel_set_battery_title),
                    I18n.t(battIgnored ? S.rel_set_battery_on : S.rel_set_battery_off),
                    statusPill(act, I18n.t(battIgnored ? S.rel_battery_unrestricted : S.rel_battery_optimized),
                        battIgnored ? p.greenPill : p.dangerSoft, battIgnored ? p.greenPillText : p.danger),
                    () -> SystemSettingsIntents.openBatteryOptimizationSettings(act))
                .toggle(I18n.t(S.rel_wakelock_title), wakeSub, keepAwake, (row, on) -> {
                    LinuxService.setKeepCpuAwakeEnabled(act, on);
                    row.setSubtitle(formatWakeLockSubtitle(on));
                })
                .row(I18n.t(S.rel_health_title), formatComputeHealthSummary(health, false),
                    computeHealthPill(act, p, health), onRefresh))
            .footer(I18n.t(S.rel_oem_footer));

        /* 3. Diagnostics Report */
        fb.section(I18n.t(S.rel_sec_diagnostics), card -> {
            LinearLayout diagBox = vBox(act);
            diagBox.setPadding(dp(act, 18), dp(act, 14), dp(act, 16), dp(act, 14));
            diagBox.addView(UiKit.text(act, I18n.t(S.rel_diag_card_title), 15f, p.textPrimary, UiKit.SANS_BOLD));
            TextView diagSub = UiKit.text(act, I18n.t(S.rel_diag_card_sub), 12.5f, p.textSecondary, UiKit.SANS);
            diagSub.setLineSpacing(dp(act, 2), 1f);
            diagSub.setPadding(0, dp(act, 5), 0, dp(act, 12));
            diagBox.addView(diagSub);

            HorizontalScrollView diagScroll = new HorizontalScrollView(act);
            diagScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout diagBtns = UiKit.buttonRow(act);
            LinearLayout copyDiagBtn = UiKit.tonalButton(act, I18n.t(S.rel_diag_btn_copy), R.drawable.ic_copy,
                p.accentSoft, p.accentText, p.accentPressed);
            copyDiagBtn.setOnClickListener(v -> DiagnosticsCollector.copyToClipboardAsync(act));
            LinearLayout exportDiagBtn = UiKit.tonalButton(act, I18n.t(S.rel_diag_btn_export), R.drawable.ic_download,
                p.surfaceMuted, p.textPrimary, p.surfacePressed);
            exportDiagBtn.setOnClickListener(v -> act.startActivity(LogActivity.exportDiagnosticsIntent(act)));
            diagBtns.addView(copyDiagBtn);
            diagBtns.addView(exportDiagBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
            diagScroll.addView(diagBtns);
            diagBox.addView(diagScroll);
            card.custom(diagBox, false);
        });

        /* 4. Latest Kill Incident (if any) */
        ReliabilityMonitor.Incident latest = actionableIncident();
        if (latest != null) {
            fb.section(I18n.t(S.rel_sec_latest_incident), card -> card.nav(
                verdictTitle(latest.diagnosis, latest.appExitHint),
                I18n.t(S.rel_latest_incident_row_sub),
                () -> showSigkillDialog(act, p, latest, onRefresh)));
        }
    }

    private static String formatWakeLockSubtitle(boolean keepAwake) {
        if (!keepAwake) return I18n.t(S.rel_wakelock_sub_off);
        return I18n.t(WakeLockController.isCpuWakeLockHeld() ? S.rel_wakelock_sub_active : S.rel_wakelock_sub_standby);
    }

    static void openDeveloperOptionsOrGuide(Activity act, UiKit.Palette p) {
        if (isDead(act)) return;
        if (ReliabilityMonitor.isDeveloperOptionsEnabled(act)) {
            try {
                act.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                return;
            } catch (Throwable ignored) {}
        }
        TextView msg = UiKit.text(act, I18n.t(S.rel_dev_opts_disabled_msg), 14f, p.textSecondary, UiKit.SANS);
        msg.setLineSpacing(dp(act, 3), 1f);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.rel_dev_opts_disabled_title), msg);
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.rel_dev_opts_open_about), () -> {
            sd.dismiss();
            try {
                act.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
            } catch (Throwable t) {
                try {
                    act.startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (Throwable ignored) {
                    Toast.makeText(act, I18n.t(S.rel_dev_opts_open_failed), Toast.LENGTH_LONG).show();
                }
            }
        });
        sd.show();
    }

    static void copyAdbCommand(Activity act, int sdkInt) {
        if (act == null) return;
        String cmd = ReliabilityLogic.adbPhantomFixCommand(sdkInt);
        if (cmd.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Oronix ADB", cmd));
            Toast.makeText(act, I18n.t(S.rel_adb_copied_toast), Toast.LENGTH_SHORT).show();
        }
    }

    private static void openAppInfoSettings(Activity act) {
        if (act == null) return;
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + act.getPackageName())));
            return;
        } catch (Throwable ignored) {}
        SystemSettingsIntents.openBatteryOptimizationSettings(act);
    }

    /* ======================== PRIVATE UI HELPERS ======================== */

    private static boolean isDead(Activity act) {
        return act == null || act.isFinishing() || act.isDestroyed();
    }

    private static ReliabilityMonitor.Incident actionableIncident() {
        ReliabilityMonitor.Incident inc = ReliabilityMonitor.latestIncident();
        return (inc != null && inc.diagnosis != null
                && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) ? inc : null;
    }

    private static LinearLayout vBox(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private static LinearLayout statusPill(Context ctx, String label, int bg, int fg) {
        return UiKit.pill(ctx, label, bg, fg, 0, 24, 11.5f, 999f);
    }

    private static TextView monoBox(Context ctx, String text, float sp, int fg, int bg,
                                    float radiusDp, int padHDp, int padVDp) {
        TextView tv = UiKit.text(ctx, text, sp, fg, Typeface.MONOSPACE);
        tv.setBackground(UiKit.roundRect(ctx, bg, radiusDp));
        tv.setPadding(dp(ctx, padHDp), dp(ctx, padVDp), dp(ctx, padHDp), dp(ctx, padVDp));
        return tv;
    }

    private static UiKit.StyledDialog scrollDialog(Activity act, UiKit.Palette p, String title,
                                                   View body, float maxFraction) {
        ScrollView sv = UiKit.cappedScrollView(act, maxFraction);
        sv.addView(body);
        return UiKit.styledDialog(act, p, title, sv);
    }

    private static LinearLayout addActionCard(Activity act, UiKit.Palette p, LinearLayout parent,
                                              int titleId, int descId,
                                              String btnLabel, View.OnClickListener onBtn) {
        LinearLayout card = vBox(act);
        card.setBackground(UiKit.roundRect(act, p.bg, 12f));
        card.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        card.addView(UiKit.text(act, I18n.t(titleId), 13.5f, p.textPrimary, UiKit.SANS_BOLD));
        TextView tv = UiKit.text(act, I18n.t(descId), 12.5f, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(act, 2), 1f);
        tv.setPadding(0, dp(act, 4), 0, 0);
        card.addView(tv);
        if (btnLabel != null && onBtn != null) {
            LinearLayout btn = UiKit.compactTonalButton(act, btnLabel, 0, p.accentSoft, p.accentText, p.accentPressed);
            btn.setOnClickListener(onBtn);
            card.addView(btn, UiKit.lpWrap(act, 0, 10, 0, 0));
        }
        parent.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        return card;
    }

    private static void addAdbButtonsRow(Activity act, UiKit.Palette p, LinearLayout parent,
                                         boolean showDevOpts, boolean compact, int cmdSdk, int topMarginDp) {
        LinearLayout row = UiKit.buttonRow(act);
        if (showDevOpts) {
            LinearLayout devBtn = compact
                ? UiKit.compactTonalButton(act, I18n.t(S.rel_btn_open_dev_opts), 0, p.accentSoft, p.accentText, p.accentPressed)
                : UiKit.tonalButton(act, I18n.t(S.rel_btn_open_dev_opts), 0, p.accentSoft, p.accentText, p.accentPressed);
            devBtn.setOnClickListener(v -> openDeveloperOptionsOrGuide(act, p));
            row.addView(devBtn);
        }
        boolean copyPrimary = !compact && !showDevOpts;
        int copyBg = copyPrimary ? p.accentSoft : p.surfaceMuted;
        int copyFg = copyPrimary ? p.accentText : p.textPrimary;
        int copyRipple = copyPrimary ? p.accentPressed : p.surfacePressed;
        LinearLayout copyBtn = compact
            ? UiKit.compactTonalButton(act, I18n.t(S.rel_btn_copy_adb), 0, copyBg, copyFg, copyRipple)
            : UiKit.tonalButton(act, I18n.t(S.rel_btn_copy_adb), R.drawable.ic_copy, copyBg, copyFg, copyRipple);
        copyBtn.setOnClickListener(v -> copyAdbCommand(act, cmdSdk));
        row.addView(copyBtn, UiKit.lpWrap(act, row.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
        parent.addView(row, UiKit.lpMatchWrap(act, topMarginDp, 0));
    }

    private static void bindProcMetrics(Context ctx, UiKit.Palette p, boolean capActive,
                                        LinearLayout procRow, LinearLayout procPill, int live, int peak) {
        String liveStr = live >= 0 ? Integer.toString(live) : "?";
        String peakStr = peak >= 0 ? Integer.toString(peak) : "?";
        int bg = capActive
            ? (peak >= 24 ? p.dangerSoft : (peak >= 16 ? p.accentSoft : p.surfaceMuted))
            : p.surfaceMuted;
        int fg = capActive
            ? (peak >= 24 ? p.danger : (peak >= 16 ? p.accentText : p.textSecondary))
            : p.textSecondary;
        if (procRow.getChildAt(0) instanceof LinearLayout) {
            LinearLayout texts = (LinearLayout) procRow.getChildAt(0);
            if (texts.getChildCount() > 1 && texts.getChildAt(1) instanceof TextView) {
                ((TextView) texts.getChildAt(1)).setText(
                    I18n.t(capActive ? S.rel_procs_live_sub : S.rel_procs_live_sub_uncapped, liveStr, peakStr));
            }
        }
        procPill.setBackground(UiKit.roundRect(ctx, bg, 999f));
        if (procPill.getChildCount() > 0 && procPill.getChildAt(0) instanceof TextView) {
            TextView ptv = (TextView) procPill.getChildAt(0);
            ptv.setText(capActive ? (liveStr + " / " + ReliabilityLogic.PHANTOM_PROCESS_LIMIT) : liveStr);
            ptv.setTextColor(fg);
        }
    }

    private static int dp(Context ctx, float v) {
        return UiKit.dp(ctx, v);
    }
}
