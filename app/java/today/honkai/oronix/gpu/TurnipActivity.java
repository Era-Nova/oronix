package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.PackagesRootStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.PrivacyController;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * GPU Drivers page: the packages channel's {@code gpu.json} lists drivers, whose builds install into
 * shared {@code /nix} as GC roots (see {@link GpuDriverStore}); local imports join the same roots.
 */
public final class TurnipActivity extends OronixActivity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String STATE_PENDING_GUEST_IMPORT_INST = "pending_guest_import_inst";
    private static final int REQ_PICK_HOST_FILE = 401;
    private static final int REQ_PICK_GUEST_FILE = 402;

    private static final int HOST_IDLE = 1;
    private static final int HOST_RESTARTED_OK = 2;
    private static final int HOST_RESTART_FAILED = 3;
    private static final int HOST_WINDOWS_OPEN = 4;

    public static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) {
            i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        }
        return i;
    }

    private static final class InstanceGpuRowState {
        final Instance inst;
        final String customIcd, guestMode;
        final GpuDriverStore.Installed pinned, resolved;

        InstanceGpuRowState(Instance inst, String customIcd, String guestMode,
                            GpuDriverStore.Installed pinned, GpuDriverStore.Installed resolved) {
            this.inst = inst;
            this.customIcd = customIcd;
            this.guestMode = guestMode;
            this.pinned = pinned;
            this.resolved = resolved;
        }
    }

    private static final class LocalGpuState {
        boolean hasSystemVulkanFeature;
        boolean anyRunningDefault;
        int defaultFollowCount;
        String hostBlockedErr = "", sysBlockedErr = "", liveWaylandGpuLabel = "";
        GpuDriverStore.Installed host, activeHost, globalGuest;
        List<String> kernelDevices = Collections.emptyList();
        List<InstanceGpuRowState> instanceRows = Collections.emptyList();

        InstanceGpuRowState findRow(String id) {
            if (id == null || id.isEmpty()) return null;
            for (InstanceGpuRowState r : instanceRows) {
                if (id.equals(r.inst.id)) return r;
            }
            return null;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private int fetchGen;
    private int localGen;

    private boolean isArm64;
    private boolean loading;
    private boolean hostCatalogExpanded;
    private boolean guestCatalogExpanded;
    private boolean opRunning;
    private boolean localStateLoaded;
    private String instanceId;
    private String pendingGuestImportInstId;
    private String gpuRenderer = "";
    private String loadError = "";
    private boolean hostShowAll;
    private boolean guestShowAll;

    private GpuCatalogLogic.GpuCatalog catalog;
    private GpuCatalogLogic.GpuId gpuId = GpuCatalogLogic.GpuId.parse("", "");
    private LocalGpuState localState = new LocalGpuState();
    private HttpClient.CancelToken fetchCancel;

    private final Object importTempLock = new Object();
    private File pendingImportTmp;
    private boolean importWorkerInFlight;
    private boolean activityDestroyed;
    private UiKit.StyledDialog activeRedirectDialog;

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !opRunning && !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        boolean focusHost = in != null && in.getBooleanExtra(EXTRA_IS_HOST, false);
        instanceId = (!focusHost && in != null) ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        hostCatalogExpanded = focusHost;
        guestCatalogExpanded = !focusHost;
        if (savedInstanceState != null) {
            pendingGuestImportInstId = savedInstanceState.getString(STATE_PENDING_GUEST_IMPORT_INST);
        }
        if (instanceId != null && InstanceStore.find(this, instanceId) == null) {
            toast(I18n.t(S.common_instance_not_found), false);
            finish();
            return;
        }
        isArm64 = "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
        if (isArm64) {
            gpuRenderer = GpuDeviceProbe.cachedGpuRenderer();
            catalog = GpuDriverStore.catalog();
            gpuId = GpuDeviceProbe.gpuId(gpuRenderer);
        }

        initSubPage(I18n.t(S.turnip_title_unified), "", true);
        if (isArm64) {
            ImageView net = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.turnip_net_settings));
            net.setOnClickListener(v -> openNetworkSettings());
            page.rightActions.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.turnip_refresh_list_cd));
            refresh.setOnClickListener(v -> fetchCatalog(true));
            page.rightActions.addView(refresh);
        }

        render();
        if (isArm64) {
            refreshLocalStateAsync();
            fetchCatalog(false);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (pendingGuestImportInstId != null) {
            outState.putString(STATE_PENDING_GUEST_IMPORT_INST, pendingGuestImportInstId);
        }
    }

    @Override
    protected void onOronixResume() {
        if (isArm64) refreshLocalStateAsync();
        render();
    }

    @Override
    protected void onDestroy() {
        fetchGen++;
        localGen++;
        if (fetchCancel != null) fetchCancel.cancel();
        UiKit.StyledDialog dlg = activeRedirectDialog;
        activeRedirectDialog = null;
        if (dlg != null && dlg.isShowing()) {
            try { dlg.dismiss(); } catch (Throwable ignored) {}
        }
        File toDelete = null;
        synchronized (importTempLock) {
            activityDestroyed = true;
            if (!importWorkerInFlight && pendingImportTmp != null) {
                toDelete = pendingImportTmp;
                pendingImportTmp = null;
            }
        }
        if (toDelete != null) toDelete.delete();
        super.onDestroy();
    }

    private Instance currentInstance() {
        return instanceId != null ? InstanceStore.find(this, instanceId) : null;
    }

    private void openNetworkSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
    }

    /* ======================== ASYNC LOCAL STATE & CATALOG LOAD ======================== */

    private void refreshLocalStateAsync() {
        if (!isArm64) return;
        int gen = ++localGen;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> loadLocalGpuState(app), next -> {
            if (gen != localGen || !isAlive()) return;
            localState = next != null ? next : new LocalGpuState();
            localStateLoaded = true;
            render();
        }, null);
    }

    private static LocalGpuState loadLocalGpuState(Context app) {
        LocalGpuState ls = new LocalGpuState();
        ls.host = GpuDriverStore.host(app);
        ls.activeHost = TurnipStore.readActiveHostDriver(app);
        ls.hostBlockedErr = TurnipStore.hostTurnipBlockedError(app);
        ls.sysBlockedErr = TurnipStore.hostSysVkBlockedError(app);
        ls.hasSystemVulkanFeature = TurnipStore.hasSystemVulkanFeature(app);
        ls.liveWaylandGpuLabel = WaylandServer.isRunning() ? WaylandServer.gpuStatusLabel(app) : "";

        ls.kernelDevices = GpuDeviceProbe.probeKernelDevices();
        ls.globalGuest = GpuDriverStore.globalGuest(app);

        List<Instance> allInstances = InstanceStore.list(app);
        List<InstanceGpuRowState> rows = new ArrayList<>(allInstances.size());
        String globalVkIcd = PrefsStore.getVkIcd(app);
        for (Instance inst : allInstances) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            String mode = inst.effectiveGuestGpuMode();
            GpuDriverStore.Installed pinned = GpuDriverStore.pinnedGuest(app, inst);
            GpuDriverStore.Installed resolved = GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode) ? pinned
                : GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode) ? ls.globalGuest : null;
            if (customIcd.isEmpty() && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
                ls.defaultFollowCount++;
                if (SessionManager.isRunning(inst.id)) ls.anyRunningDefault = true;
            }
            rows.add(new InstanceGpuRowState(inst, customIcd, mode, pinned, resolved));
        }
        ls.instanceRows = rows;
        return ls;
    }

    /** Loads the catalog of the current packages channel root, or with {@code refresh} moves the channel first. */
    private void fetchCatalog(boolean refresh) {
        if (fetchCancel != null) fetchCancel.cancel();
        int gen = ++fetchGen;
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        fetchCancel = cancel;
        loading = true;
        loadError = "";
        render();

        Context app = getApplicationContext();
        AsyncActionRunner.runBackground(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            String err = "";
            try {
                if (refresh) SharedNixStore.refreshPackages(app, cancel);
                else PackagesRootStore.ensureLoaded(app);
            } catch (Throwable e) {
                if (e instanceof HttpClient.CancelledException || cancel.isCancelled()) return;
                err = safeErr(e);
            }
            GpuCatalogLogic.GpuCatalog cat = GpuDriverStore.catalog();
            GpuCatalogLogic.GpuId id = GpuDeviceProbe.gpuId(gpu);
            if (refresh && err.isEmpty()) UpdateHubStore.refreshSnapshotAsync(app);
            String fErr = err;
            main.post(() -> {
                if (!isAlive() || gen != fetchGen) return;
                gpuRenderer = gpu != null ? gpu : "";
                catalog = cat;
                gpuId = id;
                loading = false;
                if (!fErr.isEmpty() && catalog != null) {
                    toast(I18n.t(S.turnip_refresh_failed_cached, fErr), true);
                } else {
                    loadError = fErr;
                }
                refreshLocalStateAsync();
                render();
            });
        });
    }

    /* ======================== RENDER PIPELINE ======================== */

    private void render() {
        renderPage();
    }

    @Override
    protected void onRenderPage(FormBuilder form) {
        Instance inst = currentInstance();
        if (instanceId != null && inst == null) {
            finish();
            return;
        }

        page.setTitle(I18n.t(S.turnip_title_unified));
        page.setSubtitle(inst != null ? inst.name : null);

        if (!isArm64) {
            form.addCard(4).info(I18n.t(S.turnip_unsupported_arch),
                I18n.t(S.turnip_unsupported_arch_sub, InstanceProvisioner.deviceAbi()));
            return;
        }

        LocalGpuState ls = localState;
        String hostMode = PrefsStore.getHostGpuMode(this);
        GpuCatalogLogic.OneTapGpuPlan plan = GpuCatalogLogic.planOneTapGpu(
            catalog,
            new GpuCatalogLogic.OneTapGpuInput(
                gpuId, hostMode, Build.VERSION.SDK_INT, ls.host != null && !ls.hostBlockedErr.isEmpty(),
                GpuDriverStore.state(ls.host), GpuDriverStore.state(ls.globalGuest), ls.defaultFollowCount > 0));

        renderDeviceAndCatalogHeader(form, inst, ls);
        renderOneTapSection(form, plan, ls);
        renderHostSection(form, ls, hostMode);
        renderGuestSection(form, inst, ls);

        form.footer(I18n.t(S.turnip_footer_host));
    }

    /* ======================== SECTION 1: DEVICE & CATALOG HEADER ======================== */

    private void renderDeviceAndCatalogHeader(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        String soc = GpuDeviceProbe.deviceSocModel();
        String hwRenderer = !gpuRenderer.isEmpty() ? gpuRenderer : soc;
        StringBuilder devSub = new StringBuilder();
        if (!soc.isEmpty() && !soc.equals(hwRenderer)) devSub.append("SoC ").append(soc).append(" \u00b7 ");
        devSub.append("Android ").append(apiToAndroidVersion(Build.VERSION.SDK_INT))
            .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (!ls.kernelDevices.isEmpty()) devSub.append(" \u00b7 ").append(String.join(", ", ls.kernelDevices));
        List<GpuCatalogLogic.Driver> matching = catalog != null
            ? catalog.matching(gpuId) : Collections.<GpuCatalogLogic.Driver>emptyList();
        if (catalog != null) {
            String drivers = matching.isEmpty()
                ? I18n.t(S.turnip_device_no_driver, gpuId.display())
                : I18n.t(S.turnip_device_drivers, gpuId.display(), matching.size());
            devSub.append('\n').append(drivers);
        }
        View idPill = gpuId.named() ? pill(gpuId.display(), p.accentSoft, p.accentText) : null;

        FormBuilder.CardBuilder card = form.addCard(4);
        card.info(hwRenderer.isEmpty() ? "ARM64 GPU" : hwRenderer, devSub.toString(), idPill);

        StringBuilder catSub = new StringBuilder();
        View catTrail;
        if (loading && catalog == null) {
            catSub.append(I18n.t(S.turnip_fetching_releases));
            ProgressBar pb = new ProgressBar(this);
            pb.setLayoutParams(new LinearLayout.LayoutParams(dp(18), dp(18)));
            catTrail = pb;
        } else if (catalog != null) {
            catSub.append(I18n.p(S.turnip_catalog_drivers_one, S.turnip_catalog_drivers_other,
                catalog.drivers.size(), catalog.drivers.size()));
            appendProxyTag(catSub, focusedInst);
            if (loading) catSub.append(I18n.t(S.turnip_tag_fetching));
            catTrail = UiKit.pill(this, I18n.t(S.turnip_catalog_ready),
                p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 22, 11f, 999f);
        } else {
            catSub.append(!loadError.isEmpty() ? loadError : I18n.t(S.turnip_catalog_missing));
            appendProxyTag(catSub, focusedInst);
            catTrail = pill(S.turnip_catalog_missing_short, p.surfaceMuted, p.textSecondary);
        }
        card.row(I18n.t(S.turnip_catalog_source), catSub.toString(), catTrail, () -> fetchCatalog(true));
    }

    private void appendProxyTag(StringBuilder sb, Instance focusedInst) {
        String effProxy = focusedInst != null ? focusedInst.effectiveProxy(this) : PrefsStore.getProxy(this);
        if (!effProxy.isEmpty()) sb.append(I18n.t(S.turnip_tag_proxy));
    }

    /* ======================== SECTION 2: ONE-TAP SETUP / SYNC CARD ======================== */

    private void renderOneTapSection(FormBuilder form, GpuCatalogLogic.OneTapGpuPlan plan, LocalGpuState ls) {
        boolean zh = I18n.isChinese();
        switch (plan.actionType) {
            case INSTALL:
            case UPDATE: {
                boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL;
                LinearLayout card = UiKit.groupedCard(this, p);
                card.setPadding(dp(18), dp(16), dp(18), dp(16));

                GpuCatalogLogic.Choice first = plan.host != null ? plan.host : plan.guest;
                View defaultBadge = first == null ? null : pill(first.driver.name, p.accentSoft, p.accentText);
                addFull(card, cardHeaderRow(0, 0,
                    I18n.t(isInstall ? S.turnip_onetap_install_title : S.turnip_onetap_sync_title), 16f, defaultBadge));

                StringBuilder lines = new StringBuilder();
                if (plan.needsHostAction && plan.host != null) {
                    lines.append(I18n.t(plan.hostIsUpdate
                            ? S.turnip_onetap_line_host_update : S.turnip_onetap_line_host_install,
                        plan.host.driver.name, plan.host.version.version));
                } else if (plan.hostUsesSystem) {
                    lines.append(I18n.t(S.turnip_onetap_line_host_sysvk));
                } else if (plan.requiredHostMinApi > Build.VERSION.SDK_INT) {
                    lines.append(I18n.t(S.turnip_min_api_incompat,
                        apiToAndroidVersion(plan.requiredHostMinApi), plan.requiredHostMinApi, Build.VERSION.SDK_INT));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_host_ready));
                }

                lines.append('\n');
                if (plan.needsGuestAction && plan.guest != null) {
                    String gLine = plan.guest.driver.name;
                    boolean upd = plan.guestIsUpdate;
                    lines.append(ls.defaultFollowCount > 0
                        ? I18n.p(
                            upd ? S.turnip_onetap_line_guest_default_update_cover_one : S.turnip_onetap_line_guest_default_install_cover_one,
                            upd ? S.turnip_onetap_line_guest_default_update_cover_other : S.turnip_onetap_line_guest_default_install_cover_other,
                            ls.defaultFollowCount, gLine, plan.guest.version.version, ls.defaultFollowCount)
                        : I18n.t(upd ? S.turnip_onetap_line_guest_default_update : S.turnip_onetap_line_guest_default_install,
                            gLine, plan.guest.version.version));
                } else if (plan.guestKeptLocal) {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_custom, globalGuestName(ls)));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_ready));
                }

                addFull(card, bodyText(lines.toString(), 13f, 2.5f, 8, 14));

                LinearLayout btn = UiKit.tonalButton(this,
                    I18n.t(isInstall ? S.turnip_onetap_btn_setup : S.turnip_onetap_btn_sync),
                    R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
                btn.setOnClickListener(v -> showOneTapConfirmDialog(plan, ls));
                addFull(card, btn);

                form.addView(card, 10);
                break;
            }
            case UP_TO_DATE:
                form.addCard(10).info(
                    I18n.t(S.turnip_onetap_uptodate_title),
                    I18n.t(S.turnip_onetap_uptodate_sub, gpuId.display()),
                    UiKit.pill(this, I18n.t(S.turnip_onetap_uptodate_pill),
                        p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 24, 11.5f, 999f));
                break;
            case INCOMPATIBLE_API:
                form.banner(I18n.t(S.turnip_min_api_incompat,
                    apiToAndroidVersion(plan.requiredHostMinApi), plan.requiredHostMinApi, Build.VERSION.SDK_INT),
                    p.dangerSoft, p.danger, 10, 0);
                break;
            case HOST_DISABLED:
                form.banner(I18n.t(S.turnip_onetap_host_disabled_banner), p.surfaceMuted, p.textSecondary, 10, 0);
                break;
            case NO_MATCHING_DRIVER:
                form.banner(I18n.t(S.turnip_device_no_driver, gpuId.display()), p.surfaceMuted, p.textSecondary, 10, 0);
                break;
            case NO_CATALOG:
            default:
                renderCatalogMissingCard(form);
                break;
        }
    }

    private void renderCatalogMissingCard(FormBuilder form) {
        FormBuilder.CardBuilder card = form.addCard(10);
        if (loading) {
            LinearLayout row = UiKit.buttonRow(this);
            row.setPadding(dp(18), dp(16), dp(18), dp(16));
            ProgressBar pb = new ProgressBar(this);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(20), dp(20));
            plp.setMarginEnd(dp(12));
            row.addView(pb, plp);
            row.addView(UiKit.text(this, I18n.t(S.turnip_fetching_releases), 14f, p.textSecondary, UiKit.SANS));
            card.custom(row, false);
        } else {
            card.info(I18n.t(S.turnip_fetch_failed),
                    loadError.isEmpty() ? I18n.t(S.turnip_catalog_missing) : loadError)
                .nav(I18n.t(S.common_retry), null, () -> fetchCatalog(true))
                .lastRow().setTitleColor(p.accentText);
            card.nav(I18n.t(S.turnip_net_settings), null, this::openNetworkSettings);
        }
    }

    private CheckBox addOneTapDialogBlock(LinearLayout box, String hdr, int topPadDp,
                                          String cbTextOrNull, String metaSub,
                                          String readyNote, int readyColor) {
        TextView hdrTv = UiKit.text(this, hdr, 12.5f, p.textSecondary, UiKit.SANS_MED);
        hdrTv.setPadding(dp(2), dp(topPadDp), dp(2), dp(6));
        box.addView(hdrTv);

        LinearLayout inner = UiKit.groupedCard(this, p);
        inner.setBackground(UiKit.roundRect(this, p.bg, 12f));
        inner.setPadding(dp(12), dp(10), dp(12), dp(10));

        CheckBox cb = null;
        if (cbTextOrNull != null) {
            cb = new CheckBox(this);
            cb.setText(cbTextOrNull);
            cb.setTextColor(p.textPrimary);
            cb.setTextSize(13.5f);
            cb.setChecked(true);
            addFull(inner, cb);

            TextView metaTv = UiKit.text(this, metaSub, 11.5f, p.textTertiary, UiKit.SANS);
            metaTv.setLineSpacing(dp(1.5f), 1f);
            metaTv.setPadding(dp(32), dp(2), dp(4), 0);
            inner.addView(metaTv);
        } else {
            TextView noteTv = UiKit.text(this, readyNote, 13f, readyColor, UiKit.SANS_MED);
            noteTv.setPadding(dp(2), dp(2), dp(2), dp(2));
            inner.addView(noteTv);
        }
        addFull(box, inner);
        return cb;
    }

    private void showOneTapConfirmDialog(GpuCatalogLogic.OneTapGpuPlan plan, LocalGpuState ls) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        boolean hasHostTask = plan.needsHostAction && plan.host != null;
        CheckBox hostCb = addOneTapDialogBlock(box, I18n.t(S.turnip_onetap_dlg_host_hdr), 0,
            hasHostTask ? I18n.t(plan.hostIsUpdate
                ? S.turnip_onetap_dlg_host_update_cb : S.turnip_onetap_dlg_host_install_cb,
                plan.host.driver.name, plan.host.version.version) : null,
            I18n.t(S.turnip_onetap_dlg_store_sub),
            I18n.t(plan.hostUsesSystem ? S.turnip_onetap_dlg_host_sysvk_note : S.turnip_onetap_dlg_host_ready_note),
            p.greenPillText);

        boolean hasGuestTask = plan.needsGuestAction && plan.guest != null;
        CheckBox guestCb = addOneTapDialogBlock(box, I18n.t(S.turnip_onetap_dlg_guest_default_hdr), 14,
            hasGuestTask ? I18n.t(plan.guestIsUpdate
                ? S.turnip_onetap_dlg_guest_default_update_cb : S.turnip_onetap_dlg_guest_default_install_cb,
                plan.guest.driver.name, plan.guest.version.version) : null,
            I18n.t(S.turnip_onetap_dlg_store_sub),
            plan.guestKeptLocal
                ? I18n.t(S.turnip_onetap_dlg_guest_default_custom_note, globalGuestName(ls))
                : I18n.t(S.turnip_onetap_dlg_guest_default_ready_note),
            plan.guestKeptLocal ? p.textSecondary : p.greenPillText);

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(box);

        boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL;
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p,
            I18n.t(isInstall ? S.turnip_onetap_dlg_title_setup : S.turnip_onetap_dlg_title_sync), sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);

        LinearLayout primaryBtn = sd.addPrimaryAction(p, I18n.t(S.turnip_onetap_dlg_start_btn, 0), () -> {
            boolean doHost = hostCb != null && hostCb.isChecked();
            boolean doGuest = guestCb != null && guestCb.isChecked();
            if (!doHost && !doGuest) {
                toast(I18n.t(S.turnip_onetap_dlg_nothing_selected), false);
                return;
            }
            sd.dismiss();
            executeOneTapPlan(plan, doHost, doGuest, ls);
        });

        CompoundButton.OnCheckedChangeListener onCheck = (b, ch) -> updateOneTapStartBtn(primaryBtn, hostCb, guestCb);
        if (hostCb != null) hostCb.setOnCheckedChangeListener(onCheck);
        if (guestCb != null) guestCb.setOnCheckedChangeListener(onCheck);
        updateOneTapStartBtn(primaryBtn, hostCb, guestCb);
        sd.show();
    }

    private static void updateOneTapStartBtn(LinearLayout btn, CheckBox hostCb, CheckBox guestCb) {
        int sel = (hostCb != null && hostCb.isChecked() ? 1 : 0) + (guestCb != null && guestCb.isChecked() ? 1 : 0);
        btn.setAlpha(sel > 0 ? 1f : 0.45f);
        for (int i = 0; i < btn.getChildCount(); i++) {
            View c = btn.getChildAt(i);
            if (c instanceof TextView) {
                ((TextView) c).setText(I18n.t(S.turnip_onetap_dlg_start_btn, sel));
                break;
            }
        }
    }

    private void executeOneTapPlan(GpuCatalogLogic.OneTapGpuPlan plan, boolean doHost,
                                   boolean doGuest, LocalGpuState ls) {
        Context app = getApplicationContext();
        boolean[] okFlags = new boolean[2]; // 0 = host, 1 = guest
        int[] state = { HOST_IDLE, 0 };     // 0 = hostState, 1 = completed
        String[] liveGpu = { "" };
        List<String> errs = new ArrayList<>();
        int totalSteps = (doHost ? 1 : 0) + (doGuest ? 1 : 0);

        runOp(I18n.t(S.turnip_onetap_op_title), true, (cancel, progress) -> {
            try {
                int step = 0;
                if (doHost) {
                    runOneTapTarget(app, true, plan.host.version.hostOut, ++step, totalSteps,
                        cancel, progress, okFlags, state, errs);
                }
                if (doGuest) {
                    runOneTapTarget(app, false, plan.guest.version.guestOut, ++step, totalSteps,
                        cancel, progress, okFlags, state, errs);
                }
                if (okFlags[0]) {
                    state[0] = evaluateAndMaybeRestartWayland(app, progress);
                    liveGpu[0] = WaylandServer.gpuStatusLabel(app);
                }
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();

            boolean hOk = okFlags[0];
            boolean gOk = okFlags[1];
            int hs = state[0];
            boolean needRestart = hOk && (hs == HOST_WINDOWS_OPEN || hs == HOST_RESTART_FAILED);
            boolean hasRunningGuest = gOk && ls.anyRunningDefault;
            String runningSuffix = hasRunningGuest ? ("\n\n" + I18n.t(S.turnip_onetap_done_running_note)) : "";

            if (!errs.isEmpty()) {
                String msg = I18n.t(S.turnip_onetap_done_partial, state[1], errs.size(),
                    String.join("\n", errs)) + runningSuffix;
                if (needRestart) {
                    promptRestartWayland(I18n.t(S.turnip_op_failed), msg + "\n\n" + I18n.t(S.turnip_updated_host_msg));
                } else {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_op_failed), msg,
                        I18n.t(S.common_ok), false, null);
                }
                return;
            }
            if (needRestart) {
                promptRestartWayland(I18n.t(S.turnip_updated_host_title),
                    I18n.t(S.turnip_updated_host_msg) + runningSuffix);
            } else if (hOk && hs == HOST_RESTARTED_OK) {
                String msg = I18n.t(gOk ? S.turnip_onetap_done_host_guest_default_toast : S.turnip_host_live_toast, liveGpu[0]);
                if (hasRunningGuest) msg += " \u00b7 " + I18n.t(S.turnip_onetap_done_running_note);
                toast(msg, true);
            } else if (hOk && !gOk) {
                toast(I18n.t(S.turnip_installed_host_next,
                    I18n.t(S.turnip_installed_toast, plan.host.version.version, plan.host.driver.name)), true);
            } else if (gOk) {
                String msg = I18n.t(S.turnip_onetap_done_guest_default_toast,
                    plan.guest.driver.name + " \u00b7 " + plan.guest.version.version);
                if (hasRunningGuest) msg += " \u00b7 " + I18n.t(S.turnip_onetap_done_running_note);
                toast(msg, true);
            } else {
                toast(I18n.t(S.turnip_onetap_done_toast), false);
            }
        });
    }

    private static void runOneTapTarget(Context app, boolean isHost, String out, int stepIndex, int totalSteps,
                                        HttpClient.CancelToken cancel, InstanceProvisioner.InstallListener progress,
                                        boolean[] okFlags, int[] state, List<String> errs) throws Exception {
        cancel.check();
        String stage = I18n.t(S.turnip_stage_fetch);
        if (totalSteps > 1) {
            stage = I18n.t(isHost ? S.turnip_onetap_stage_host : S.turnip_onetap_stage_guest_default,
                stepIndex, totalSteps, stage);
        }
        progress.onStage(stage, ((stepIndex - 1) * 90) / totalSteps + 1);
        try {
            if (isHost) GpuDriverStore.installHost(app, out, cancel);
            else GpuDriverStore.installGlobalGuest(app, out, cancel);
            okFlags[isHost ? 0 : 1] = true;
            state[1]++;
        } catch (HttpClient.CancelledException ce) {
            throw ce;
        } catch (Exception e) {
            if (totalSteps == 1) throw e;
            errs.add("\u2022 " + I18n.t(isHost ? S.turnip_side_host : S.turnip_guest_global_default_label)
                + ": " + safeErr(e));
        }
    }

    /* ======================== SECTION 3: HOST GPU DRIVER ======================== */

    private void renderHostSection(FormBuilder form, LocalGpuState ls, String hostMode) {
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
            || GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode);
        boolean hasSysVk = sysAllowed && ls.hasSystemVulkanFeature;
        GpuDriverStore.Installed hi = ls.host;
        boolean showSysVk = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode) || (hasSysVk && hi == null);
        String liveGpuLine = !ls.liveWaylandGpuLabel.isEmpty() ? ("\n" + ls.liveWaylandGpuLabel) : "";

        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_host_driver));
        String title, sub;
        int pillRes, pillBg = p.surfaceMuted, pillFg = p.textSecondary;
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostMode)) {
            title = I18n.t(S.turnip_status_host_off);
            sub = I18n.t(S.turnip_using_shm);
            pillRes = S.turnip_pill_off;
        } else if (showSysVk) {
            title = I18n.t(S.turnip_status_sysvk_ready);
            if (!ls.sysBlockedErr.isEmpty()) {
                sub = I18n.t(S.turnip_status_sysvk_load_stopped, ls.sysBlockedErr);
                pillRes = S.turnip_pill_load_stopped; pillBg = p.dangerSoft; pillFg = p.danger;
            } else {
                String extraCustom = hi != null
                    ? ("\n" + hi.displayName(catalog) + " \u00b7 " + formatDriverDetail(hi)) : "";
                sub = I18n.t(S.turnip_status_sysvk_sub) + liveGpuLine + extraCustom;
                pillRes = S.turnip_pill_sysvk; pillBg = p.greenPill; pillFg = p.greenPillText;
            }
        } else if (hi != null && !ls.hostBlockedErr.isEmpty()) {
            title = hi.displayName(catalog);
            sub = I18n.t(S.turnip_load_stopped_sub, ls.hostBlockedErr, formatDriverDetail(hi));
            pillRes = S.turnip_pill_load_stopped; pillBg = p.dangerSoft; pillFg = p.danger;
        } else if (hi != null) {
            title = hi.displayName(catalog);
            sub = formatDriverDetail(hi) + liveGpuLine;
            boolean local = hi.isLocal();
            pillRes = local ? S.turnip_pill_local : S.turnip_pill_installed;
            pillBg = local ? p.accentSoft : p.greenPill;
            pillFg = local ? p.accentText : p.greenPillText;
        } else {
            title = I18n.t(S.turnip_not_configured);
            sub = I18n.t(S.turnip_using_shm);
            pillRes = S.turnip_pill_not_installed;
        }
        card.info(title, sub, pill(pillRes, pillBg, pillFg));

        card.nav(I18n.t(S.turnip_host_mode_title), PrefsStore.hostGpuModeSubtitle(hostMode),
            PrefsStore.hostGpuModeLabel(hostMode), this::showHostGpuModeDialog);

        if (hi != null) addUpdateRowIfAvailable(card, true, hi);

        card.nav(I18n.t(S.turnip_import_custom), null,
            () -> openDriverFilePicker(true, null));

        if (hi != null && !ls.hostBlockedErr.isEmpty()) {
            card.nav(I18n.t(S.turnip_retry_host_load), null,
                () -> retryHostLoadAsync(false));
        }
        if (!ls.sysBlockedErr.isEmpty()) {
            card.nav(I18n.t(S.turnip_retry_sysvk_load), null,
                () -> retryHostLoadAsync(true));
        }
        if (hi != null) {
            card.action(I18n.t(S.turnip_rm_host), null, true,
                () -> confirmRemoveDriver(true));
        }
        addCatalogToggleRow(card, true);

        if (hostCatalogExpanded) renderDriverBrowser(form, true, null, ls);
    }

    private void retryHostLoadAsync(boolean sysVk) {
        Context app = getApplicationContext();
        runQuickOp(() -> {
            if (sysVk) TurnipStore.clearSysVkCrashedOnLoad(app);
            else TurnipStore.clearHostCrashedOnLoad(app);
            WaylandServer.clearCachedGpuFlags();
            UpdateHubStore.refreshSnapshotAsync(app);
            return I18n.t(S.turnip_retry_load_toast);
        });
    }

    /** "Kind · date · API n+ · Vk x · store hash" for an installed driver. */
    private static String formatDriverDetail(GpuDriverStore.Installed d) {
        StringBuilder sb = new StringBuilder(TurnipLogic.kindShortName(d.kind));
        GpuCatalogLogic.Version v = d.state.listed;
        if (v != null) {
            if (!v.date.isEmpty()) sb.append(" \u00b7 ").append(v.date);
            if (v.hostMinApi > 0 && v.hostOut.equals(d.out)) sb.append(" \u00b7 API ").append(v.hostMinApi).append('+');
            if (!v.vulkanApiVersion.isEmpty()) sb.append(" \u00b7 Vk ").append(v.vulkanApiVersion);
        }
        String base = d.out.substring(d.out.lastIndexOf('/') + 1);
        sb.append(" \u00b7 ").append(base.length() > 8 ? base.substring(0, 8) : base);
        return sb.toString();
    }

    /* ======================== SHARED HOST & GUEST LINE BROWSER / ACTIONS ======================== */

    private void addUpdateRowIfAvailable(FormBuilder.CardBuilder card, boolean forHost,
                                         GpuDriverStore.Installed installed) {
        GpuCatalogLogic.Side side = forHost ? GpuCatalogLogic.Side.HOST : GpuCatalogLogic.Side.GUEST;
        GpuCatalogLogic.Version v = GpuCatalogLogic.update(catalog, installed.state, side, Build.VERSION.SDK_INT);
        if (v == null) return;
        GpuCatalogLogic.Driver d = catalog.driver(v.driverId);
        card.row(I18n.t(S.turnip_update_available, v.version),
            I18n.t(S.turnip_update_sub, installed.state.version, d.name),
            UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText,
                R.drawable.ic_download, 28, 12f, 999f),
            () -> confirmInstallVersion(forHost, d, v, null));
    }

    private void addCatalogToggleRow(FormBuilder.CardBuilder card, boolean forHost) {
        boolean expanded = forHost ? hostCatalogExpanded : guestCatalogExpanded;
        String toggleLabel = (expanded ? "\u25be " : "\u25b8 ")
            + I18n.t(expanded ? S.turnip_browse_host_versions_hide : S.turnip_browse_host_versions_expand);
        card.row(I18n.t(forHost ? S.turnip_browse_host_versions : S.turnip_browse_guest_versions),
            null,
            UiKit.pill(this, toggleLabel,
                expanded ? p.accentSoft : p.surfaceMuted,
                expanded ? p.accentText : p.textSecondary, 0, 26, 11.5f, 999f),
            () -> {
                if (forHost) hostCatalogExpanded = !hostCatalogExpanded;
                else guestCatalogExpanded = !guestCatalogExpanded;
                render();
            });
    }

    /**
     * The drivers with a {@code forHost} build: those matching this GPU, or all of them when the user asks, each
     * with its versions.
     */
    private void renderDriverBrowser(FormBuilder form, boolean forHost,
                                     Instance guestTargetOrNull, LocalGpuState ls) {
        if (catalog == null) {
            renderCatalogMissingCard(form);
            return;
        }
        GpuCatalogLogic.Side side = forHost ? GpuCatalogLogic.Side.HOST : GpuCatalogLogic.Side.GUEST;
        int sdkInt = Build.VERSION.SDK_INT;
        boolean showAll = forHost ? hostShowAll : guestShowAll;
        List<GpuCatalogLogic.Driver> matching = catalog.matching(gpuId);
        GpuCatalogLogic.Choice def = catalog.defaultFor(gpuId, side, sdkInt);

        GpuDriverStore.Installed installed;
        if (forHost) {
            installed = ls.host;
        } else if (guestTargetOrNull != null) {
            InstanceGpuRowState r = ls.findRow(guestTargetOrNull.id);
            installed = r != null ? r.pinned : null;
        } else {
            installed = ls.globalGuest;
        }
        GpuCatalogLogic.Installed inst = GpuDriverStore.state(installed);

        boolean zh = I18n.isChinese();
        int shown = 0;
        for (GpuCatalogLogic.Driver d : catalog.drivers) {
            boolean matches = matching.contains(d);
            if (!d.provides(side) || (!showAll && !matches)) continue;
            shown++;
            addDriverMiniHeader(form, d, def != null && def.driver == d, matches, zh);
            FormBuilder.CardBuilder card = form.addCard(0);
            boolean first = true;
            for (GpuCatalogLogic.Version v : d.versions) {
                if (v.out(side).isEmpty()) continue;
                boolean apiBlocked = forHost && v.hostMinApi > 0 && v.hostMinApi > sdkInt;
                boolean isInstalled = d.id.equals(inst.driverId) && v.version.equals(inst.version);

                StringBuilder sub = new StringBuilder();
                if (first) sub.append(I18n.t(S.turnip_latest_prefix));
                first = false;
                if (!v.date.isEmpty()) sub.append(v.date);
                if (forHost && v.hostMinApi > 0) sub.append(" \u00b7 API ").append(v.hostMinApi).append('+');
                if (!v.vulkanApiVersion.isEmpty()) sub.append(" \u00b7 Vk ").append(v.vulkanApiVersion);
                if (apiBlocked) {
                    sub.append('\n').append(I18n.t(S.turnip_min_api_incompat,
                        apiToAndroidVersion(v.hostMinApi), v.hostMinApi, sdkInt));
                }

                View trailing;
                if (apiBlocked) {
                    trailing = smallPill(I18n.t(S.turnip_min_api_android_ver, apiToAndroidVersion(v.hostMinApi)),
                        p.dangerSoft, p.danger, 22);
                } else if (isInstalled) {
                    trailing = UiKit.pill(this, I18n.t(S.turnip_pill_installed),
                        p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
                } else {
                    trailing = tintedIcon(R.drawable.ic_download, p.accentText, 20);
                }

                card.row(v.version, sub.toString(), trailing, () -> {
                    if (apiBlocked) {
                        toast(I18n.t(S.turnip_min_api_incompat,
                            apiToAndroidVersion(v.hostMinApi), v.hostMinApi, sdkInt), true);
                    } else {
                        confirmInstallVersion(forHost, d, v, forHost ? null : guestTargetOrNull);
                    }
                });
                if (apiBlocked) card.lastRow().setTitleColor(p.textTertiary);
            }
        }
        if (shown == 0) form.addCard(6).info(I18n.t(S.turnip_device_no_driver, gpuId.display()), null);

        FormBuilder.CardBuilder toggle = form.addCard(8);
        toggle.nav(I18n.t(showAll ? S.turnip_show_matching_drivers : S.turnip_show_all_drivers), null, () -> {
            if (forHost) hostShowAll = !hostShowAll;
            else guestShowAll = !guestShowAll;
            render();
        });
    }

    private void showHostGpuModeDialog() {
        String cur = PrefsStore.getHostGpuMode(this);
        String[] modes = {
            GuestConfigLogic.HOST_GPU_MODE_AUTO,
            GuestConfigLogic.HOST_GPU_MODE_SYSTEM,
            GuestConfigLogic.HOST_GPU_MODE_CUSTOM,
            GuestConfigLogic.HOST_GPU_MODE_OFF
        };
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_host_mode_title));
        for (String m : modes) sb.addOption(m, PrefsStore.hostGpuModeLabel(m), PrefsStore.hostGpuModeSubtitle(m));
        sb.selectedKey(cur).onSelect(opt -> {
            String chosen = opt.key;
            if (cur.equals(chosen)) return;
            PrefsStore.setHostGpuMode(this, chosen);
            WaylandServer.clearCachedGpuFlags();
            UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
            setResult(RESULT_OK);
            render();
            refreshLocalStateAsync();
            String modeLabel = PrefsStore.hostGpuModeLabel(chosen);
            if (WaylandServer.isRunning()) {
                promptRestartWayland(I18n.t(S.turnip_host_mode_title),
                    I18n.t(S.turnip_host_mode_restart_msg, modeLabel));
            } else {
                toast(I18n.t(S.turnip_host_mode_changed_toast, modeLabel), false);
            }
        }).show();
    }

    /** Installs {@code v} as the host driver, the global default guest driver, or pinned to {@code targetInstOrNull}. */
    private void confirmInstallVersion(boolean forHost, GpuCatalogLogic.Driver driver,
                                       GpuCatalogLogic.Version v, Instance targetInstOrNull) {
        if (forHost && v.hostMinApi > 0 && v.hostMinApi > Build.VERSION.SDK_INT) {
            toast(I18n.t(S.turnip_min_api_incompat,
                apiToAndroidVersion(v.hostMinApi), v.hostMinApi, Build.VERSION.SDK_INT), true);
            return;
        }
        String out = v.out(forHost ? GpuCatalogLogic.Side.HOST : GpuCatalogLogic.Side.GUEST);
        String driverDisp = driver.name;
        String targetLbl = forHost ? I18n.t(S.turnip_side_host)
            : (targetInstOrNull != null
                ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
                : I18n.t(S.turnip_target_global_default));

        StringBuilder msg = new StringBuilder();
        boolean danger = driver.matchFor(gpuId) == null;
        if (danger) msg.append(I18n.t(S.turnip_driver_not_matching, driver.name, gpuId.display())).append("\n\n");
        String desc = driver.description(I18n.isChinese());
        msg.append(I18n.t(S.turnip_dl_target, targetLbl)).append('\n')
            .append(I18n.t(S.turnip_dl_version, v.date.isEmpty() ? v.version : I18n.t(S.turnip_tag_date, v.version, v.date)))
            .append('\n')
            .append(I18n.t(S.turnip_dl_driver, driverDisp, desc.isEmpty() ? driver.id : desc)).append('\n')
            .append(out).append("\n\n")
            .append(I18n.t(S.turnip_onetap_dlg_store_sub));

        String pinInstId = targetInstOrNull != null ? targetInstOrNull.id : null;
        String targetShort = forHost ? "" : (targetInstOrNull != null
            ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label));
        UiKit.styledConfirmDialog(this, p,
            I18n.t(forHost ? S.turnip_dl_title : S.turnip_guest_install_title), msg.toString(),
            I18n.t(S.turnip_dl_btn), danger, () -> {
                Context app = getApplicationContext();
                int[] hs = { HOST_IDLE };
                String[] lg = { "" };
                runOp(I18n.t(forHost ? S.turnip_op_install_host : S.turnip_op_install_guest), true, (cancel, progress) -> {
                    try {
                        progress.onStage(I18n.t(S.turnip_stage_fetch), 10);
                        if (forHost) {
                            GpuDriverStore.installHost(app, out, cancel);
                            hs[0] = evaluateAndMaybeRestartWayland(app, progress);
                            lg[0] = WaylandServer.gpuStatusLabel(app);
                        } else if (pinInstId != null) {
                            Instance cur = InstanceStore.find(app, pinInstId);
                            if (cur == null) throw new IOException(I18n.t(S.common_instance_not_found));
                            GpuDriverStore.pinGuest(app, cur, out, cancel);
                        } else {
                            GpuDriverStore.installGlobalGuest(app, out, cancel);
                        }
                        progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> {
                    if (forHost) {
                        onHostDriverChanged(hs[0], lg[0], I18n.t(S.turnip_installed_toast, v.version, driverDisp));
                    } else {
                        setResult(RESULT_OK);
                        refreshLocalStateAsync();
                        toast(I18n.t(S.turnip_guest_installed_toast_target,
                            targetShort, driverDisp + " \u00b7 " + v.version), true);
                    }
                });
            });
    }

    private void confirmRemoveDriver(boolean forHost) {
        UiKit.styledConfirmDialog(this, p,
            I18n.t(forHost ? S.turnip_confirm_rm_host_title : S.turnip_confirm_clear_global_title),
            I18n.t(forHost ? S.turnip_confirm_rm_host_msg : S.turnip_confirm_clear_global_msg),
            I18n.t(S.common_remove), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(forHost ? S.turnip_op_rm : S.turnip_op_clear_global), false, (cancel, progress) -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    if (forHost) GpuDriverStore.removeHost(app);
                    else GpuDriverStore.clearGlobalGuest(app);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    if (forHost && WaylandServer.isRunning()) {
                        promptRestartWayland(I18n.t(S.turnip_removed_host_title), I18n.t(S.turnip_removed_host_msg));
                    } else {
                        toast(I18n.t(forHost ? S.turnip_removed_host_toast : S.turnip_cleared_global_toast), false);
                    }
                });
            });
    }

    /* ======================== SECTION 4: GUEST GPU DRIVERS ======================== */

    private void renderGuestSection(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        if (focusedInst != null) renderFocusedInstanceCard(form, focusedInst, ls.findRow(focusedInst.id), ls);

        GpuDriverStore.Installed cur = ls.globalGuest;
        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_global_default));
        String gTitle, gSub;
        int gPillRes, gPillBg = p.surfaceMuted, gPillFg = p.textSecondary;
        if (cur != null) {
            gTitle = cur.displayName(catalog);
            gSub = formatDriverDetail(cur);
            boolean local = cur.isLocal();
            gPillRes = local ? S.turnip_pill_local : S.turnip_pill_active;
            gPillBg = local ? p.accentSoft : p.greenPill;
            gPillFg = local ? p.accentText : p.greenPillText;
        } else {
            gTitle = I18n.t(S.turnip_not_configured);
            gSub = I18n.t(S.turnip_guest_global_unset_sub);
            gPillRes = S.turnip_pill_not_set;
        }
        card.info(gTitle, gSub, pill(gPillRes, gPillBg, gPillFg));

        if (cur != null) addUpdateRowIfAvailable(card, false, cur);

        String impTitle = focusedInst != null
            ? I18n.t(S.turnip_import_guest_inst, focusedInst.name)
            : I18n.t(S.turnip_import_guest_global);
        card.nav(impTitle, null,
            () -> openDriverFilePicker(false, focusedInst != null ? focusedInst.id : null));

        if (cur != null) {
            card.action(I18n.t(S.turnip_clear_global_default), null,
                true, () -> confirmRemoveDriver(false));
        }
        addCatalogToggleRow(card, false);

        if (guestCatalogExpanded) renderDriverBrowser(form, false, focusedInst, ls);
        if (focusedInst == null && !ls.instanceRows.isEmpty()) renderAllInstancesGuestSection(form, ls);
    }

    private void renderFocusedInstanceCard(FormBuilder form, Instance inst,
                                           InstanceGpuRowState row, LocalGpuState ls) {
        String customIcd = row != null ? row.customIcd
            : (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
        String mode = row != null ? row.guestMode : inst.effectiveGuestGpuMode();

        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_driver_inst, inst.name));
        if (!customIcd.isEmpty()) {
            card.info(I18n.t(S.turnip_guest_custom_icd_title), I18n.t(S.turnip_guest_custom_icd_sub, customIcd),
                pill(S.turnip_pill_custom_icd, p.accentSoft, p.accentText));
            return;
        }

        String statusTitle, statusSub;
        int pillRes, pillBg = p.surfaceMuted, pillFg = p.textSecondary;
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            statusTitle = I18n.t(S.turnip_mode_mesa_short);
            statusSub = I18n.t(S.turnip_guest_inst_status_mesa);
            pillRes = S.turnip_pill_mesa;
        } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            pillRes = S.turnip_pill_pinned;
            if (row != null && row.pinned != null) {
                statusTitle = row.pinned.displayName(catalog);
                statusSub = formatDriverDetail(row.pinned);
                pillBg = p.accentSoft; pillFg = p.accentText;
            } else {
                statusTitle = I18n.t(S.turnip_not_configured);
                statusSub = I18n.t(S.turnip_using_mesa);
                pillRes = S.turnip_pill_not_set;
            }
        } else {
            pillRes = S.turnip_pill_follows_default;
            if (row != null && row.resolved != null) {
                statusTitle = row.resolved.displayName(catalog);
                statusSub = I18n.t(S.turnip_guest_inst_status_default_active);
                pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                statusTitle = I18n.t(S.turnip_mode_mesa_short);
                statusSub = I18n.t(S.turnip_guest_inst_status_default_unset);
            }
        }
        card.info(statusTitle, statusSub, pill(pillRes, pillBg, pillFg))
            .nav(I18n.t(S.turnip_guest_mode_title), guestModeSubtitle(mode, row, ls.globalGuest),
                guestModeShortLabel(mode), () -> showInstantInstanceModeDialog(inst, row, ls));
    }

    private void renderAllInstancesGuestSection(FormBuilder form, LocalGpuState ls) {
        String mesaShort = I18n.t(S.turnip_mode_mesa_short);
        String globalDisp = ls.globalGuest != null ? ls.globalGuest.displayName(catalog) : mesaShort;

        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_instances));
        for (InstanceGpuRowState row : ls.instanceRows) {
            Instance item = row.inst;
            String sub;
            if (!row.customIcd.isEmpty()) {
                sub = I18n.t(S.inst_set_turnip_custom_icd, row.customIcd);
            } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(row.guestMode)) {
                sub = mesaShort;
            } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(row.guestMode)) {
                sub = I18n.t(S.turnip_guest_inst_pinned,
                    row.pinned != null ? row.pinned.displayName(catalog) : mesaShort);
            } else {
                sub = I18n.t(S.turnip_guest_inst_follows_default, globalDisp);
            }
            card.row(item.name, sub, pillChevronTrail(null), () -> {
                if (!row.customIcd.isEmpty()) startActivity(TurnipActivity.intent(this, false, item.id));
                else showInstantInstanceModeDialog(item, row, ls);
            });
        }
    }

    private void showInstantInstanceModeDialog(Instance inst, InstanceGpuRowState row, LocalGpuState ls) {
        String curMode = row != null ? row.guestMode : inst.effectiveGuestGpuMode();
        GpuDriverStore.Installed pinned = row != null ? row.pinned : null;
        String defaultSub = guestModeSubtitle(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, row, ls.globalGuest);
        String pinnedSub = pinned != null
            ? I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, pinned.displayName(catalog))
            : I18n.t(S.turnip_inst_mode_picker_sub_pinned_pick);

        SelectionDialog.builder(this, p, I18n.t(S.turnip_inst_mode_picker_title) + " \u00b7 " + inst.name)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, I18n.t(S.turnip_mode_default_short), defaultSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_PINNED, I18n.t(S.turnip_mode_pinned_short), pinnedSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_MESA,
                I18n.t(S.turnip_mode_mesa_short), I18n.t(S.turnip_mode_mesa_opt_sub))
            .selectedKey(curMode)
            .onSelect(opt -> {
                if (curMode.equals(opt.key)) return;
                if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(opt.key) && pinned == null) {
                    showPinPrompt(inst);
                } else {
                    applyInstantInstanceGuestMode(inst, opt.key, guestModeShortLabel(opt.key));
                }
            }).show();
    }

    /** Pinned mode needs a pinned driver first: the guest browser for {@code inst} installs or imports one. */
    private void showPinPrompt(Instance inst) {
        UiKit.styledConfirmDialog(this, p,
            I18n.t(S.turnip_guest_pin_title), I18n.t(S.turnip_guest_pin_none_msg),
            I18n.t(S.common_ok), false, () -> {
                if (inst.id.equals(instanceId)) {
                    guestCatalogExpanded = true;
                    render();
                } else {
                    startActivity(TurnipActivity.intent(this, false, inst.id));
                }
            });
    }

    private void applyInstantInstanceGuestMode(Instance inst, String mode, String displayLabel) {
        Context app = getApplicationContext();
        String instId = inst.id;
        runQuickOp(() -> {
            Instance cur = InstanceStore.find(app, instId);
            if (cur == null) throw new IOException(I18n.t(S.common_instance_not_found));
            GpuDriverStore.setGuestMode(app, cur, mode);
            UpdateHubStore.refreshSnapshotAsync(app);
            return I18n.t(S.turnip_inst_mode_instant_toast, displayLabel);
        });
    }

    /* ======================== LOCAL IMPORTS WITH 1-TAP ABI REDIRECT ======================== */

    @SuppressWarnings("deprecation")
    private void openDriverFilePicker(boolean forHost, String guestInstIdOrNull) {
        if (!forHost) {
            pendingGuestImportInstId = (guestInstIdOrNull != null && !guestInstIdOrNull.isEmpty())
                ? guestInstIdOrNull : null;
        }
        PrivacyController.beginExternalIntentGrace();
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, forHost ? REQ_PICK_HOST_FILE : REQ_PICK_GUEST_FILE);
        } catch (Throwable t) {
            PrivacyController.clearExternalIntentGrace();
            if (!forHost) pendingGuestImportInstId = null;
            toast(I18n.t(S.ssh_err_picker), true);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK_HOST_FILE && req != REQ_PICK_GUEST_FILE) return;
        PrivacyController.finishExternalIntentGrace();
        boolean forHost = req == REQ_PICK_HOST_FILE;
        String targetInstId = forHost ? null : pendingGuestImportInstId;
        if (!forHost) pendingGuestImportInstId = null;
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        runLocalImport(data.getData(), null, null, forHost, targetInstId);
    }

    private void runLocalImport(Uri uriOrNull, File existingTmpOrNull, String existingName,
                                boolean asHost, String guestPinInstIdOrNull) {
        boolean allowRedirect = existingTmpOrNull == null;
        if (opRunning || !isAlive() || (!allowRedirect && !existingTmpOrNull.isFile())) {
            if (!allowRedirect) deleteImportTmp(existingTmpOrNull);
            return;
        }
        synchronized (importTempLock) {
            if (activityDestroyed) {
                if (!allowRedirect) {
                    if (pendingImportTmp == existingTmpOrNull) pendingImportTmp = null;
                    existingTmpOrNull.delete();
                }
                return;
            }
            importWorkerInFlight = true;
        }
        opRunning = true;

        Context app = getApplicationContext();
        File[] stagedRef = { existingTmpOrNull };
        String[] nameRef = { existingName != null ? existingName : "" };
        boolean[] keepForRedirect = { false };
        int[] hostState = { HOST_IDLE };
        String[] liveGpu = { "" };

        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(asHost ? S.turnip_op_imp_host : S.turnip_op_imp_guest),
            I18n.t(allowRedirect ? S.turnip_stage_verify_save : S.common_preparing),
            true, I18n.t(S.turnip_op_failed),
            (cancel, progress) -> {
                File tmp = existingTmpOrNull;
                try {
                    String displayName = nameRef[0];
                    if (tmp == null) {
                        displayName = queryUriDisplayName(app, uriOrNull);
                        nameRef[0] = displayName;
                        tmp = stageUriToTempFile(app, uriOrNull, cancel);
                        stagedRef[0] = tmp;
                        File staleTmp = null;
                        synchronized (importTempLock) {
                            if (activityDestroyed) throw new HttpClient.CancelledException();
                            if (pendingImportTmp != null && pendingImportTmp != tmp) staleTmp = pendingImportTmp;
                            pendingImportTmp = tmp;
                        }
                        if (staleTmp != null) staleTmp.delete();
                    }
                    progress.onStage(I18n.t(S.turnip_stage_verify_save), 45);
                    installStagedLocalFile(app, tmp, displayName, asHost, guestPinInstIdOrNull,
                        cancel, progress, hostState, liveGpu);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    return Boolean.TRUE;
                } catch (GpuDriverStore.WrongAbiException wae) {
                    if (allowRedirect && tmp != null && tmp.isFile()) keepForRedirect[0] = true;
                    throw wae;
                } finally {
                    boolean deleteNow;
                    synchronized (importTempLock) {
                        importWorkerInFlight = false;
                        deleteNow = !keepForRedirect[0] || activityDestroyed;
                        if (deleteNow && tmp != null && pendingImportTmp == tmp) pendingImportTmp = null;
                    }
                    if (deleteNow && tmp != null) tmp.delete();
                }
            },
            ok -> {
                opRunning = false;
                if (asHost) {
                    onHostDriverChanged(hostState[0], liveGpu[0], I18n.t(S.turnip_imported_host));
                } else {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    toast(I18n.t(S.turnip_imported_guest_toast, resolveGuestTargetShort(guestPinInstIdOrNull)), true);
                }
            },
            () -> {
                deleteImportTmp(stagedRef[0]);
                onOpAborted(!allowRedirect, null);
            },
            err -> {
                File tmp = stagedRef[0];
                if (allowRedirect && err instanceof GpuDriverStore.WrongAbiException && keepForRedirect[0]
                        && tmp != null && tmp.isFile() && isAlive()) {
                    opRunning = false;
                    showAbiRedirectDialog(tmp, nameRef[0], asHost);
                    return;
                }
                deleteImportTmp(tmp);
                onOpAborted(!allowRedirect, err);
            });
    }

    private void showAbiRedirectDialog(File tmpFile, String displayName, boolean failedAsHost) {
        if (!isAlive() || tmpFile == null || !tmpFile.isFile()) {
            deleteImportTmp(tmpFile);
            return;
        }
        UiKit.StyledDialog sd = createTextDialog(
            I18n.t(failedAsHost ? S.turnip_abi_redirect_host_to_guest_title : S.turnip_abi_redirect_guest_to_host_title),
            I18n.t(failedAsHost ? S.turnip_abi_redirect_host_to_guest_msg : S.turnip_abi_redirect_guest_to_host_msg),
            I18n.t(S.common_cancel));
        boolean[] handedOff = { false };
        sd.addPrimaryAction(p,
            I18n.t(failedAsHost ? S.turnip_abi_redirect_host_to_guest_btn : S.turnip_abi_redirect_guest_to_host_btn),
            () -> {
                handedOff[0] = true;
                sd.dismiss();
                runLocalImport(null, tmpFile, displayName, !failedAsHost, failedAsHost ? instanceId : null);
            });
        sd.dialog.setOnDismissListener(d -> {
            if (activeRedirectDialog == sd) activeRedirectDialog = null;
            main.post(() -> { if (!handedOff[0]) deleteImportTmp(tmpFile); });
        });
        sd.show();
        if (!sd.isShowing()) deleteImportTmp(tmpFile);
        else activeRedirectDialog = sd;
    }

    private static void installStagedLocalFile(Context app, File file, String displayName,
                                               boolean asHost, String guestPinInstIdOrNull,
                                               HttpClient.CancelToken cancel,
                                               InstanceProvisioner.InstallListener progress,
                                               int[] hostStateOut, String[] liveGpuOut) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            if (asHost) {
                GpuDriverStore.importHost(app, in, displayName, cancel);
            } else {
                Instance pinTo = null;
                if (guestPinInstIdOrNull != null && !guestPinInstIdOrNull.isEmpty()) {
                    pinTo = InstanceStore.find(app, guestPinInstIdOrNull);
                    if (pinTo == null) throw new IOException(I18n.t(S.common_instance_not_found));
                }
                GpuDriverStore.importGuest(app, in, displayName, pinTo, cancel);
            }
        }
        if (asHost) {
            hostStateOut[0] = evaluateAndMaybeRestartWayland(app, progress);
            liveGpuOut[0] = WaylandServer.gpuStatusLabel(app);
        }
        UpdateHubStore.refreshSnapshotAsync(app);
    }

    private static File stageUriToTempFile(Context app, Uri uri, HttpClient.CancelToken cancel) throws IOException {
        File tmp = new File(app.getCacheDir(),
            "gpu-local-import-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean ok = false;
        try {
            long total = 0L;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
                try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        cancel.check();
                        total += n;
                        if (total > GpuDriverStore.MAX_DRIVER_BYTES) {
                            throw new IOException(I18n.t(S.distro_err_gpu_driver_too_large));
                        }
                        out.write(buf, 0, n);
                    }
                }
            }
            if (total == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
            ok = true;
            return tmp;
        } finally {
            if (!ok) tmp.delete();
        }
    }

    private void deleteImportTmp(File tmp) {
        if (tmp == null) return;
        synchronized (importTempLock) {
            if (pendingImportTmp == tmp) pendingImportTmp = null;
        }
        tmp.delete();
    }

    private String resolveGuestTargetShort(String pinInstIdOrNull) {
        if (pinInstIdOrNull != null && !pinInstIdOrNull.isEmpty()) {
            Instance inst = InstanceStore.find(this, pinInstIdOrNull);
            if (inst != null) return inst.name;
        }
        return I18n.t(S.turnip_guest_global_default_label);
    }

    /* ======================== WAYLAND RESTART & SHARED UI HELPERS ======================== */

    private void onHostDriverChanged(int hostState, String liveGpu, String toastMsg) {
        UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
        setResult(RESULT_OK);
        refreshLocalStateAsync();
        if (hostState == HOST_RESTARTED_OK) {
            toast(I18n.t(S.turnip_host_live_toast, liveGpu), true);
        } else if (hostState == HOST_WINDOWS_OPEN || hostState == HOST_RESTART_FAILED) {
            promptRestartWayland(I18n.t(S.turnip_updated_host_title), I18n.t(S.turnip_updated_host_msg));
        } else {
            toast(I18n.t(S.turnip_installed_host_next, toastMsg), true);
        }
    }

    private static int evaluateAndMaybeRestartWayland(Context app, InstanceProvisioner.InstallListener progress) {
        if (!WaylandServer.isRunning()) return HOST_IDLE;
        if (WaylandServer.windowCount() != 0) return HOST_WINDOWS_OPEN;
        if (!AppProcessRunner.listRunningApps(null).isEmpty()) return HOST_WINDOWS_OPEN;
        if (progress != null) progress.onStage(I18n.t(S.turnip_stage_restart_wl), 98);
        return WaylandServer.restart(app) ? HOST_RESTARTED_OK : HOST_RESTART_FAILED;
    }

    private void promptRestartWayland(String title, String message) {
        UiKit.StyledDialog sd = createTextDialog(title, message, I18n.t(S.turnip_later));
        sd.addPrimaryAction(p, I18n.t(S.turnip_restart_wayland_now), () -> {
            sd.dismiss();
            Context app = getApplicationContext();
            String[] st = { "" };
            runOp(I18n.t(S.turnip_restarting_wl), false, (cancel, progress) -> {
                progress.onStage(I18n.t(S.turnip_stage_restart_wl), 50);
                WaylandServer.restart(app);
                st[0] = WaylandServer.gpuStatusLabel(app);
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            }, () -> {
                UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                refreshLocalStateAsync();
                if (!st[0].isEmpty()) toast(st[0], true);
            });
        });
        sd.show();
    }

    private void addDriverMiniHeader(FormBuilder form, GpuCatalogLogic.Driver d, boolean isDefault,
                                     boolean matches, boolean zh) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(4), dp(12), dp(4), dp(6));

        UiKit.FlowLayout titleFlow = UiKit.flowRow(this, 6, 4);
        titleFlow.addView(UiKit.text(this, d.name + " (" + d.id + ")", 12.5f, p.textPrimary, UiKit.SANS_MED));
        if (isDefault) titleFlow.addView(smallPill(S.turnip_badge_default, p.accentSoft, p.accentText, 20));
        if (!matches) titleFlow.addView(smallPill(S.turnip_badge_other_gpu, p.surfaceMuted, p.textSecondary, 20));
        addFull(wrap, titleFlow);

        String desc = d.description(zh);
        if (!desc.isEmpty()) {
            TextView descTv = UiKit.text(this, desc, 11.5f, p.textTertiary, UiKit.SANS);
            descTv.setPadding(0, dp(2), 0, 0);
            addFull(wrap, descTv);
        }
        form.addView(wrap, 0);
    }

    private String globalGuestName(LocalGpuState ls) {
        return ls.globalGuest != null ? ls.globalGuest.displayName(catalog) : I18n.t(S.turnip_pill_local);
    }

    private String guestModeShortLabel(String mode) {
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) return I18n.t(S.turnip_mode_pinned_short);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_short);
        return I18n.t(S.turnip_mode_default_short);
    }

    private String guestModeSubtitle(String mode, InstanceGpuRowState row, GpuDriverStore.Installed global) {
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_opt_sub);
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            return (row != null && row.pinned != null)
                ? I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, row.pinned.displayName(catalog))
                : I18n.t(S.turnip_mode_pinned_opt_sub);
        }
        return global != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set, global.displayName(catalog))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
    }

    private void addFull(ViewGroup parent, View child) {
        parent.addView(child, UiKit.lpMatchWrap(this, 0, 0));
    }

    private LinearLayout cardHeaderRow(int iconRes, int iconTint, String title, float titleSp, View trailingOrNull) {
        LinearLayout row = UiKit.buttonRow(this);
        if (iconRes != 0) {
            ImageView ic = tintedIcon(iconRes, iconTint, 18);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(18), dp(18));
            ilp.setMarginEnd(dp(8));
            row.addView(ic, ilp);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (iconRes == 0) tlp.setMarginEnd(dp(8));
        row.addView(UiKit.text(this, title, titleSp, p.textPrimary, UiKit.SANS_BOLD), tlp);
        if (trailingOrNull != null) row.addView(trailingOrNull);
        return row;
    }

    private TextView bodyText(String text, float sp, float lineSpacingDp, int padTopDp, int padBottomDp) {
        TextView tv = UiKit.text(this, text, sp, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(lineSpacingDp), 1f);
        tv.setPadding(0, dp(padTopDp), 0, dp(padBottomDp));
        return tv;
    }

    private LinearLayout pill(int resId, int bg, int fg) {
        return pill(I18n.t(resId), bg, fg);
    }

    private LinearLayout pill(String label, int bg, int fg) {
        return UiKit.pill(this, label, bg, fg, 0, 22, 11f, 999f);
    }

    private LinearLayout smallPill(int resId, int bg, int fg, int heightDp) {
        return smallPill(I18n.t(resId), bg, fg, heightDp);
    }

    private LinearLayout smallPill(String label, int bg, int fg, int heightDp) {
        return UiKit.pill(this, label, bg, fg, 0, heightDp, 10.5f, 999f);
    }

    private LinearLayout pillChevronTrail(View pillOrNull) {
        LinearLayout trail = UiKit.buttonRow(this);
        if (pillOrNull != null) trail.addView(pillOrNull);
        trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
        return trail;
    }

    private ImageView tintedIcon(int resId, int tint, int sizeDp) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    private UiKit.StyledDialog createTextDialog(String title, String message, String secondaryLabel) {
        TextView msgTv = bodyText(message, 14f, 3f, 0, 0);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, msgTv);
        sd.addSecondaryAction(p, secondaryLabel, sd::dismiss);
        return sd;
    }

    private void toast(String msg, boolean longDur) {
        Toast.makeText(this, msg, longDur ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    private static int apiToAndroidVersion(int api) {
        return api <= 29 ? 10 : api == 30 ? 11 : api <= 32 ? 12 : (api - 20);
    }

    private static String queryUriDisplayName(Context app, Uri uri) {
        if (app == null || uri == null) return "";
        try (Cursor c = app.getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0).trim();
        } catch (Throwable ignored) {}
        return "";
    }

    private static String safeErr(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    private void runQuickOp(Callable<String> work) {
        if (opRunning || !isAlive()) return;
        opRunning = true;
        AsyncActionRunner.runAsync(this, work, msg -> {
            opRunning = false;
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            if (msg != null && !msg.isEmpty()) toast(msg, false);
        }, err -> {
            opRunning = false;
            refreshLocalStateAsync();
            AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
        });
    }

    private void onOpAborted(boolean refreshState, Throwable errOrNull) {
        opRunning = false;
        if (refreshState) {
            UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
            refreshLocalStateAsync();
        }
        if (errOrNull != null) AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), errOrNull);
        else toast(I18n.t(S.turnip_op_cancelled), false);
    }

    private void runOp(String title, boolean cancellable, AsyncActionRunner.VoidProgressTask task, Runnable onDone) {
        if (opRunning || !isAlive()) return;
        opRunning = true;
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), cancellable,
            I18n.t(S.turnip_op_failed), task,
            () -> {
                opRunning = false;
                if (onDone != null) onDone.run();
            },
            () -> onOpAborted(true, null),
            e -> onOpAborted(true, e));
    }
}
