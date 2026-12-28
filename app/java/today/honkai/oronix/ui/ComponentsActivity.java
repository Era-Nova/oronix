package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.platform.CompanionApkInstaller;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.usb.UsbBridgeLogic;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.widget.UiKit;

/**
 * Unified Extensions & Core Components Hub backed by {@link UpdateHubStore}.
 * Presents available/skipped updates, official companion extensions (KeyBridge, UsbBridge, Oronix API),
 * core components (GPU drivers, Guest Base runtime, App Compatibility rules, Oronix host app),
 * and a quick link to update policy settings.
 */
public final class ComponentsActivity extends OronixActivity {
    private static final String FALLBACK_RELEASES_ORONIX = "https://github.com/Era-Nova/oronix/releases";
    private static final String FALLBACK_RELEASES_KEYBRIDGE = "https://github.com/Era-Nova/oronix-keyboard/releases";
    private static final String FALLBACK_RELEASES_USBBRIDGE = "https://github.com/Era-Nova/oronix-usbbridge/releases";
    private static final String FALLBACK_RELEASES_API = "https://github.com/Era-Nova/oronix-api/releases";

    public static Intent intent(Context ctx) {
        return new Intent(ctx, ComponentsActivity.class);
    }

    /** Localized display name for any canonical {@link UpdateManifestLogic} component ID. */
    public static String componentDisplayName(String id) {
        if (id == null) return "";
        switch (id) {
            case UpdateManifestLogic.ID_ORONIX:       return I18n.t(S.setsec_comp_oronix_title);
            case UpdateManifestLogic.ID_KEYBRIDGE:    return I18n.t(S.setsec_comp_kb_title);
            case UpdateManifestLogic.ID_USBBRIDGE:    return I18n.t(S.setsec_comp_usb_title);
            case UpdateManifestLogic.ID_API:          return I18n.t(S.setsec_comp_api_title);
            case UpdateManifestLogic.ID_GPU_DRIVER:   return I18n.t(S.main_set_gpu_drivers);
            case UpdateManifestLogic.ID_MANAGED_BASE:    return I18n.t(S.setsec_comp_base_title);
            case UpdateManifestLogic.ID_APP_COMPAT:      return I18n.t(S.setsec_comp_compat_title);
            case UpdateManifestLogic.ID_MIRRORS_CATALOG: return I18n.t(S.mirror_catalog_sec);
            default:                                     return id;
        }
    }

    /** Concise combined Host + Guest GPU summary formatted purely from off-thread {@link UpdateHubStore.HubSnapshot}. */
    public static String gpuRowSummary(UpdateHubStore.HubSnapshot snap) {
        if (snap == null || snap.gpuSummary == null) {
            return "Turnip / PanVK / System Vulkan";
        }
        UpdateHubStore.GpuSummaryInfo g = snap.gpuSummary;
        String hostPart;
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(g.hostGpuMode)) {
            hostPart = I18n.t(S.main_set_gpu_host_off);
        } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(g.hostGpuMode)) {
            hostPart = I18n.t(g.sysVkTripped ? S.main_set_gpu_host_tripped : S.main_set_gpu_host_sysvk);
        } else if (g.hostTripped) {
            hostPart = I18n.t(S.main_set_gpu_host_tripped);
        } else if (g.hasHostFile) {
            hostPart = I18n.t(S.main_set_gpu_host_installed);
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(g.hostGpuMode) && g.sysVkEligible) {
            hostPart = I18n.t(g.sysVkTripped ? S.main_set_gpu_host_tripped : S.main_set_gpu_host_sysvk);
        } else {
            hostPart = I18n.t(S.main_set_gpu_host_none);
        }

        String guestPart;
        String defName = g.currentGuestPack != null
            ? g.currentGuestPack.displayName(null)
            : (g.globalDefaultGuest != null ? g.globalDefaultGuest.displayName(null) : null);
        if (defName != null) {
            guestPart = g.totalInstanceCount > 0
                ? I18n.t(S.turnip_gpu_summary_guest_default_ratio,
                    defName, g.guestTurnipCount, g.totalInstanceCount)
                : I18n.t(S.turnip_gpu_summary_guest_default, defName);
        } else if (g.guestTurnipCount > 0) {
            guestPart = I18n.t(S.main_set_gpu_guest_ratio, g.guestTurnipCount, g.totalInstanceCount);
        } else {
            guestPart = I18n.t(S.main_set_gpu_guest_none);
        }
        String base = I18n.t(S.main_set_gpu_drivers_sub, hostPart, guestPart);
        if (g.missingWsiInstanceCount > 0) {
            return base + " \u00b7 " + I18n.t(S.turnip_wsi_missing_title);
        }
        return base;
    }

    /**
     * Builds the compact dismissible weak Home update banner when installed components have
     * actionable updates matching an un-dismissed fingerprint; returns {@code null} otherwise.
     */
    public static View buildHomeUpdateBanner(Activity act, UiKit.Palette p, UpdateHubStore.HubSnapshot snap) {
        if (act == null || p == null || snap == null || !snap.summary.shouldShowHomeBanner) return null;
        int cnt = snap.summary.actionableUpdateCount;
        if (cnt <= 0) return null;

        String sep = I18n.isChinese() ? "\u3001" : ", ";
        StringBuilder names = new StringBuilder();
        int shown = 0;
        for (String id : snap.summary.actionableIds) {
            String label = componentDisplayName(id);
            if (label.isEmpty()) continue;
            if (shown > 0) names.append(sep);
            names.append(label);
            shown++;
            if (shown >= 3 && cnt > 3) {
                names.append(sep).append("\u2026");
                break;
            }
        }
        String text = cnt == 1
            ? I18n.t(S.main_home_upd_banner_one, names.toString())
            : I18n.t(S.main_home_upd_banner_other, cnt, names.toString());

        LinearLayout card = UiKit.surfaceCard(act, p, 18f, 14, 12);
        TextView msgTv = UiKit.text(act, text, 13.5f, p.textPrimary, UiKit.SANS_MED);
        msgTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        card.addView(msgTv);

        String fp = snap.summary.bannerFingerprint;
        card.addView(UiKit.actionButtons(act, p, true,
            I18n.t(S.main_home_upd_btn_view), 0, () -> act.startActivity(intent(act)),
            I18n.t(S.main_home_upd_btn_dismiss), () -> {
                PrefsStore.setDismissedHomeUpdateFingerprint(act, fp);
                UpdateHubStore.refreshSnapshotAsync(act);
                card.setVisibility(View.GONE);
            }), UiKit.lpMatchWrap(act, 10, 0));
        return card;
    }

    /**
     * Runs {@link UpdateHubStore#checkAllNow} inside a progress dialog and presents either
     * a concise failure summary dialog (with Network & Acceleration Settings shortcut) or a toast.
     */
    static void runCheckAllUpdates(Activity act, UiKit.Palette p,
                                   Consumer<UpdateHubStore.ManualCheckReport> onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p,
            I18n.t(S.setsec_comp_check_all),
            I18n.t(S.setsec_comp_check_stage_manifest),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> UpdateHubStore.checkAllNow(app, cancel, stage -> {
                if (progress == null) return;
                switch (stage) {
                    case UpdateHubStore.STAGE_MIRRORS_CATALOG:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_mirrors), 10);
                        break;
                    case UpdateHubStore.STAGE_MANIFEST:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_manifest), 25);
                        break;
                    case UpdateHubStore.STAGE_CHANNEL:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_channel), 35);
                        break;
                    case UpdateHubStore.STAGE_APP_COMPAT:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_compat), 45);
                        break;
                    case UpdateHubStore.STAGE_GPU_CATALOG:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_gpu), 65);
                        break;
                    case UpdateHubStore.STAGE_PRESETS:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_presets), 85);
                        break;
                    default:
                        break;
                }
            }),
            report -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                if (onDone != null) onDone.accept(report);
                if (report == null) return;
                if (report.cancelled) {
                    Toast.makeText(act, I18n.t(S.tapply_cancelled_reason), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!report.failureSummaries.isEmpty()) {
                    showCheckFailuresDialog(act, p, report.failureSummaries);
                    return;
                }
                int updCount = report.snapshot != null ? report.snapshot.summary.actionableUpdateCount : 0;
                if (updCount > 0) {
                    Toast.makeText(act,
                        I18n.p(S.setsec_comp_check_all_upd_one, S.setsec_comp_check_all_upd_other, updCount),
                        Toast.LENGTH_SHORT).show();
                } else if (report.anyUpdated) {
                    Toast.makeText(act, I18n.t(S.setsec_comp_check_all_refreshed), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(act, I18n.t(S.setsec_comp_check_all_ok), Toast.LENGTH_SHORT).show();
                }
            },
            null, null);
    }

    private static void showCheckFailuresDialog(Activity act, UiKit.Palette p, List<String> failures) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append("\u2022 ").append(failures.get(i));
        }
        UiKit.StyledDialog sd = UiKit.detailDialog(act, p, I18n.t(S.setsec_comp_check_fail_title), 0.55f)
            .addInfoText(p, I18n.t(S.setsec_comp_check_fail_msg))
            .addBanner(sb.toString(), p.dangerSoft, p.danger);
        sd.addCloseAction(p);
        sd.addPrimaryActionDismiss(p, I18n.t(S.setsec_comp_check_net_btn),
            () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_NETWORK)));
        sd.show();
    }

    private UpdateHubStore.HubSnapshot snapshot;
    private final Runnable hubListener = () -> {
        if (!isAlive()) return;
        snapshot = UpdateHubStore.getCachedSnapshot();
        renderPage();
    };

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.setsec_comp_title), I18n.t(S.setsec_comp_sub), true);

        ImageView refreshBtn = UiKit.iconButton(
            this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.setsec_comp_check_all));
        refreshBtn.setOnClickListener(v -> runCheckAllUpdates(this, p, report -> {
            if (!isAlive()) return;
            snapshot = (report != null && report.snapshot != null)
                ? report.snapshot : UpdateHubStore.getCachedSnapshot();
            renderPage();
        }));
        page.rightActions.addView(refreshBtn);

        snapshot = UpdateHubStore.getCachedSnapshot();
        renderPage();
    }

    @Override
    protected void onOronixResume() {
        UpdateHubStore.addListener(hubListener);
        snapshot = UpdateHubStore.getCachedSnapshot();
        UpdateHubStore.refreshSnapshotAsync(this);
        renderPage();
    }

    @Override
    protected void onOronixPause() {
        UpdateHubStore.removeListener(hubListener);
    }

    @Override
    protected void onDestroy() {
        UpdateHubStore.removeListener(hubListener);
        super.onDestroy();
    }

    /* ======================== RENDER ======================== */

    @Override
    protected void onRenderPage(FormBuilder form) {
        UpdateHubStore.HubSnapshot snap = snapshot != null ? snapshot : UpdateHubStore.getCachedSnapshot();

        /* Section 0: Available / Skipped Updates (only when present) */
        List<ComponentHubLogic.ComponentStatus> actionable = new ArrayList<>();
        List<ComponentHubLogic.ComponentStatus> skippedList = new ArrayList<>();
        if (snap != null) {
            for (ComponentHubLogic.ComponentStatus c : snap.components) {
                if (c == null || c.state != ComponentHubLogic.InstallState.UPDATE_AVAILABLE) continue;
                if (c.actionableUpdate && c.installed && !c.skipped) {
                    actionable.add(c);
                } else if (c.skipped && c.installed) {
                    skippedList.add(c);
                }
            }
        }
        boolean hasUpdatesSection = !actionable.isEmpty() || !skippedList.isEmpty();
        if (hasUpdatesSection) {
            form.section(I18n.t(S.setsec_comp_sec_updates), 4, card -> {
                for (ComponentHubLogic.ComponentStatus c : actionable) {
                    card.custom(buildActionableUpdateRow(c, snap));
                }
                for (ComponentHubLogic.ComponentStatus c : skippedList) {
                    card.custom(buildSkippedUpdateRow(c));
                }
            });
        }

        /* Section 1: Official Extensions */
        ComponentHubLogic.ComponentStatus kbSt = snap != null ? snap.byId(UpdateManifestLogic.ID_KEYBRIDGE) : null;
        ComponentHubLogic.ComponentStatus usbSt = snap != null ? snap.byId(UpdateManifestLogic.ID_USBBRIDGE) : null;
        ComponentHubLogic.ComponentStatus apiSt = snap != null ? snap.byId(UpdateManifestLogic.ID_API) : null;

        form.section(I18n.t(S.setsec_comp_sec_extensions), hasUpdatesSection ? 18 : 4, card -> {
            card.row(
                I18n.t(S.setsec_comp_kb_title),
                companionRowSubtitle(kbSt, S.setsec_comp_kb_sub),
                pillWithChevron(kbSt),
                () -> showApkComponentDialog(UpdateManifestLogic.ID_KEYBRIDGE, kbSt));
            card.row(
                I18n.t(S.setsec_comp_usb_title),
                companionRowSubtitle(usbSt, S.setsec_comp_usb_sub),
                pillWithChevron(usbSt),
                () -> showApkComponentDialog(UpdateManifestLogic.ID_USBBRIDGE, usbSt));
            card.row(
                I18n.t(S.setsec_comp_api_title),
                companionRowSubtitle(apiSt, S.setsec_comp_api_sub),
                pillWithChevron(apiSt),
                () -> showApkComponentDialog(UpdateManifestLogic.ID_API, apiSt));
        });

        /* Section 2: Core Components & Rules */
        ComponentHubLogic.ComponentStatus gpuSt = snap != null ? snap.byId(UpdateManifestLogic.ID_GPU_DRIVER) : null;
        ComponentHubLogic.ComponentStatus baseSt = snap != null ? snap.byId(UpdateManifestLogic.ID_MANAGED_BASE) : null;
        ComponentHubLogic.ComponentStatus compatSt = snap != null ? snap.byId(UpdateManifestLogic.ID_APP_COMPAT) : null;
        ComponentHubLogic.ComponentStatus selfSt = snap != null ? snap.byId(UpdateManifestLogic.ID_ORONIX) : null;

        form.section(I18n.t(S.setsec_comp_sec_core), card -> {
            /* 1. GPU Drivers */
            card.row(
                I18n.t(S.main_set_gpu_drivers),
                gpuComponentRowSubtitle(snap),
                gpuPillWithChevron(gpuSt, snap),
                () -> startActivity(TurnipActivity.intent(this, false, null)));

            /* 2. Guest Base Runtime */
            card.row(
                I18n.t(S.setsec_comp_base_title),
                baseRowSubtitle(snap, baseSt),
                basePillWithChevron(snap, baseSt),
                () -> showBaseRuntimeDialog(snap, baseSt));

            /* 3. App Compatibility Rules (Tier 1 silent + 1-tap refresh) */
            LinearLayout refreshRulesBtn = UiKit.compactTonalButton(this,
                I18n.t(S.setsec_comp_compat_refresh_btn), 0,
                p.accentSoft, p.accentText, p.accentPressed);
            refreshRulesBtn.setOnClickListener(v -> refreshAppCompatNow());
            card.row(
                I18n.t(S.setsec_comp_compat_title),
                compatRowSubtitle(compatSt),
                refreshRulesBtn,
                this::refreshAppCompatNow);

            /* 4. Oronix App */
            card.row(
                I18n.t(S.setsec_comp_oronix_title),
                oronixRowSubtitle(selfSt),
                oronixPillWithChevron(selfSt),
                () -> showApkComponentDialog(UpdateManifestLogic.ID_ORONIX, selfSt));
        });

        /* Section 3: Update Policy */
        form.section(I18n.t(S.setsec_comp_sec_policy), card -> card
            .nav(I18n.t(S.main_set_updates),
                SettingsSectionActivity.updateSettingsSummary(this),
                SettingsSectionActivity.updatePolicyShortLabel(this),
                () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_UPDATES))));
    }

    /* ======================== SECTION 0 ROWS ======================== */

    private View buildActionableUpdateRow(ComponentHubLogic.ComponentStatus c,
                                          UpdateHubStore.HubSnapshot snap) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(16), dp(14));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, componentDisplayName(c.id), 15f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(titleTv);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(8));
        top.addView(titleTv, tlp);
        top.addView(UiKit.pill(this, updatePillLabel(c), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        box.addView(top, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, actionableDeltaSubtitle(c, snap), 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(4), 0, 0);
        subTv.setLineSpacing(dp(2), 1f);
        box.addView(subTv);

        boolean canSkip = !c.skipVersionKey.isEmpty();
        box.addView(UiKit.actionButtons(this, p, true,
            I18n.t(S.common_update), 0, () -> triggerQuickUpdate(c, snap),
            canSkip ? I18n.t(S.setsec_comp_skip_btn) : null,
            canSkip ? () -> toggleSkipUpdate(c.id, c.skipVersionKey, true) : null),
            UiKit.lpMatchWrap(this, 10, 0));
        return box;
    }

    private View buildSkippedUpdateRow(ComponentHubLogic.ComponentStatus c) {
        LinearLayout restoreBtn = UiKit.compactTonalButton(this, I18n.t(S.setsec_comp_unskip_btn), 0,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        restoreBtn.setOnClickListener(v -> toggleSkipUpdate(c.id, null, false));
        String ver = !c.availableVersion.isEmpty()
            ? formatVerTag(c.availableVersion, c.id) : c.skipVersionKey;
        return UiKit.settingsRowViews(this, p,
            componentDisplayName(c.id),
            I18n.t(S.setsec_comp_skipped_item_sub, ver),
            restoreBtn, null).row;
    }

    private void toggleSkipUpdate(String id, String skipVersionKey, boolean skip) {
        if (skip) PrefsStore.skipUpdateVersion(this, id, skipVersionKey);
        else PrefsStore.unskipUpdateVersion(this, id);
        Toast.makeText(this, I18n.t(skip ? S.setsec_comp_skip_toast : S.setsec_comp_unskip_toast),
            Toast.LENGTH_SHORT).show();
        UpdateHubStore.refreshSnapshotAsync(this);
    }

    private void addSkipUpdateRow(FormBuilder.CardBuilder cb, String id, ComponentHubLogic.ComponentStatus st) {
        if (st == null || st.state != ComponentHubLogic.InstallState.UPDATE_AVAILABLE || st.skipVersionKey.isEmpty()) {
            return;
        }
        boolean skip = !st.skipped;
        cb.action(
            I18n.t(skip ? S.setsec_comp_action_skip_ver : S.setsec_comp_action_restore_skip),
            I18n.t(skip ? S.setsec_comp_action_skip_ver_sub : S.setsec_comp_action_restore_skip_sub),
            false, () -> toggleSkipUpdate(id, st.skipVersionKey, skip));
    }

    private String actionableDeltaSubtitle(ComponentHubLogic.ComponentStatus c,
                                           UpdateHubStore.HubSnapshot snap) {
        if (UpdateManifestLogic.ID_GPU_DRIVER.equals(c.id)) {
            return !c.availableVersion.isEmpty()
                ? (gpuRowSummary(snap) + " \u00b7 " + c.availableVersion)
                : I18n.t(S.setsec_comp_upd_gpu_delta);
        }
        if (UpdateManifestLogic.ID_MANAGED_BASE.equals(c.id)) {
            return baseRowSubtitle(snap, c);
        }
        if (!c.installedVersion.isEmpty() && !c.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_upd_delta,
                formatVerTag(c.installedVersion, c.id),
                formatVerTag(c.availableVersion, c.id));
        }
        if (!c.releaseSummary.isEmpty()) return c.releaseSummary;
        return I18n.t(S.setsec_comp_pill_update);
    }

    private void triggerQuickUpdate(ComponentHubLogic.ComponentStatus c, UpdateHubStore.HubSnapshot snap) {
        switch (c.id) {
            case UpdateManifestLogic.ID_KEYBRIDGE:
            case UpdateManifestLogic.ID_USBBRIDGE:
            case UpdateManifestLogic.ID_API:
            case UpdateManifestLogic.ID_ORONIX:
                if (c.hasDirectDownload()) {
                    String pkg = UpdateManifestLogic.ID_KEYBRIDGE.equals(c.id)
                        ? UpdateManifestLogic.KEYBRIDGE_PACKAGE
                        : (UpdateManifestLogic.ID_USBBRIDGE.equals(c.id)
                            ? UpdateManifestLogic.USBBRIDGE_PACKAGE
                            : (UpdateManifestLogic.ID_API.equals(c.id)
                                ? UpdateManifestLogic.API_PACKAGE
                                : UpdateManifestLogic.HOST_PACKAGE));
                    startVerifiedApkInstall(c, pkg, componentDisplayName(c.id));
                } else {
                    showApkComponentDialog(c.id, c);
                }
                break;
            case UpdateManifestLogic.ID_GPU_DRIVER:
                startActivity(TurnipActivity.intent(this, false, null));
                break;
            case UpdateManifestLogic.ID_MANAGED_BASE:
                showBaseRuntimeDialog(snap, c);
                break;
            default:
                break;
        }
    }

    /* ======================== ROW SUBTITLES & PILLS ======================== */

    private String companionRowSubtitle(ComponentHubLogic.ComponentStatus st, int defaultSubRes) {
        if (st == null) return I18n.t(defaultSubRes);
        if (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE && !st.detailNote.isEmpty()) {
            return st.detailNote;
        }
        if (st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.installedVersion.isEmpty() && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_upd_delta,
                formatVerTag(st.installedVersion, st.id), formatVerTag(st.availableVersion, st.id));
        }
        return I18n.t(defaultSubRes);
    }

    private String baseRowSubtitle(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        int total = snap != null ? snap.nixInstanceCount : 0;
        if (total == 0) return I18n.t(S.setsec_comp_base_empty_sub);
        int outdated = snap.outdatedBaseInstanceIds.size();
        if (outdated > 0 && st != null && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_base_outdated_sub, outdated, total, st.availableVersion);
        }
        if (st != null && !st.installedVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_base_ok_sub, total, st.installedVersion);
        }
        return I18n.t(S.setsec_comp_base_ok_sub_norev, total);
    }

    private String compatRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        if (st != null && "cached".equals(st.installedVersion) && !st.detailNote.isEmpty()) {
            try {
                long ts = Long.parseLong(st.detailNote);
                if (ts > 0L) {
                    return I18n.t(S.setsec_comp_compat_updated_sub, SettingsSectionActivity.formatShortTimestamp(ts));
                }
            } catch (NumberFormatException ignored) {}
        }
        return I18n.t(S.setsec_comp_compat_bundled_sub);
    }

    private String oronixRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        String curVer = (st != null && !st.installedVersion.isEmpty()) ? st.installedVersion : appVersionName();
        int curCode = (st != null && st.installedCode > 0) ? st.installedCode : 0;
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_oronix_sub_upd, curVer, curCode, st.availableVersion, st.availableCode);
        }
        return curCode > 0 ? I18n.t(S.setsec_comp_oronix_sub, curVer, curCode) : ("v" + curVer);
    }

    private View pillWithChevron(ComponentHubLogic.ComponentStatus st) {
        if (st == null) {
            return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_not_installed), p.surfaceMuted, p.textSecondary);
        }
        switch (st.state) {
            case INSTALLED_OK: {
                String lbl = !st.installedVersion.isEmpty()
                    ? I18n.t(S.setsec_comp_pill_installed_ver, formatVerTag(st.installedVersion, st.id))
                    : I18n.t(S.main_installed);
                return UiKit.pillChevron(this, p, lbl, p.greenPill, p.greenPillText);
            }
            case UPDATE_AVAILABLE:
                return st.skipped
                    ? UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary)
                    : UiKit.pillChevron(this, p, updatePillLabel(st), p.accentSoft, p.accentText);
            case REQUIRES_HOST_UPDATE:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_req_host), p.amberSoft, p.amberText);
            case SIGNATURE_MISMATCH:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_sig_mismatch), p.dangerSoft, p.danger);
            case DISABLED:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_disabled), p.surfaceMuted, p.textSecondary);
            case INCOMPATIBLE_PROTOCOL:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_incompat_proto), p.amberSoft, p.amberText);
            case BREAKER_TRIPPED:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_breaker), p.dangerSoft, p.danger);
            case NOT_INSTALLED:
            default:
                return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_not_installed), p.surfaceMuted, p.textSecondary);
        }
    }

    private String gpuComponentRowSubtitle(UpdateHubStore.HubSnapshot snap) {
        String summary = gpuRowSummary(snap);
        if (snap == null || snap.gpuSummary == null) return summary;
        UpdateHubStore.GpuSummaryInfo g = snap.gpuSummary;
        String catStatus = g.catalogV2Verified
            ? (g.catalogV2Seq > 0L
                ? I18n.t(S.turnip_catalog_v2_verified_seq, g.catalogV2Seq, "Era-Nova/oronix-gpu")
                : I18n.t(S.turnip_catalog_v2_verified, "Era-Nova/oronix-gpu"))
            : I18n.t(S.turnip_catalog_v2_seed_only);
        return summary + "\n" + catStatus;
    }

    private View gpuPillWithChevron(ComponentHubLogic.ComponentStatus st, UpdateHubStore.HubSnapshot snap) {
        if (st == null) return UiKit.chevron(this, p);
        if (st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            return st.skipped
                ? UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary)
                : UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_update), p.accentSoft, p.accentText);
        }
        if (snap != null && snap.gpuSummary != null && snap.gpuSummary.missingWsiInstanceCount > 0) {
            return UiKit.pillChevron(this, p, I18n.t(S.turnip_wsi_missing_pill), p.amberSoft, p.amberText);
        }
        if (st.state == ComponentHubLogic.InstallState.NEEDS_SETUP) {
            return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_gpu_setup_pill), p.amberSoft, p.amberText);
        }
        if (st.installed) {
            return UiKit.pillChevron(this, p, I18n.t(S.common_ready), p.greenPill, p.greenPillText);
        }
        return UiKit.chevron(this, p);
    }

    private View basePillWithChevron(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        int total = snap != null ? snap.nixInstanceCount : 0;
        if (total == 0) {
            return UiKit.pillChevron(this, p, I18n.t(S.common_none), p.surfaceMuted, p.textSecondary);
        }
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            return st.skipped
                ? UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary)
                : UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_update), p.accentSoft, p.accentText);
        }
        return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_up_to_date), p.greenPill, p.greenPillText);
    }

    private View oronixPillWithChevron(ComponentHubLogic.ComponentStatus st) {
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            return st.skipped
                ? UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary)
                : UiKit.pillChevron(this, p, updatePillLabel(st), p.accentSoft, p.accentText);
        }
        return UiKit.pillChevron(this, p, I18n.t(S.setsec_comp_pill_up_to_date), p.greenPill, p.greenPillText);
    }

    private static String updatePillLabel(ComponentHubLogic.ComponentStatus st) {
        return !st.availableVersion.isEmpty()
            ? I18n.t(S.setsec_comp_pill_update_ver, formatVerTag(st.availableVersion, st.id))
            : I18n.t(S.setsec_comp_pill_update);
    }

    private static String shortSha(String sha) {
        return sha.length() > 12 ? (sha.substring(0, 12) + "\u2026") : sha;
    }

    private static String formatVerWithCode(String ver, String id, int code) {
        return formatVerTag(ver, id) + (code > 0 ? (" (" + code + ")") : "");
    }

    /* ======================== DETAIL / ACTION DIALOGS ======================== */

    /** Shared detail & verified-install dialog for KeyBridge, UsbBridge, Oronix API, and Oronix host APK. */
    private void showApkComponentDialog(String id, ComponentHubLogic.ComponentStatus st) {
        boolean isSelf = UpdateManifestLogic.ID_ORONIX.equals(id);
        boolean isKb = UpdateManifestLogic.ID_KEYBRIDGE.equals(id);
        boolean isApi = UpdateManifestLogic.ID_API.equals(id);
        String title = componentDisplayName(id);
        String displayPkg = isSelf
            ? getPackageName()
            : (isKb ? UpdateManifestLogic.KEYBRIDGE_PACKAGE
                    : (isApi ? UpdateManifestLogic.API_PACKAGE : UpdateManifestLogic.USBBRIDGE_PACKAGE));
        String expectedPkg = isSelf ? UpdateManifestLogic.HOST_PACKAGE : displayPkg;

        StringBuilder info = new StringBuilder();
        info.append(I18n.t(S.setsec_comp_dlg_pkg, displayPkg));
        if (isSelf) {
            String curVer = (st != null && !st.installedVersion.isEmpty()) ? st.installedVersion : appVersionName();
            int curCode = (st != null && st.installedCode > 0) ? st.installedCode : 0;
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_inst, formatVerWithCode(curVer, id, curCode)));
        } else if (st != null && st.installed && !st.installedVersion.isEmpty()) {
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_inst,
                formatVerWithCode(st.installedVersion, id, st.installedCode)));
        }
        if (st != null && !st.availableVersion.isEmpty()) {
            String avail = formatVerWithCode(st.availableVersion, id, st.availableCode)
                + (!st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_avail, avail));
        }
        if (!isSelf) {
            int compatRes = isKb
                ? S.setsec_comp_dlg_compat_kb
                : (isApi ? S.setsec_comp_dlg_compat_api : S.setsec_comp_dlg_compat_usb);
            int protoVer = isKb
                ? UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION
                : (isApi ? UpdateManifestLogic.HOST_API_PROTOCOL_VERSION
                         : UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION);
            info.append('\n').append(I18n.t(compatRes, protoVer));
        }
        if (st != null && st.hasDirectDownload()) {
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_size_sha,
                InstanceStore.formatBytes(st.sizeBytes), shortSha(st.sha256)));
        }

        UiKit.StyledDialog sd = UiKit.detailDialog(this, p, title, 0.72f)
            .addInfoText(p, info.toString());

        if (!isSelf && st != null) {
            if (!st.detailNote.isEmpty()
                    && (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
                        || st.state == ComponentHubLogic.InstallState.NOT_INSTALLED)) {
                sd.addBanner(st.detailNote, p.amberSoft, p.amberText);
            } else if (st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH) {
                sd.addBanner(I18n.t(S.setsec_comp_dlg_sig_mismatch, title), p.dangerSoft, p.danger);
            } else if (st.state == ComponentHubLogic.InstallState.DISABLED) {
                sd.addBanner(I18n.t(S.setsec_comp_dlg_disabled, title), p.amberSoft, p.amberText);
            } else if (st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL) {
                sd.addBanner(I18n.t(S.setsec_comp_dlg_incompat_proto, title), p.amberSoft, p.amberText);
            } else if (st.state == ComponentHubLogic.InstallState.BREAKER_TRIPPED) {
                sd.addBanner(I18n.t(S.setsec_comp_dlg_breaker, title), p.dangerSoft, p.danger);
            }
        }

        if (st != null && !st.releaseSummary.isEmpty()) {
            sd.addBanner(st.releaseSummary, p.surfaceMuted, p.textPrimary);
        } else if (!isSelf && (st == null || (!st.hasDirectDownload() && st.availableVersion.isEmpty()))) {
            sd.addBanner(I18n.t(S.setsec_comp_dlg_no_manifest), p.surfaceMuted, p.textSecondary);
        }

        String fallbackUrl = isSelf
            ? FALLBACK_RELEASES_ORONIX
            : (isKb ? FALLBACK_RELEASES_KEYBRIDGE
                    : (isApi ? FALLBACK_RELEASES_API : FALLBACK_RELEASES_USBBRIDGE));
        String releaseUrl = (st != null && !st.releaseUrl.isEmpty()) ? st.releaseUrl : fallbackUrl;
        String copyUrl = (st != null && st.hasDirectDownload()) ? st.downloadUrl : releaseUrl;

        FormBuilder.CardBuilder cb = sd.addActionCard(p, 4);
        if (!isSelf && st != null && st.installed
                && st.state != ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
                && st.state != ComponentHubLogic.InstallState.DISABLED
                && st.state != ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL) {
            if (isKb) {
                cb.nav(I18n.t(S.setsec_comp_action_a11y), I18n.t(S.setsec_comp_action_a11y_sub),
                    () -> SystemSettingsIntents.openAccessibilitySettings(this));
                cb.nav(I18n.t(S.setsec_comp_action_kb_settings), I18n.t(S.setsec_comp_action_kb_settings_sub),
                    () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_KEYBINDINGS)));
            } else if (isApi) {
                cb.nav(I18n.t(S.setsec_comp_action_open_api), I18n.t(S.setsec_comp_action_open_api_sub),
                    () -> SettingsApiSection.openApiBridgeCompanion(this));
                cb.nav(I18n.t(S.setsec_comp_action_api_settings), I18n.t(S.setsec_comp_action_api_settings_sub),
                    () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_API)));
            } else {
                cb.nav(I18n.t(S.setsec_comp_action_open_usb), I18n.t(S.setsec_comp_action_open_usb_sub),
                    this::openUsbBridgeCompanion);
                cb.nav(I18n.t(S.setsec_comp_action_usb_settings), I18n.t(S.setsec_comp_action_usb_settings_sub),
                    () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_USB)));
            }
        }
        if (!isSelf && st != null && (st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
                || st.state == ComponentHubLogic.InstallState.DISABLED)) {
            cb.nav(I18n.t(S.setsec_comp_action_app_info), I18n.t(S.setsec_comp_action_app_info_sub),
                () -> openPackageAppInfo(displayPkg));
        }
        cb.nav(I18n.t(S.setsec_comp_action_releases), I18n.t(S.setsec_comp_action_releases_sub),
            () -> openExternalUrl(releaseUrl));
        cb.nav(I18n.t(S.setsec_comp_action_copy_link), I18n.t(S.setsec_comp_action_copy_link_sub),
            () -> copyToClipboard(title, copyUrl));
        addSkipUpdateRow(cb, id, st);

        boolean canInstallDirect = st != null && st.hasDirectDownload()
            && (isSelf
                ? st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                : (st.state != ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
                    && (!st.installed || st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                        || st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL)));

        sd.addCloseAction(p);
        if (canInstallDirect) {
            int btnRes = (!isSelf && st.installed) ? S.common_update : S.setsec_comp_action_dl_install;
            sd.addPrimaryActionDismiss(p, I18n.t(btnRes), () -> startVerifiedApkInstall(st, expectedPkg, title));
        }
        sd.show();
    }

    private void openUsbBridgeCompanion() {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                UsbBridgeLogic.COMPANION_PACKAGE, UsbBridgeLogic.SETUP_ACTIVITY_CLASS));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(this, I18n.t(S.setsec_usb_open_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private void showBaseRuntimeDialog(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        List<UpdateHubStore.BaseInstanceEntry> entries = snap != null ? snap.nixBaseInstances : null;
        if (entries == null || entries.isEmpty()) {
            Toast.makeText(this, I18n.t(S.setsec_comp_base_empty_sub), Toast.LENGTH_SHORT).show();
            return;
        }
        Set<String> outdatedIds = snap != null ? new HashSet<>(snap.outdatedBaseInstanceIds) : new HashSet<>();
        List<UpdateHubStore.BaseInstanceEntry> outdatedEntries = new ArrayList<>();
        for (UpdateHubStore.BaseInstanceEntry e : entries) {
            if (outdatedIds.contains(e.id)) outdatedEntries.add(e);
        }

        String info = baseRowSubtitle(snap, st)
            + (st != null && !st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");

        UiKit.StyledDialog sd = UiKit.detailDialog(this, p, I18n.t(S.setsec_comp_base_title), 0.72f)
            .addInfoText(p, info)
            .addBanner(st != null ? st.releaseSummary : null, p.surfaceMuted, p.textPrimary)
            .addBanner(I18n.t(S.setsec_comp_base_dlg_note), p.accentSoft, p.accentText);

        FormBuilder.CardBuilder cb = sd.addActionCard(p, 2);
        cb.nav(I18n.t(S.setsec_comp_base_choose_btn), I18n.t(S.setsec_comp_base_choose_sub),
            () -> showChooseBaseInstancesDialog(entries, outdatedIds));
        addSkipUpdateRow(cb, UpdateManifestLogic.ID_MANAGED_BASE, st);

        sd.addCloseAction(p);
        if (!outdatedEntries.isEmpty()) {
            sd.addPrimaryActionDismiss(p, I18n.t(S.setsec_comp_base_upd_outdated_btn, outdatedEntries.size()),
                () -> runBaseUpdateBatch(resolveInstances(outdatedEntries)));
        } else if (entries.size() == 1) {
            sd.addPrimaryActionDismiss(p, I18n.t(S.common_update),
                () -> runBaseUpdateBatch(resolveInstances(entries)));
        }
        sd.show();
    }

    private void showChooseBaseInstancesDialog(List<UpdateHubStore.BaseInstanceEntry> entries, Set<String> outdatedIds) {
        List<SelectionDialog.Option> opts = new ArrayList<>(entries.size());
        boolean[] initial = new boolean[entries.size()];
        boolean hasOutdated = !outdatedIds.isEmpty();

        for (int i = 0; i < entries.size(); i++) {
            UpdateHubStore.BaseInstanceEntry entry = entries.get(i);
            String sub = I18n.t(entry.outdated ? S.setsec_comp_pill_update : S.setsec_comp_pill_up_to_date);
            opts.add(SelectionDialog.Option.of(entry.id, entry.name + " (" + entry.baseProfile + ")", sub));
            initial[i] = hasOutdated ? outdatedIds.contains(entry.id) : true;
        }

        SelectionDialog.showMultiChoice(this, p,
            I18n.t(S.setsec_comp_base_choose_title),
            I18n.t(S.setsec_comp_base_dlg_note),
            opts, initial, I18n.t(S.common_update), checked -> {
                List<UpdateHubStore.BaseInstanceEntry> selected = new ArrayList<>();
                for (int i = 0; i < entries.size() && i < checked.length; i++) {
                    if (checked[i]) selected.add(entries.get(i));
                }
                List<Instance> resolved = resolveInstances(selected);
                if (resolved.isEmpty()) {
                    Toast.makeText(this, I18n.t(S.setsec_comp_base_none_selected), Toast.LENGTH_SHORT).show();
                    return;
                }
                runBaseUpdateBatch(resolved);
            });
    }

    private List<Instance> resolveInstances(List<UpdateHubStore.BaseInstanceEntry> entries) {
        List<Instance> out = new ArrayList<>(entries.size());
        for (UpdateHubStore.BaseInstanceEntry entry : entries) {
            Instance inst = InstanceStore.find(this, entry.id);
            if (inst != null) out.add(inst);
        }
        return out;
    }

    /* ======================== ACTIONS ======================== */

    private void startVerifiedApkInstall(ComponentHubLogic.ComponentStatus st, String expectedPkg,
                                         String displayName) {
        if (!CompanionApkInstaller.canRequestPackageInstalls(this)) {
            UiKit.styledConfirmDialog(this, p,
                I18n.t(S.setsec_comp_unknown_src_title),
                I18n.t(S.setsec_comp_unknown_src_msg),
                I18n.t(S.setsec_comp_unknown_src_btn), false, () -> {
                    try {
                        startActivity(CompanionApkInstaller.buildUnknownSourcesIntent(this));
                    } catch (Throwable ignored) {
                        Toast.makeText(this, I18n.t(S.setsec_comp_unknown_src_err), Toast.LENGTH_LONG).show();
                    }
                });
            return;
        }
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_apk_title, displayName),
            I18n.t(S.setsec_comp_apk_stage_connect),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> CompanionApkInstaller.downloadVerifyAndInstall(
                this, expectedPkg, st.availableCode, st.downloadUrl, st.sha256, st.sizeBytes, cancel,
                (stage, pct, done, total) -> {
                    if (progress == null) return;
                    String text;
                    switch (stage) {
                        case CONNECTING:
                            text = I18n.t(S.setsec_comp_apk_stage_connect);
                            break;
                        case DOWNLOADING: {
                            String sz = InstanceStore.formatBytes(done)
                                + (total > 0L ? (" / " + InstanceStore.formatBytes(total)) : "");
                            text = I18n.t(S.setsec_comp_apk_stage_dl, sz);
                            break;
                        }
                        case VERIFYING:
                            text = I18n.t(S.setsec_comp_apk_stage_verify);
                            break;
                        case INSTALLING:
                        default:
                            text = I18n.t(S.setsec_comp_apk_stage_install);
                            break;
                    }
                    progress.onStage(text, pct);
                }),
            res -> {
                Toast.makeText(this, I18n.t(S.setsec_comp_apk_install_launched), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
            },
            null, null);
    }

    private void runBaseUpdateBatch(List<Instance> targets) {
        if (targets == null || targets.isEmpty()) return;
        Context app = getApplicationContext();
        int total = targets.size();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_base_updating_title),
            I18n.t(S.common_preparing),
            true, I18n.t(S.inst_op_failed_short),
            (cancel, progress) -> {
                try {
                    for (int i = 0; i < total; i++) {
                        if (cancel != null) cancel.check();
                        Instance inst = targets.get(i);
                        final int idx = i;
                        InstanceProvisioner.updateManagedBase(app, inst, cancel, (stage, pct) -> {
                            if (progress == null) return;
                            int clamped = Math.max(0, Math.min(100, pct));
                            int overall = ((idx * 100) + clamped) / total;
                            progress.onStage(
                                I18n.t(S.setsec_comp_base_prog_item, idx + 1, total, inst.name, stage),
                                overall);
                        });
                        AppCatalog.invalidate(inst.id);
                    }
                } finally {
                    UpdateHubStore.refreshSnapshotAsync(app);
                }
            },
            () -> {
                Toast.makeText(this, I18n.t(S.setsec_comp_base_upd_done, total), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
                renderPage();
            },
            null, null);
    }

    private void refreshAppCompatNow() {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_compat_title),
            I18n.t(S.setsec_comp_compat_refreshing),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> AppCompatStore.refreshWithStatus(app, cancel),
            outcome -> {
                int key;
                if (outcome == AppCompatStore.RefreshOutcome.UPDATED) {
                    key = S.setsec_comp_compat_refresh_ok;
                } else if (outcome == AppCompatStore.RefreshOutcome.NOT_MODIFIED) {
                    key = S.setsec_comp_compat_refresh_same;
                } else {
                    key = S.setsec_comp_compat_refresh_fail;
                }
                Toast.makeText(this, I18n.t(key), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
            },
            null, null);
    }

    private void openPackageAppInfo(String pkgName) {
        if (pkgName == null || pkgName.isEmpty()) return;
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkgName));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
            Toast.makeText(this, I18n.t(S.common_open_app_settings_failed), Toast.LENGTH_LONG).show();
        }
    }

    private void openExternalUrl(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable e) {
            copyToClipboard(I18n.t(S.setsec_link_label), url);
            Toast.makeText(this, I18n.t(S.setsec_link_no_app), Toast.LENGTH_LONG).show();
        }
    }

    private void copyToClipboard(String label, String text) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, I18n.t(S.setsec_comp_link_copied), Toast.LENGTH_SHORT).show();
        }
    }

    static String formatVerTag(String ver, String id) {
        if (ver == null || ver.isEmpty()) return "";
        if (UpdateManifestLogic.ID_MANAGED_BASE.equals(id) || UpdateManifestLogic.ID_GPU_DRIVER.equals(id)) {
            return ver;
        }
        return ver.startsWith("v") ? ver : ("v" + ver);
    }
}
