package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.api.ApiBridgeClient;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiToolsLogic;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.UiKit;

/**
 * Controller for {@link SettingsSectionActivity#SECTION_API}:
 * companion status card with directly actionable primary CTA, API Bridge &amp; Termux CLI compat
 * toggles, per-instance opt-in switches, read-only companion capability domain policies, and
 * companion hub link.
 */
final class SettingsApiSection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;
    private final ApiBridgeClient.Listener apiListener;
    private final Runnable hubListener;
    private final Runnable stateListener;

    SettingsApiSection(SettingsSectionActivity.Host host) {
        this.host = host;
        this.apiListener = () ->
            host.uiHandler().post(() -> {
                if (host.isAlive()) host.scheduleRender();
            });
        this.hubListener = () ->
            host.uiHandler().post(() -> {
                if (host.isAlive()) host.scheduleRender();
            });
        this.stateListener = () ->
            host.uiHandler().post(() -> {
                if (host.isAlive()) host.scheduleRender();
            });
    }

    @Override
    public void onResume(String section) {
        Activity act = host.activity();
        ApiBridgeClient.getInstance().addListener(act, apiListener);
        if (PrefsStore.isApiBridgeEnabled(act)) {
            ApiBridgeClient.getInstance().refreshStatus(act);
        }
        UpdateHubStore.addListener(hubListener);
        SessionManager.addStateListener(stateListener);
        UpdateHubStore.refreshSnapshotAsync(act);
        host.render();
    }

    @Override
    public void onPause(String section) {
        ApiBridgeClient.getInstance().removeListener(apiListener);
        UpdateHubStore.removeListener(hubListener);
        SessionManager.removeStateListener(stateListener);
    }

    @Override
    public void onDestroy(String section) {
        ApiBridgeClient.getInstance().removeListener(apiListener);
        UpdateHubStore.removeListener(hubListener);
        SessionManager.removeStateListener(stateListener);
    }

    @Override
    public void render(String section, FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_api));
        host.page().setSubtitle(null);

        ApiBridgeClient.StatusSnapshot snap = ApiBridgeClient.getInstance().getStatusSnapshot(act);
        boolean enabled = PrefsStore.isApiBridgeEnabled(act);
        boolean termuxCompat = PrefsStore.isApiTermuxCompatEnabled(act);
        boolean companionVerified = isCompanionVerified(snap);

        String pillLabel;
        int pillBg;
        int pillFg;
        String desc;
        switch (snap.state) {
            case CONNECTED: {
                pillLabel = I18n.t(S.setsec_api_state_connected);
                pillBg = p.greenPill;
                pillFg = p.greenPillText;
                int proto = Math.max(1, snap.protocolVersion);
                desc = snap.activeCalls > 0
                    ? I18n.p(S.setsec_api_state_connected_calls_one,
                        S.setsec_api_state_connected_calls_other,
                        snap.activeCalls, proto, snap.activeCalls)
                    : I18n.t(S.setsec_api_state_connected_ready, proto);
                break;
            }
            case CONNECTING:
                pillLabel = I18n.t(S.setsec_api_state_connecting);
                pillBg = p.accentSoft;
                pillFg = p.accentText;
                desc = I18n.t(S.setsec_api_state_connecting_sub);
                break;
            case COMPANION_DISABLED:
                pillLabel = I18n.t(S.setsec_api_state_companion_off);
                pillBg = p.amberSoft;
                pillFg = p.amberText;
                desc = snap.packageDisabled
                    ? I18n.t(S.setsec_api_state_pkg_disabled_sub)
                    : I18n.t(S.setsec_api_state_companion_off_sub);
                break;
            case DISABLED_IN_ORONIX:
                pillLabel = I18n.t(S.setsec_api_state_disabled);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_api_state_disabled_sub);
                break;
            case SIGNATURE_MISMATCH:
                pillLabel = I18n.t(S.setsec_api_state_mismatch);
                pillBg = p.dangerSoft;
                pillFg = p.danger;
                desc = I18n.t(S.setsec_api_state_mismatch_sub);
                break;
            case NOT_INSTALLED:
            default:
                pillLabel = I18n.t(S.setsec_api_state_not_installed);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_api_state_not_installed_sub);
                break;
        }

        /* 1. Companion Status Card + Directly Actionable Primary CTA */
        form.header(I18n.t(S.setsec_api_sec_companion), 4);
        form.surfaceCard(0, card -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_comp_api_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(act, pillLabel, pillBg, pillFg, 0, 24, 11.5f, 999f));
            card.addView(head);

            TextView subTv = UiKit.text(act, desc, 13f, p.textSecondary, UiKit.SANS);
            subTv.setLineSpacing(host.dpPx(2), 1f);
            subTv.setPadding(0, host.dpPx(6), 0, 0);
            card.addView(subTv);

            UiKit.FlowLayout btns = UiKit.flowRow(act, 8, 8);
            if (companionVerified) {
                if (snap.state == ApiBridgeClient.CompanionState.DISABLED_IN_ORONIX) {
                    LinearLayout enableBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_enable), 0,
                        p.accentSoft, p.accentText, p.accentPressed);
                    enableBtn.setOnClickListener(v -> applyApiBridgeEnabled(act, true, false));
                    btns.addView(enableBtn);

                    LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_open_companion), 0,
                        p.surfaceMuted, p.textPrimary, p.surfacePressed);
                    openBtn.setOnClickListener(v -> openApiBridgeCompanion(act));
                    btns.addView(openBtn);
                } else if (snap.state == ApiBridgeClient.CompanionState.COMPANION_DISABLED) {
                    LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_open_companion), 0,
                        p.accentSoft, p.accentText, p.accentPressed);
                    openBtn.setOnClickListener(v -> openApiBridgeCompanion(act));
                    btns.addView(openBtn);

                    if (snap.enabledInOronix) {
                        LinearLayout refreshBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_refresh), 0,
                            p.surfaceMuted, p.textSecondary, p.surfacePressed);
                        refreshBtn.setOnClickListener(v -> ApiBridgeClient.getInstance().refreshStatus(act));
                        btns.addView(refreshBtn);
                    }
                } else {
                    LinearLayout refreshBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_refresh), 0,
                        p.surfaceMuted, p.textPrimary, p.surfacePressed);
                    refreshBtn.setOnClickListener(v -> ApiBridgeClient.getInstance().refreshStatus(act));
                    btns.addView(refreshBtn);

                    LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_open_companion), 0,
                        p.surfaceMuted, p.textSecondary, p.surfacePressed);
                    openBtn.setOnClickListener(v -> openApiBridgeCompanion(act));
                    btns.addView(openBtn);
                }
            } else {
                LinearLayout getBtn = UiKit.tonalButton(act, I18n.t(S.setsec_api_btn_get_companion), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                getBtn.setOnClickListener(v -> act.startActivity(ComponentsActivity.intent(act)));
                btns.addView(getBtn);
            }
            card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
        });

        /* 2. Global Options */
        form.section(I18n.t(S.setsec_api_sec_options), card -> {
            card.toggle(I18n.t(S.setsec_api_enable_title), I18n.t(S.setsec_api_enable_sub),
                enabled, on -> applyApiBridgeEnabled(act, on, true));
            if (companionVerified || enabled) {
                card.toggle(I18n.t(S.setsec_api_termux_compat_title), I18n.t(S.setsec_api_termux_compat_sub),
                    termuxCompat, on -> {
                        PrefsStore.setApiTermuxCompatEnabled(act, on);
                        if (hasRunningApiActiveInstance(act)) {
                            Toast.makeText(act, I18n.t(S.setsec_api_restart_hint_toast), Toast.LENGTH_LONG).show();
                        }
                    });
            }
        });

        /* 3. Per-Instance API Opt-In Quick Toggles */
        List<Instance> instances = InstanceStore.list(act);
        if (companionVerified || enabled || !instances.isEmpty()) {
            form.section(I18n.t(S.setsec_api_sec_instances), card -> {
                if (instances.isEmpty()) {
                    card.info(I18n.t(S.setsec_api_inst_empty_title), null);
                    return;
                }
                for (Instance inst : instances) {
                    String targetId = inst.id;
                    String rowSub = formatInstanceApiSubtitle(targetId, inst.apiBridgeEnabled, enabled);
                    card.toggle(inst.name, rowSub, inst.apiBridgeEnabled,
                        (row, on) -> onToggleInstanceApi(act, targetId, row, on));
                }
            });
        }

        /* 4. Companion Capability Policies (read-only view; managed inside Oronix API) */
        if (enabled && companionVerified && snap.state == ApiBridgeClient.CompanionState.CONNECTED) {
            form.section(I18n.t(S.setsec_api_sec_policies), card -> {
                for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
                    int pol = ApiBridgeLogic.unpackDomainPolicy(snap.domainPolicyPacked, d);
                    card.row(domainTitle(d), domainSubtitle(d),
                        buildPolicyPill(act, p, pol),
                        () -> openApiBridgeCompanion(act));
                }
            });
        }

        /* 5. Manage Companion (low-frequency Components Hub link) */
        UpdateHubStore.HubSnapshot hubSnap = UpdateHubStore.getCachedSnapshot();
        ComponentHubLogic.ComponentStatus apiHubSt = hubSnap != null
            ? hubSnap.byId(UpdateManifestLogic.ID_API) : null;
        boolean apiUpdAvail = apiHubSt != null
            && apiHubSt.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE;
        String manageVal;
        if (apiUpdAvail) {
            String ver = ComponentsActivity.formatVerTag(apiHubSt.availableVersion, UpdateManifestLogic.ID_API);
            manageVal = !ver.isEmpty() ? I18n.t(S.setsec_kb_manage_upd, ver) : I18n.t(S.common_update);
        } else if (!snap.installed) {
            manageVal = I18n.t(S.setsec_kb_manage_install);
        } else {
            manageVal = I18n.t(S.setsec_kb_manage_manage);
        }
        form.card(14, card -> card
            .nav(I18n.t(S.setsec_api_manage_title), null, manageVal,
                () -> act.startActivity(ComponentsActivity.intent(act))));
    }

    enum InstanceApiToggleResult {
        INSTANCE_NOT_FOUND,
        COMPANION_REQUIRED,
        APPLIED_NO_RESTART,
        APPLIED_RESTART_NEEDED
    }

    static boolean isCompanionVerified(ApiBridgeClient.StatusSnapshot snap) {
        return snap != null && snap.installed && snap.signatureValid && !snap.packageDisabled;
    }

    /**
     * Unified per-instance API Bridge toggle shared by {@link SettingsApiSection} and
     * {@link InstanceSettingsActivity}: validates companion readiness, saves the instance flag,
     * auto-enables the global API Bridge switch when needed via {@link LinuxService#setApiBridgeEnabled},
     * and computes restart-needed state via {@link ApiToolsLogic#needsRestartAfterToggle}.
     */
    static InstanceApiToggleResult toggleInstanceApi(Context ctx, String instId, boolean wantEnabled) {
        Instance cur = InstanceStore.find(ctx, instId);
        if (cur == null) return InstanceApiToggleResult.INSTANCE_NOT_FOUND;
        if (wantEnabled) {
            ApiBridgeClient.StatusSnapshot snap = ApiBridgeClient.getInstance().getStatusSnapshot(ctx);
            if (!isCompanionVerified(snap)) {
                return InstanceApiToggleResult.COMPANION_REQUIRED;
            }
        }
        cur.apiBridgeEnabled = wantEnabled;
        InstanceStore.save(ctx, cur);
        if (wantEnabled && !PrefsStore.isApiBridgeEnabled(ctx)) {
            LinuxService.setApiBridgeEnabled(ctx, true);
        }
        boolean running = SessionManager.isRunning(cur.id);
        boolean apiActive = running && SessionManager.isInstanceApiActive(cur.id);
        return ApiToolsLogic.needsRestartAfterToggle(running, apiActive, wantEnabled)
            ? InstanceApiToggleResult.APPLIED_RESTART_NEEDED
            : InstanceApiToggleResult.APPLIED_NO_RESTART;
    }

    static void openApiBridgeCompanion(Activity act) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                ApiBridgeLogic.COMPANION_PACKAGE, ApiBridgeLogic.SETUP_ACTIVITY_CLASS));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(act, I18n.t(S.setsec_api_open_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private static String formatInstanceApiSubtitle(String instId, boolean instApiEnabled, boolean globalApiEnabled) {
        boolean running = SessionManager.isRunning(instId);
        boolean activeApi = running && SessionManager.isInstanceApiActive(instId);
        if (running) {
            if (instApiEnabled && !globalApiEnabled) return I18n.t(S.setsec_api_inst_running_global_off);
            if (instApiEnabled && activeApi) return I18n.t(S.setsec_api_inst_running_active);
            if (instApiEnabled) return I18n.t(S.setsec_api_inst_running_restart_on);
            if (activeApi) return I18n.t(S.setsec_api_inst_running_restart_off);
            return I18n.t(S.common_running);
        }
        if (instApiEnabled && !globalApiEnabled) return I18n.t(S.setsec_api_inst_stopped_global_off, instId);
        return instId;
    }

    private void applyApiBridgeEnabled(Activity act, boolean on, boolean fromSwitch) {
        if (fromSwitch) host.renderAfterSwitch();
        LinuxService.setApiBridgeEnabled(act, on);
        if (on && hasRunningApiInstanceNeedingRestart(act)) {
            Toast.makeText(act, I18n.t(S.setsec_api_restart_hint_toast), Toast.LENGTH_LONG).show();
        }
        if (!fromSwitch) host.render();
    }

    private void onToggleInstanceApi(Activity act, String instId, UiKit.SettingsRowViews row, boolean on) {
        boolean globalWasEnabled = PrefsStore.isApiBridgeEnabled(act);
        if (on && !globalWasEnabled) host.deferBackgroundRendersForSwitch();
        InstanceApiToggleResult res = toggleInstanceApi(act, instId, on);
        if (res == InstanceApiToggleResult.INSTANCE_NOT_FOUND) {
            host.render();
            return;
        }
        if (res == InstanceApiToggleResult.COMPANION_REQUIRED) {
            row.setSwitchCheckedSilent(false);
            Toast.makeText(act, I18n.t(S.setsec_api_inst_need_companion_toast), Toast.LENGTH_SHORT).show();
            return;
        }
        if (res == InstanceApiToggleResult.APPLIED_RESTART_NEEDED) {
            Toast.makeText(act, I18n.t(S.inst_set_api_restart_toast), Toast.LENGTH_LONG).show();
        }
        boolean globalNowEnabled = PrefsStore.isApiBridgeEnabled(act);
        if (globalNowEnabled != globalWasEnabled) {
            host.renderAfterSwitch();
        } else {
            row.setSubtitle(formatInstanceApiSubtitle(instId, on, globalNowEnabled));
        }
    }

    private static boolean hasRunningApiInstanceNeedingRestart(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            if (inst.apiBridgeEnabled && SessionManager.isRunning(inst.id)
                    && !SessionManager.isInstanceApiActive(inst.id)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasRunningApiActiveInstance(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            if (SessionManager.isRunning(inst.id) && SessionManager.isInstanceApiActive(inst.id)) {
                return true;
            }
        }
        return false;
    }

    private static String domainTitle(int domain) {
        switch (domain) {
            case ApiBridgeLogic.DOMAIN_DEVICE:   return I18n.t(S.setsec_api_domain_device);
            case ApiBridgeLogic.DOMAIN_UI:       return I18n.t(S.setsec_api_domain_ui);
            case ApiBridgeLogic.DOMAIN_LOCATION: return I18n.t(S.setsec_api_domain_location);
            case ApiBridgeLogic.DOMAIN_CAMERA:   return I18n.t(S.setsec_api_domain_camera);
            case ApiBridgeLogic.DOMAIN_NEARBY:
            default:                             return I18n.t(S.setsec_api_domain_nearby);
        }
    }

    private static String domainSubtitle(int domain) {
        switch (domain) {
            case ApiBridgeLogic.DOMAIN_DEVICE:   return I18n.t(S.setsec_api_domain_device_sub);
            case ApiBridgeLogic.DOMAIN_UI:       return I18n.t(S.setsec_api_domain_ui_sub);
            case ApiBridgeLogic.DOMAIN_LOCATION: return I18n.t(S.setsec_api_domain_location_sub);
            case ApiBridgeLogic.DOMAIN_CAMERA:   return I18n.t(S.setsec_api_domain_camera_sub);
            case ApiBridgeLogic.DOMAIN_NEARBY:
            default:                             return I18n.t(S.setsec_api_domain_nearby_sub);
        }
    }

    private static LinearLayout buildPolicyPill(Activity act, UiKit.Palette p, int policy) {
        if (policy == ApiBridgeLogic.POLICY_ALLOW) {
            return UiKit.pill(act, I18n.t(S.setsec_api_policy_allow),
                p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
        }
        if (policy == ApiBridgeLogic.POLICY_ASK) {
            return UiKit.pill(act, I18n.t(S.setsec_api_policy_ask),
                p.accentSoft, p.accentText, 0, 24, 11.5f, 999f);
        }
        return UiKit.pill(act, I18n.t(S.setsec_api_policy_off),
            p.surfaceMuted, p.textSecondary, 0, 24, 11.5f, 999f);
    }
}
