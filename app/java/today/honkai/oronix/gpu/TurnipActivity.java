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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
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
 * Unified GPU Drivers page backed by signed Catalog v2 ({@code Era-Nova/oronix-gpu}) and
 * zero-Nix read-only {@code /run/oronix/gpu} Guest driver packs.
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
        final boolean hasNix;
        final String customIcd, guestMode;
        final GuestGpuStore.InstalledPack pinnedPack, resolvedPack;
        final TurnipLogic.InstalledGuestInfo legacyGuest;
        final GuestGpuStore.WsiLibCheckResult wsiCheck;

        InstanceGpuRowState(Instance inst, boolean hasNix, String customIcd, String guestMode,
                            GuestGpuStore.InstalledPack pinnedPack, GuestGpuStore.InstalledPack resolvedPack,
                            TurnipLogic.InstalledGuestInfo legacyGuest, GuestGpuStore.WsiLibCheckResult wsiCheck) {
            this.inst = inst;
            this.hasNix = hasNix;
            this.customIcd = customIcd;
            this.guestMode = guestMode;
            this.pinnedPack = pinnedPack;
            this.resolvedPack = resolvedPack;
            this.legacyGuest = legacyGuest;
            this.wsiCheck = wsiCheck;
        }

        boolean wsiMissing() {
            return hasNix && wsiCheck != null && !wsiCheck.ready;
        }
    }

    private static final class LocalGpuState {
        boolean hasHostFile, autoSysVkEligible, hasSystemVulkanFeature, preferSysVk;
        boolean hasAnyGuestConsumer, anyRunningDefault;
        int hostVersionCode, defaultFollowCount;
        String hostSummary = "", hostBlockedErr = "", sysBlockedErr = "", liveWaylandGpuLabel = "";
        TurnipStore.InstalledHostInfo hostInfo, activeHostInfo;
        List<String> kernelDevices = Collections.emptyList();
        GuestGpuStore.InstalledPack currentGuestPack;
        TurnipLogic.InstalledGuestInfo legacyGlobalGuest;
        List<GuestGpuStore.InstalledPack> installedPacks = Collections.emptyList();
        List<InstanceGpuRowState> instanceRows = Collections.emptyList();
        List<InstanceGpuRowState> missingWsiRows = Collections.emptyList();
        Instance patchelfHelperInst;

        InstanceGpuRowState findRow(String id) {
            if (id == null || id.isEmpty()) return null;
            for (InstanceGpuRowState r : instanceRows) {
                if (r.inst != null && id.equals(r.inst.id)) return r;
            }
            return null;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private int fetchGen;
    private int localGen;

    private boolean isArm64;
    private boolean loading;
    private boolean catalogVerified;
    private boolean familyInitialized;
    private boolean hostCatalogExpanded;
    private boolean guestCatalogExpanded;
    private boolean opRunning;
    private boolean localStateLoaded;
    private String instanceId;
    private String pendingGuestImportInstId;
    private String gpuRenderer = "";
    private String loadError = "";
    private String selectedHostFamily = "";
    private String selectedGuestFamily = "";
    private String lastNetSig = "";

    private GpuCatalogLogic.CatalogV2 catalog;
    private GpuCatalogLogic.DeviceMatchResult deviceMatch = GpuCatalogLogic.matchDevice(null, null);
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
            catalog = TurnipRepo.readSeedCatalogV2(this);
            deviceMatch = GpuCatalogLogic.matchDevice(catalog, GpuDeviceProbe.probeV2Input(gpuRenderer));
        }
        lastNetSig = currentNetSig();

        initSubPage(I18n.t(S.turnip_title_unified), "", true);
        if (isArm64) {
            ImageView net = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.turnip_net_settings));
            net.setOnClickListener(v -> openNetworkSettings());
            page.rightActions.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.turnip_refresh_list_cd));
            refresh.setOnClickListener(v -> forceFetchCatalog());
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
        String sig = currentNetSig();
        if (isArm64 && !sig.equals(lastNetSig)) {
            lastNetSig = sig;
            fetchCatalog(true);
        } else {
            render();
        }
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

    private String currentNetSig() {
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String tok = PrefsStore.getGithubToken(this);
        String tokFp = tok.isEmpty() ? "" : PosixFs.sha256Hex(tok.getBytes(StandardCharsets.UTF_8));
        return effProxy + "|" + PrefsStore.getGithubMirrorMode(this)
            + "|" + PrefsStore.getGithubCustomMirror(this) + "|" + tokFp;
    }

    private void openNetworkSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
    }

    private void forceFetchCatalog() {
        fetchCatalog(true);
    }

    /* ======================== ASYNC LOCAL STATE & CATALOG V2 FETCH ======================== */

    private void refreshLocalStateAsync() {
        if (!isArm64) return;
        int gen = ++localGen;
        Context app = getApplicationContext();
        String focusId = instanceId;
        AsyncActionRunner.runAsync(this, () -> loadLocalGpuState(app, focusId), next -> {
            if (gen != localGen || !isAlive()) return;
            localState = next != null ? next : new LocalGpuState();
            localStateLoaded = true;
            render();
        }, null);
    }

    private static LocalGpuState loadLocalGpuState(Context app, String focusInstanceId) {
        LocalGpuState ls = new LocalGpuState();
        ls.hostSummary = TurnipStore.hostTurnipSummary(TurnipStore.hostTurnipFile(app));
        ls.hasHostFile = !ls.hostSummary.isEmpty();
        ls.hostInfo = ls.hasHostFile ? TurnipStore.readInstalledHostDriver(app) : null;
        ls.activeHostInfo = TurnipStore.readActiveHostDriver(app);
        ls.hostBlockedErr = TurnipStore.hostTurnipBlockedError(app);
        ls.sysBlockedErr = TurnipStore.hostSysVkBlockedError(app);
        String hostMode = PrefsStore.getHostGpuMode(app);
        ls.autoSysVkEligible = TurnipStore.isAutoSysVkEligible(app);
        ls.hasSystemVulkanFeature = TurnipStore.hasSystemVulkanFeature(app);
        ls.preferSysVk = TurnipStore.shouldPreferSysVkBeforeCustomHost(app, hostMode);
        ls.liveWaylandGpuLabel = WaylandServer.isRunning() ? WaylandServer.gpuStatusLabel(app) : "";

        try {
            PackageInfo pi = CompanionPackageVerifier.getPackageInfoCompat(
                app.getPackageManager(), app.getPackageName(), 0);
            if (pi != null) {
                long vc = pi.getLongVersionCode();
                ls.hostVersionCode = vc > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, vc);
            }
        } catch (Throwable ignored) {}

        ls.kernelDevices = GpuDeviceProbe.probeKernelDevices();
        ls.currentGuestPack = GuestGpuStore.readCurrentPack(app);
        ls.legacyGlobalGuest = ls.currentGuestPack == null
            ? TurnipStore.readGlobalDefaultGuestDriver(app) : null;
        ls.installedPacks = GuestGpuStore.listInstalledPacks(app);

        List<Instance> allInstances = InstanceStore.list(app);
        List<InstanceGpuRowState> rows = new ArrayList<>(allInstances.size());
        List<InstanceGpuRowState> missingWsi = new ArrayList<>();
        String globalVkIcd = PrefsStore.getVkIcd(app);

        for (Instance inst : allInstances) {
            if (inst == null) continue;
            boolean hasNix = SharedNixStore.hasNix(app, inst.rootfsDir());
            if (hasNix && (ls.patchelfHelperInst == null
                    || (focusInstanceId != null && focusInstanceId.equals(inst.id)))) {
                ls.patchelfHelperInst = inst;
            }
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            String mode = inst.effectiveGuestGpuMode(app);
            String pinnedId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
            GuestGpuStore.InstalledPack pinnedPack = GpuCatalogLogic.isValidPackId(pinnedId)
                ? GuestGpuStore.readPack(app, pinnedId) : null;
            GuestGpuStore.InstalledPack resolvedPack = GuestGpuStore.resolveInstancePack(app, inst);
            boolean nonMesa = customIcd.isEmpty() && !GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode);
            TurnipLogic.InstalledGuestInfo legacyGuest = (resolvedPack == null && nonMesa)
                ? TurnipStore.readInstalledGuestTurnip(app, inst) : null;
            boolean checkWsi = hasNix && nonMesa;
            GuestGpuStore.WsiLibCheckResult wsi = checkWsi
                ? GuestGpuStore.checkInstanceWsiLibs(app, inst)
                : new GuestGpuStore.WsiLibCheckResult(true, Collections.emptyList());

            if (customIcd.isEmpty() && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
                ls.defaultFollowCount++;
                if (!ls.anyRunningDefault && SessionManager.isRunning(inst.id)) ls.anyRunningDefault = true;
            }
            InstanceGpuRowState row = new InstanceGpuRowState(
                inst, hasNix, customIcd, mode, pinnedPack, resolvedPack, legacyGuest, wsi);
            rows.add(row);
            if (checkWsi && !wsi.ready) missingWsi.add(row);
        }
        ls.instanceRows = rows;
        ls.missingWsiRows = missingWsi;
        /* Zero-Nix /run/oronix/gpu packs can be prepared before creating the first instance. */
        ls.hasAnyGuestConsumer = ls.defaultFollowCount > 0 || rows.isEmpty();
        return ls;
    }

    private void fetchCatalog(boolean force) {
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
            GpuCatalogLogic.CatalogV2 cached = TurnipRepo.readCachedCatalogV2(app);
            boolean verified = TurnipRepo.hasVerifiedCachedCatalogV2(app);
            boolean fresh = TurnipRepo.isCachedCatalogV2Fresh(app);
            GpuCatalogLogic.DeviceMatchResult cachedMatch =
                GpuCatalogLogic.matchDevice(cached, GpuDeviceProbe.probeV2Input(gpu));

            if (!force && verified && fresh && cached != null) {
                applyFetchResult(gen, gpu, cached, true, cachedMatch, false, "");
                return;
            }
            if (cached != null) applyFetchResult(gen, gpu, cached, verified, cachedMatch, true, "");
            try {
                GpuCatalogLogic.CatalogV2 online = TurnipRepo.fetchCatalogV2(app, force, cancel, null);
                GpuCatalogLogic.DeviceMatchResult onlineMatch =
                    GpuCatalogLogic.matchDevice(online, GpuDeviceProbe.probeV2Input(gpu));
                UpdateHubStore.refreshSnapshotAsync(app);
                applyFetchResult(gen, gpu, online, true, onlineMatch, false, "");
            } catch (Throwable e) {
                if (e instanceof HttpClient.CancelledException || cancel.isCancelled()) return;
                applyFetchResult(gen, gpu, cached, verified, cachedMatch, false,
                    e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void applyFetchResult(int gen, String gpu, GpuCatalogLogic.CatalogV2 cat,
                                  boolean verified, GpuCatalogLogic.DeviceMatchResult match,
                                  boolean stillLoading, String err) {
        main.post(() -> {
            if (!isAlive() || gen != fetchGen) return;
            gpuRenderer = gpu != null ? gpu : "";
            if (cat != null) {
                catalog = cat;
                catalogVerified = verified && !cat.isRulesSeedOnly();
            }
            deviceMatch = match != null ? match : GpuCatalogLogic.matchDevice(null, null);
            loading = stillLoading;
            if (err != null && !err.isEmpty()) {
                if (catalogVerified) {
                    toast(I18n.t(S.turnip_refresh_failed_cached, err), true);
                    loadError = "";
                } else {
                    loadError = err;
                }
            } else {
                loadError = "";
            }
            render();
        });
    }

    private void initSelectedFamiliesIfNeeded(LocalGpuState ls) {
        if (familyInitialized || catalog == null || catalog.families.isEmpty()) return;
        familyInitialized = true;
        String defFam;
        if (deviceMatch.supported && catalog.family(deviceMatch.familyId) != null) {
            defFam = deviceMatch.familyId;
        } else if (ls.hostInfo != null && catalog.family(ls.hostInfo.family) != null) {
            defFam = ls.hostInfo.family;
        } else if (ls.currentGuestPack != null && catalog.family(ls.currentGuestPack.family) != null) {
            defFam = ls.currentGuestPack.family;
        } else {
            defFam = catalog.families.keySet().iterator().next();
        }
        selectedHostFamily = (ls.hostInfo != null && catalog.family(ls.hostInfo.family) != null)
            ? ls.hostInfo.family : defFam;
        selectedGuestFamily = (ls.currentGuestPack != null && catalog.family(ls.currentGuestPack.family) != null)
            ? ls.currentGuestPack.family : defFam;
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
        if (catalog != null && localStateLoaded) initSelectedFamiliesIfNeeded(ls);

        String hostMode = PrefsStore.getHostGpuMode(this);
        GpuCatalogLogic.InstalledDriverState hostDriverState = ls.hostInfo != null
            ? ls.hostInfo.toDriverState()
            : (ls.hasHostFile
                ? new GpuCatalogLogic.InstalledDriverState(true, "", "", "", true)
                : GpuCatalogLogic.InstalledDriverState.none());
        GpuCatalogLogic.InstalledDriverState guestDriverState = ls.currentGuestPack != null
            ? ls.currentGuestPack.toDriverState()
            : GpuCatalogLogic.InstalledDriverState.none();

        GpuCatalogLogic.OneTapGpuPlan plan = GpuCatalogLogic.planOneTapGpu(
            catalog,
            new GpuCatalogLogic.OneTapGpuInput(
                deviceMatch, hostMode, Build.VERSION.SDK_INT, ls.hostVersionCode,
                ls.autoSysVkEligible && ls.hasSystemVulkanFeature,
                !ls.sysBlockedErr.isEmpty(),
                ls.hasHostFile && !ls.hostBlockedErr.isEmpty(),
                hostDriverState, guestDriverState,
                ls.hasAnyGuestConsumer, !ls.missingWsiRows.isEmpty()));

        renderDeviceAndCatalogHeader(form, inst, ls);
        renderWsiMissingBannerIfNeeded(form, inst, ls);
        renderOneTapSection(form, plan, ls);
        renderHostSection(form, ls, hostMode);
        renderGuestSection(form, inst, ls);

        form.footer(I18n.t(S.turnip_footer_host));
    }

    /* ======================== SECTION 1: DEVICE & CATALOG V2 HEADER ======================== */

    private void renderDeviceAndCatalogHeader(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        boolean zh = I18n.isChinese();
        String soc = GpuDeviceProbe.deviceSocModel();
        String hwRenderer = !gpuRenderer.isEmpty() ? gpuRenderer : soc;
        StringBuilder devSub = new StringBuilder();
        if (!soc.isEmpty() && !soc.equals(hwRenderer)) devSub.append("SoC ").append(soc).append(" \u00b7 ");
        devSub.append("Android ").append(apiToAndroidVersion(Build.VERSION.SDK_INT))
            .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (!ls.kernelDevices.isEmpty()) devSub.append(" \u00b7 ").append(String.join(", ", ls.kernelDevices));
        if (deviceMatch.supported && !deviceMatch.channelId.isEmpty()) {
            devSub.append('\n').append(I18n.t(S.turnip_device_rec,
                hwRenderer.isEmpty() ? "ARM64" : hwRenderer,
                chName(deviceMatch.channelId) + " (" + deviceMatch.channelId + ")"));
        }

        View recPill = deviceMatch.supported && !deviceMatch.channelId.isEmpty()
            ? pill(deviceMatch.channelId, p.accentSoft, p.accentText)
            : (deviceMatch.isExplicitlyUnsupported() ? pill(S.turnip_pill_off, p.dangerSoft, p.danger) : null);

        FormBuilder.CardBuilder card = form.addCard(4);
        card.info(hwRenderer.isEmpty() ? "ARM64 GPU" : hwRenderer, devSub.toString(), recPill);

        StringBuilder catSub = new StringBuilder();
        View catTrail;
        if (loading && !catalogVerified) {
            catSub.append(I18n.t(S.turnip_fetching_releases));
            ProgressBar pb = new ProgressBar(this);
            pb.setLayoutParams(new LinearLayout.LayoutParams(dp(18), dp(18)));
            catTrail = pb;
        } else if (catalogVerified && catalog != null && !catalog.isRulesSeedOnly()) {
            String date = catalog.generatedAt.trim();
            if (!date.isEmpty()) {
                catSub.append(I18n.t(S.turnip_catalog_v2_verified_seq,
                    catalog.catalogSeq, date.length() >= 10 ? date.substring(0, 10) : date));
            } else {
                catSub.append(I18n.t(S.turnip_catalog_v2_verified, catalog.catalogSeq));
            }
            appendNetTags(catSub, focusedInst);
            if (loading) catSub.append(I18n.t(S.turnip_tag_fetching));
            catTrail = UiKit.pill(this, I18n.t(S.turnip_catalog_v2_verified_short, catalog.catalogSeq),
                p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 22, 11f, 999f);
        } else {
            catSub.append(!loadError.isEmpty() ? loadError : I18n.t(S.turnip_catalog_v2_seed_only));
            appendNetTags(catSub, focusedInst);
            catTrail = pill(S.turnip_catalog_v2_seed_short, p.surfaceMuted, p.textSecondary);
        }
        card.row(I18n.t(S.turnip_catalog_v2_source), catSub.toString(), catTrail, this::forceFetchCatalog);

        for (String notice : deviceMatch.notices(zh)) {
            if (notice != null && !notice.trim().isEmpty()) {
                form.banner(I18n.t(S.turnip_guide_quirk_notice_prefix, notice.trim()),
                    p.accentSoft, p.accentText, 8, 0);
            }
        }

        TurnipStore.InstalledHostInfo effHost = ls.preferSysVk ? null : ls.activeHostInfo;
        boolean hOfficial = effHost != null && !effHost.isCustomLocal();
        GuestGpuStore.InstalledPack refGuest = ls.currentGuestPack;
        if (focusedInst != null) {
            InstanceGpuRowState fRow = ls.findRow(focusedInst.id);
            if (fRow != null) refGuest = fRow.resolvedPack;
        }
        boolean gOfficial = refGuest != null && !refGuest.isCustomLocal();
        GpuCatalogLogic.ChannelMismatch mismatch = GpuCatalogLogic.evaluateChannelMismatch(
            catalog, deviceMatch,
            hOfficial ? effHost.family : "", hOfficial ? effHost.channel : "",
            gOfficial ? refGuest.family : "", gOfficial ? refGuest.channel : "");
        if (mismatch.hasMismatch()) {
            String summary = GpuCatalogLogic.formatChannelMismatchSummary(catalog, mismatch);
            if (!summary.isEmpty()) {
                form.banner(I18n.t(S.turnip_channel_mismatch_title) + "\n" + summary,
                    p.dangerSoft, p.danger, 8, 0);
            }
        }
    }

    private void appendNetTags(StringBuilder sb, Instance focusedInst) {
        String effProxy = focusedInst != null ? focusedInst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        if (!effProxy.isEmpty()) sb.append(I18n.t(S.turnip_tag_proxy));
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) {
            sb.append(I18n.t(S.turnip_tag_mirror));
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            sb.append(I18n.t(S.turnip_tag_auto_mirror));
        }
    }

    /* ======================== SECTION 2: OPTION A WSI SENTINEL BANNER ======================== */

    private void renderWsiMissingBannerIfNeeded(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        List<InstanceGpuRowState> affected = new ArrayList<>();
        if (focusedInst != null) {
            InstanceGpuRowState fr = ls.findRow(focusedInst.id);
            if (fr != null && fr.wsiMissing()) affected.add(fr);
        } else {
            affected.addAll(ls.missingWsiRows);
        }
        if (affected.isEmpty()) return;

        StringBuilder msg = new StringBuilder();
        if (affected.size() == 1) {
            InstanceGpuRowState one = affected.get(0);
            msg.append(one.inst.name).append(": ")
                .append(I18n.t(S.turnip_wsi_missing_sub, String.join(", ", one.wsiCheck.missingLibs)));
        } else {
            msg.append(I18n.t(S.turnip_wsi_missing_banner_home, affected.size()));
            for (InstanceGpuRowState r : affected) {
                msg.append("\n\u2022 ").append(r.inst.name).append(": ")
                    .append(String.join(", ", r.wsiCheck.missingLibs));
            }
        }

        List<Instance> targets = new ArrayList<>(affected.size());
        for (InstanceGpuRowState r : affected) targets.add(r.inst);
        LinearLayout btn = UiKit.tonalButton(this, I18n.t(S.turnip_wsi_update_base_btn),
            R.drawable.ic_refresh, p.amberSoft, p.amberText, p.surfacePressed);
        btn.setOnClickListener(v -> runUpdateManagedBases(targets));
        form.addView(UiKit.actionCard(this, p, p.amberStroke, R.drawable.ic_shield, p.amberText,
            I18n.t(S.turnip_wsi_missing_title), I18n.t(S.turnip_wsi_missing_pill), p.amberSoft, p.amberText,
            msg.toString(), btn), 10);
    }

    private void runUpdateManagedBases(List<Instance> targets) {
        if (targets == null || targets.isEmpty()) return;
        Context app = getApplicationContext();
        int total = targets.size();
        runOp(I18n.t(S.inst_base_updating), true, (cancel, progress) -> {
            try {
                for (int i = 0; i < total; i++) {
                    cancel.check();
                    Instance item = targets.get(i);
                    int idx = i;
                    int basePct = (idx * 100) / total;
                    int span = Math.max(1, 100 / total);
                    InstanceProvisioner.updateManagedBase(app, item, cancel, (stage, subPct) -> {
                        int overall = Math.min(99, basePct + (Math.max(0, subPct) * span) / 100);
                        String text = total == 1 ? stage
                            : I18n.t(S.turnip_flake_batch_progress, idx + 1, total, item.name, stage);
                        progress.onStage(text, Math.max(1, overall));
                    });
                }
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            toast(I18n.t(S.inst_base_updated), true);
        });
    }

    /* ======================== SECTION 3: ONE-TAP SETUP / SYNC CARD ======================== */

    private void renderOneTapSection(FormBuilder form, GpuCatalogLogic.OneTapGpuPlan plan, LocalGpuState ls) {
        boolean zh = I18n.isChinese();
        switch (plan.actionType) {
            case INSTALL_RECOMMENDED:
            case SYNC_AND_UPDATE: {
                boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED;
                LinearLayout card = UiKit.groupedCard(this, p);
                card.setPadding(dp(18), dp(16), dp(18), dp(16));

                String recLbl = chName(plan.recommendedChannelId);
                View recBadge = recLbl.isEmpty() ? null
                    : pill(TurnipLogic.familyShortName(plan.familyId) + " \u00b7 " + recLbl, p.accentSoft, p.accentText);
                addFull(card, cardHeaderRow(0, 0,
                    I18n.t(isInstall ? S.turnip_onetap_install_title : S.turnip_onetap_sync_title), 16f, recBadge));

                boolean unifiedDual = plan.useUnifiedDownload && plan.needsHostAction && plan.needsGuestAction;
                if (unifiedDual) {
                    UiKit.FlowLayout tags = UiKit.flowRow(this, 6, 4);
                    tags.addView(smallPill(S.turnip_badge_unified, p.greenPill, p.greenPillText, 20));
                    card.addView(tags, UiKit.lpMatchWrap(this, 6, 0));
                }

                StringBuilder lines = new StringBuilder();
                if (plan.needsHostAction && plan.targetHostRelease != null && plan.targetHostAsset != null) {
                    lines.append(I18n.t(plan.hostActionIsUpdate
                            ? S.turnip_onetap_line_host_update : S.turnip_onetap_line_host_install,
                        chName(plan.resolvedHostChannelId),
                        plan.targetHostRelease.tag, TurnipRepo.formatSize(plan.targetHostAsset.size)));
                } else if (plan.hostAlreadySysVk) {
                    lines.append(I18n.t(S.turnip_onetap_line_host_sysvk));
                } else if (plan.hostBlockedByMinApi) {
                    lines.append(I18n.t(S.turnip_min_api_incompat,
                        apiToAndroidVersion(plan.requiredHostMinApi), plan.requiredHostMinApi, Build.VERSION.SDK_INT));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_host_ready));
                }

                lines.append('\n');
                if (plan.needsGuestAction && plan.targetGuestRelease != null && plan.targetGuestAsset != null) {
                    String gChLbl = chName(plan.resolvedGuestChannelId);
                    boolean upd = plan.guestActionIsUpdate;
                    lines.append(ls.defaultFollowCount > 0
                        ? I18n.p(
                            upd ? S.turnip_onetap_line_guest_default_update_cover_one : S.turnip_onetap_line_guest_default_install_cover_one,
                            upd ? S.turnip_onetap_line_guest_default_update_cover_other : S.turnip_onetap_line_guest_default_install_cover_other,
                            ls.defaultFollowCount, gChLbl, plan.targetGuestRelease.tag, ls.defaultFollowCount)
                        : I18n.t(upd ? S.turnip_onetap_line_guest_default_update : S.turnip_onetap_line_guest_default_install,
                            gChLbl, plan.targetGuestRelease.tag));
                } else if (plan.guestPreservedCustomLocal) {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_custom,
                        ls.currentGuestPack != null ? ls.currentGuestPack.displayName(catalog) : I18n.t(S.turnip_pill_local)));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_ready));
                }
                if (unifiedDual) lines.append('\n').append(I18n.t(S.turnip_onetap_dlg_guest_v2_unified_sub));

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
                    I18n.t(S.turnip_onetap_uptodate_sub, plan.familyDisplayName(zh), chName(plan.recommendedChannelId)),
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
            case UNSUPPORTED_DEVICE:
                if (deviceMatch.isExplicitlyUnsupported()) {
                    String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
                    String reason = deviceMatch.reason(zh);
                    if (reason.isEmpty()) reason = I18n.t(S.turnip_device_unsupported_generic, hw.isEmpty() ? "unknown" : hw);
                    form.banner(reason, p.dangerSoft, p.danger, 10, 0);
                } else {
                    form.banner(I18n.t(S.turnip_onetap_unknown_device_banner), p.surfaceMuted, p.textSecondary, 10, 0);
                }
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
                    loadError.isEmpty() ? I18n.t(S.turnip_catalog_v2_seed_only) : loadError)
                .nav(I18n.t(S.common_retry), null, this::forceFetchCatalog)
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
        if (plan == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        boolean hasHostTask = plan.needsHostAction && plan.targetHostRelease != null && plan.targetHostAsset != null;
        CheckBox hostCb = addOneTapDialogBlock(box, I18n.t(S.turnip_onetap_dlg_host_hdr), 0,
            hasHostTask ? I18n.t(plan.hostActionIsUpdate
                ? S.turnip_onetap_dlg_host_update_cb : S.turnip_onetap_dlg_host_install_cb,
                chName(plan.resolvedHostChannelId),
                plan.targetHostRelease.tag, TurnipRepo.formatSize(plan.targetHostAsset.size)) : null,
            I18n.t(S.turnip_onetap_dlg_host_verify_sub, "Era-Nova/oronix-gpu"),
            I18n.t(plan.hostAlreadySysVk ? S.turnip_onetap_dlg_host_sysvk_note : S.turnip_onetap_dlg_host_ready_note),
            p.greenPillText);

        boolean hasGuestTask = plan.needsGuestAction && plan.targetGuestRelease != null && plan.targetGuestAsset != null;
        CheckBox guestCb = addOneTapDialogBlock(box, I18n.t(S.turnip_onetap_dlg_guest_default_hdr), 14,
            hasGuestTask ? I18n.t(plan.guestActionIsUpdate
                ? S.turnip_onetap_dlg_guest_default_update_cb : S.turnip_onetap_dlg_guest_default_install_cb,
                chName(plan.resolvedGuestChannelId), plan.targetGuestRelease.tag) : null,
            I18n.t((plan.useUnifiedDownload && plan.needsHostAction)
                ? S.turnip_onetap_dlg_guest_v2_unified_sub : S.turnip_onetap_dlg_guest_v2_sub),
            plan.guestPreservedCustomLocal
                ? I18n.t(S.turnip_onetap_dlg_guest_default_custom_note,
                    ls.currentGuestPack != null ? ls.currentGuestPack.displayName(catalog) : I18n.t(S.turnip_pill_local))
                : I18n.t(S.turnip_onetap_dlg_guest_default_ready_note),
            plan.guestPreservedCustomLocal ? p.textSecondary : p.greenPillText);

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(box);

        boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED;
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

        boolean singleUnified = doHost && doGuest && plan.useUnifiedDownload && plan.unifiedAsset != null;
        int totalSteps = singleUnified ? 1 : ((doHost ? 1 : 0) + (doGuest ? 1 : 0));

        runOp(I18n.t(S.turnip_onetap_op_title), true, (cancel, progress) -> {
            try {
                if (singleUnified) {
                    GpuCatalogLogic.ReleaseAsset ua = plan.unifiedAsset;
                    File zip = TurnipRepo.downloadVerifiedPack(
                        app, ua.url, ua.sha256, ua.size, ua.name, null, cancel,
                        scaledRepoProgress(progress, 0, 75, ""));
                    try {
                        runOneTapTarget(app, true, zip, plan.targetHostRelease, null, 1, 2, cancel, progress, okFlags, state, errs);
                        runOneTapTarget(app, false, zip, plan.targetGuestRelease, null, 2, 2, cancel, progress, okFlags, state, errs);
                    } finally {
                        zip.delete();
                    }
                } else {
                    int step = 0;
                    if (doHost && plan.targetHostAsset != null) {
                        runOneTapTarget(app, true, null, plan.targetHostRelease, plan.targetHostAsset,
                            ++step, totalSteps, cancel, progress, okFlags, state, errs);
                    }
                    if (doGuest && plan.targetGuestAsset != null) {
                        runOneTapTarget(app, false, null, plan.targetGuestRelease, plan.targetGuestAsset,
                            ++step, totalSteps, cancel, progress, okFlags, state, errs);
                    }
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
            if (!plan.familyId.isEmpty()) {
                selectedHostFamily = plan.familyId;
                selectedGuestFamily = plan.familyId;
            }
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
            } else if (hOk && !gOk && plan.targetHostRelease != null) {
                toast(I18n.t(S.turnip_installed_host_next,
                    I18n.t(S.turnip_installed_toast, plan.targetHostRelease.tag, chName(plan.resolvedHostChannelId))), true);
            } else if (gOk && plan.targetGuestRelease != null) {
                String msg = I18n.t(S.turnip_onetap_done_guest_default_toast,
                    chName(plan.resolvedGuestChannelId) + " \u00b7 " + plan.targetGuestRelease.tag);
                if (hasRunningGuest) msg += " \u00b7 " + I18n.t(S.turnip_onetap_done_running_note);
                toast(msg, true);
            } else {
                toast(I18n.t(S.turnip_onetap_done_toast), false);
            }
        });
    }

    private static void runOneTapTarget(Context app, boolean isHost, File unifiedZipOrNull,
                                        GpuCatalogLogic.ReleaseEntry rel, GpuCatalogLogic.ReleaseAsset assetOrNull,
                                        int stepIndex, int totalSteps,
                                        HttpClient.CancelToken cancel, InstanceProvisioner.InstallListener progress,
                                        boolean[] okFlags, int[] state, List<String> errs) throws Exception {
        cancel.check();
        try {
            if (unifiedZipOrNull != null) {
                progress.onStage(I18n.t(S.turnip_stage_verify_save), isHost ? 80 : 90);
                if (isHost) TurnipStore.installHostFromSpecV1Zip(app, unifiedZipOrNull, rel);
                else GuestGpuStore.installFromSpecV1Zip(app, unifiedZipOrNull, rel, true, null);
            } else {
                int basePct = ((stepIndex - 1) * 90) / totalSteps;
                int span = Math.max(1, 90 / totalSteps);
                String prefix = totalSteps == 1 ? ""
                    : I18n.t(isHost ? S.turnip_onetap_stage_host : S.turnip_onetap_stage_guest_default,
                        stepIndex, totalSteps, "");
                downloadAndInstallRelease(app, isHost, rel, assetOrNull, null, cancel, progress,
                    basePct, (span * 8) / 10, basePct + (span * 9) / 10, prefix, S.turnip_stage_verify_save);
            }
            okFlags[isHost ? 0 : 1] = true;
            state[1]++;
        } catch (HttpClient.CancelledException ce) {
            throw ce;
        } catch (Throwable e) {
            if (unifiedZipOrNull == null && totalSteps == 1) {
                throw (e instanceof Exception) ? (Exception) e : new Exception(safeErr(e), e);
            }
            errs.add("\u2022 " + I18n.t(isHost ? S.turnip_side_host : S.turnip_guest_global_default_label)
                + ": " + safeErr(e));
        }
    }

    private static void downloadAndInstallRelease(Context app, boolean isHost,
                                                  GpuCatalogLogic.ReleaseEntry rel,
                                                  GpuCatalogLogic.ReleaseAsset asset,
                                                  String guestPinInstIdOrNull,
                                                  HttpClient.CancelToken cancel,
                                                  InstanceProvisioner.InstallListener progress,
                                                  int basePct, int dlSpanPct, int installPct,
                                                  String stagePrefix, int installStageRes) throws Exception {
        File zip = TurnipRepo.downloadVerifiedPack(
            app, asset.url, asset.sha256, asset.size, asset.name, null, cancel,
            scaledRepoProgress(progress, basePct, dlSpanPct, stagePrefix));
        try {
            progress.onStage(I18n.t(installStageRes), installPct);
            if (isHost) {
                TurnipStore.installHostFromSpecV1Zip(app, zip, rel);
            } else {
                GuestGpuStore.installFromSpecV1Zip(app, zip, rel,
                    guestPinInstIdOrNull == null || guestPinInstIdOrNull.isEmpty(), guestPinInstIdOrNull);
            }
        } finally {
            zip.delete();
        }
    }

    /* ======================== SECTION 4: HOST GPU DRIVER ======================== */

    private void renderHostSection(FormBuilder form, LocalGpuState ls, String hostMode) {
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode) && ls.autoSysVkEligible);
        boolean hasSysVk = sysAllowed && ls.hasSystemVulkanFeature;
        boolean showSysVk = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
            || (hasSysVk && (!ls.hasHostFile || (ls.preferSysVk && ls.sysBlockedErr.isEmpty())));
        String liveGpuLine = !ls.liveWaylandGpuLabel.isEmpty() ? ("\n" + ls.liveWaylandGpuLabel) : "";
        TurnipStore.InstalledHostInfo hi = ls.hostInfo;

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
                sub = I18n.t(S.turnip_status_sysvk_tripped, ls.sysBlockedErr);
                pillRes = S.turnip_pill_tripped; pillBg = p.dangerSoft; pillFg = p.danger;
            } else {
                String extraCustom = (ls.hasHostFile && hi != null)
                    ? ("\n" + hi.displayName(catalog) + " \u00b7 " + formatHostDetailSub(hi, ls.hostSummary)) : "";
                sub = I18n.t(S.turnip_status_sysvk_sub) + liveGpuLine + extraCustom;
                pillRes = S.turnip_pill_sysvk; pillBg = p.greenPill; pillFg = p.greenPillText;
            }
        } else if (ls.hasHostFile && !ls.hostBlockedErr.isEmpty()) {
            title = hi != null ? hi.displayName(catalog) : I18n.t(S.turnip_imported_custom);
            sub = I18n.t(S.turnip_tripped_sub, ls.hostBlockedErr, formatHostDetailSub(hi, ls.hostSummary));
            pillRes = S.turnip_pill_tripped; pillBg = p.dangerSoft; pillFg = p.danger;
        } else if (ls.hasHostFile) {
            title = hi != null ? hi.displayName(catalog) : I18n.t(S.turnip_installed_custom);
            sub = formatHostDetailSub(hi, ls.hostSummary) + liveGpuLine;
            boolean local = hi != null && hi.isCustomLocal();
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

        if (ls.hasHostFile && hi != null && !hi.isCustomLocal()) {
            addChannelUpdateRowIfAvailable(card, true, hi.channel, hi.version, hi.assetSha256, ls.hostVersionCode);
        }

        card.nav(I18n.t(S.turnip_import_custom), null,
            () -> openDriverFilePicker(true, null));

        if (ls.hasHostFile && !ls.hostBlockedErr.isEmpty()) {
            card.nav(I18n.t(S.turnip_reset_breaker), null,
                () -> resetHostBreakerAsync(false));
        }
        if (!ls.sysBlockedErr.isEmpty()) {
            card.nav(I18n.t(S.turnip_reset_sysvk_breaker), null,
                () -> resetHostBreakerAsync(true));
        }
        if (ls.hasHostFile) {
            card.action(I18n.t(S.turnip_rm_host), null, true,
                () -> confirmRemoveDriver(true));
        }
        addCatalogToggleRow(card, true);

        if (hostCatalogExpanded) renderChannelBrowser(form, true, null, ls);
    }

    private void resetHostBreakerAsync(boolean sysVk) {
        Context app = getApplicationContext();
        runQuickOp(() -> {
            if (sysVk) TurnipStore.resetHostSysVkBreaker(app);
            else TurnipStore.resetHostTurnipBreaker(app);
            WaylandServer.clearCachedGpuFlags();
            UpdateHubStore.refreshSnapshotAsync(app);
            return I18n.t(S.turnip_breaker_reset_toast);
        });
    }

    private String formatHostDetailSub(TurnipStore.InstalledHostInfo hi, String fallbackSummary) {
        if (hi == null) return fallbackSummary;
        StringBuilder sb = new StringBuilder(!hi.channel.isEmpty() ? hi.channel : TurnipLogic.familyShortName(hi.family));
        if (hi.minApi > 0) sb.append(" \u00b7 API ").append(hi.minApi).append('+');
        if (!fallbackSummary.isEmpty()) sb.append(" \u00b7 ").append(fallbackSummary);
        else if (hi.sha256.length() >= 8) sb.append(" \u00b7 SHA-256 ").append(hi.sha256.substring(0, 8));
        return sb.toString();
    }

    /* ======================== SHARED HOST & GUEST CATALOG BROWSER / ACTIONS ======================== */

    private void addChannelUpdateRowIfAvailable(FormBuilder.CardBuilder card, boolean forHost,
                                                String channel, String version, String assetSha256,
                                                int hostVersionCode) {
        if (catalog == null || catalog.isRulesSeedOnly() || channel.isEmpty()) return;
        GpuCatalogLogic.ChannelUpdateResult upd = GpuCatalogLogic.findChannelUpdate(
            catalog, channel, version, assetSha256,
            forHost ? GpuCatalogLogic.TARGET_HOST : GpuCatalogLogic.TARGET_GUEST,
            Build.VERSION.SDK_INT, hostVersionCode);
        if (!upd.updateAvailable || upd.targetRelease == null || upd.targetAsset == null) return;

        GpuCatalogLogic.GpuChannel ch = catalog.channel(upd.targetChannelId);
        String sub = I18n.t(S.turnip_update_sub, version, chName(upd.targetChannelId),
            TurnipRepo.formatSize(upd.targetAsset.size));
        if (upd.installedYanked) sub += "\n" + formatYankNote(upd.yankReason);
        card.row(I18n.t(S.turnip_update_available, upd.latestVersion), sub,
            UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText,
                R.drawable.ic_download, 28, 12f, 999f),
            () -> confirmDownloadRelease(forHost, ch, upd.targetRelease, upd.targetAsset, null));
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

    private void renderChannelBrowser(FormBuilder form, boolean forHost,
                                      Instance guestTargetOrNull, LocalGpuState ls) {
        if (catalog == null || catalog.isRulesSeedOnly()) {
            renderCatalogMissingCard(form);
            return;
        }
        String famId = addFamilyChips(form, forHost);
        String target = forHost ? GpuCatalogLogic.TARGET_HOST : GpuCatalogLogic.TARGET_GUEST;
        /* For Guest, include host-only channels so they can be explicitly rendered as disabled. */
        List<GpuCatalogLogic.GpuChannel> channels = channelsForFamily(famId, target, !forHost);
        if (channels.isEmpty()) {
            form.addCard(6).info(I18n.t(S.turnip_no_matching_releases), null);
            return;
        }

        String instCh = "", instVer = "", instSha = "";
        boolean hasOfficialInst = false;
        if (forHost && ls.hostInfo != null && !ls.hostInfo.isCustomLocal()) {
            hasOfficialInst = true;
            instCh = ls.hostInfo.channel;
            instVer = ls.hostInfo.version;
            instSha = ls.hostInfo.assetSha256;
        } else if (!forHost) {
            GuestGpuStore.InstalledPack ig = ls.currentGuestPack;
            if (guestTargetOrNull != null) {
                InstanceGpuRowState r = ls.findRow(guestTargetOrNull.id);
                ig = (r != null && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(r.guestMode)) ? r.pinnedPack : null;
            }
            if (ig != null && !ig.isCustomLocal()) {
                hasOfficialInst = true;
                instCh = ig.channel;
                instVer = ig.version;
                instSha = ig.assetSha256;
            }
        }

        boolean zh = I18n.isChinese();
        int sdkInt = Build.VERSION.SDK_INT;
        List<GpuCatalogLogic.GpuChannel> hostOnlyChannels = new ArrayList<>();

        for (GpuCatalogLogic.GpuChannel ch : channels) {
            if (!forHost && !ch.supportsTarget(GpuCatalogLogic.TARGET_GUEST)) {
                hostOnlyChannels.add(ch);
                continue;
            }
            List<GpuCatalogLogic.ReleaseEntry> matched = new ArrayList<>();
            for (GpuCatalogLogic.ReleaseEntry r : catalog.releasesForChannel(ch.id)) {
                if (r != null && r.assetForTarget(target) != null) matched.add(r);
            }
            if (matched.isEmpty()) continue;

            addChannelMiniHeader(form, ch, zh);
            FormBuilder.CardBuilder card = form.addCard(0);
            if (ch.isYanked()) {
                card.info(I18n.t(S.turnip_badge_yanked), formatYankNote(ch.yankReason))
                    .lastRow().setTitleColor(p.danger);
            }
            for (int i = 0; i < matched.size(); i++) {
                GpuCatalogLogic.ReleaseEntry rel = matched.get(i);
                GpuCatalogLogic.ReleaseAsset asset = rel.assetForTarget(target);
                if (asset == null) continue;
                boolean apiBlocked = forHost && asset.minApi > 0 && asset.minApi > sdkInt;
                boolean isInstalled = hasOfficialInst
                    && ((!instSha.isEmpty() && instSha.equals(asset.sha256))
                        || (ch.id.equals(instCh) && rel.tag.equals(instVer)));

                StringBuilder sub = new StringBuilder();
                if (i == 0 && !rel.isYanked() && !ch.isYanked()) sub.append(I18n.t(S.turnip_latest_prefix));
                if (!rel.date.isEmpty()) sub.append(rel.date).append(" \u00b7 ");
                sub.append(TurnipRepo.formatSize(asset.size));
                if (forHost && asset.minApi > 0) sub.append(" \u00b7 API ").append(asset.minApi).append('+');
                if (asset == rel.unified) sub.append(" \u00b7 ").append(I18n.t(S.turnip_badge_unified));
                if (rel.isYanked()) sub.append('\n').append(formatYankNote(rel.yankReason));
                if (apiBlocked) {
                    sub.append('\n').append(I18n.t(S.turnip_min_api_incompat,
                        apiToAndroidVersion(asset.minApi), asset.minApi, sdkInt));
                }

                View trailing;
                if (apiBlocked) {
                    trailing = smallPill(I18n.t(S.turnip_min_api_android_ver, apiToAndroidVersion(asset.minApi)),
                        p.dangerSoft, p.danger, 22);
                } else if (isInstalled) {
                    trailing = UiKit.pill(this, I18n.t(S.turnip_pill_installed),
                        p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
                } else if (rel.isYanked()) {
                    trailing = smallPill(S.turnip_badge_yanked, p.dangerSoft, p.danger, 22);
                } else {
                    trailing = tintedIcon(R.drawable.ic_download, p.accentText, 20);
                }

                card.row(rel.tag, sub.toString(), trailing, () -> {
                    if (apiBlocked) {
                        toast(I18n.t(S.turnip_min_api_incompat,
                            apiToAndroidVersion(asset.minApi), asset.minApi, sdkInt), true);
                    } else {
                        confirmDownloadRelease(forHost, ch, rel, asset, forHost ? null : guestTargetOrNull);
                    }
                });
                if (apiBlocked) card.lastRow().setTitleColor(p.textTertiary);
            }
        }

        /* Strictly disable Host-only channels (e.g. turnip/mrpurple) in Guest browser with clear explanation. */
        if (!forHost && !hostOnlyChannels.isEmpty()) {
            FormBuilder.CardBuilder card = form.addCard(10);
            for (GpuCatalogLogic.GpuChannel ch : hostOnlyChannels) {
                card.info(ch.displayName + " (" + ch.id + ")", I18n.t(S.turnip_channel_host_only_note),
                    smallPill(S.turnip_badge_host_only, p.surfaceMuted, p.textTertiary, 22))
                    .lastRow().setTitleColor(p.textTertiary);
            }
        }
    }

    private String formatYankNote(String reason) {
        return reason != null && !reason.isEmpty()
            ? I18n.t(S.turnip_channel_yanked_note, reason)
            : I18n.t(S.turnip_channel_yanked_generic);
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

    private void confirmDownloadRelease(boolean forHost, GpuCatalogLogic.GpuChannel ch,
                                        GpuCatalogLogic.ReleaseEntry rel,
                                        GpuCatalogLogic.ReleaseAsset asset,
                                        Instance targetInstOrNull) {
        if (rel == null || asset == null) return;
        if (forHost && asset.minApi > 0 && asset.minApi > Build.VERSION.SDK_INT) {
            toast(I18n.t(S.turnip_min_api_incompat,
                apiToAndroidVersion(asset.minApi), asset.minApi, Build.VERSION.SDK_INT), true);
            return;
        }
        String chDisp = chName(ch != null ? ch.id : rel.channel);
        String targetLbl = forHost ? I18n.t(S.turnip_side_host)
            : (targetInstOrNull != null
                ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
                : I18n.t(S.turnip_target_global_default));
        String disclaimer = forHost
            ? I18n.t(S.turnip_dl_disclaimer_host, "Era-Nova/oronix-gpu")
            : I18n.t(S.turnip_onetap_dlg_guest_v2_sub);
        boolean[] dangerOut = { false };
        String msg = buildReleaseConfirmMessage(ch, rel, asset, targetLbl,
            forHost ? null : targetInstOrNull, disclaimer, dangerOut);

        UiKit.styledConfirmDialog(this, p,
            I18n.t(forHost ? S.turnip_dl_title : S.turnip_flake_confirm_title), msg,
            I18n.t(S.turnip_dl_btn), dangerOut[0], () -> {
                Context app = getApplicationContext();
                int[] hs = { HOST_IDLE };
                String[] lg = { "" };
                String pinInstId = (!forHost && targetInstOrNull != null) ? targetInstOrNull.id : null;
                String targetShort = forHost ? "" : (targetInstOrNull != null
                    ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label));
                runOp(I18n.t(forHost ? S.turnip_op_dl_host : S.turnip_op_flake_install), true, (cancel, progress) -> {
                    try {
                        downloadAndInstallRelease(app, forHost, rel, asset, pinInstId, cancel, progress,
                            0, 88, 92, "", forHost ? S.turnip_stage_extract : S.turnip_stage_verify_save);
                        if (forHost) {
                            hs[0] = evaluateAndMaybeRestartWayland(app, progress);
                            lg[0] = WaylandServer.gpuStatusLabel(app);
                        }
                        progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> {
                    if (forHost) {
                        onHostDriverChanged(hs[0], lg[0], I18n.t(S.turnip_installed_toast, rel.tag, chDisp));
                    } else {
                        setResult(RESULT_OK);
                        refreshLocalStateAsync();
                        toast(I18n.t(S.turnip_guest_installed_toast_target,
                            targetShort, chDisp + " \u00b7 " + rel.tag), true);
                    }
                });
            });
    }

    private String buildReleaseConfirmMessage(GpuCatalogLogic.GpuChannel ch,
                                              GpuCatalogLogic.ReleaseEntry rel,
                                              GpuCatalogLogic.ReleaseAsset asset,
                                              String targetLbl, Instance instOrNull,
                                              String footerDisclaimer, boolean[] dangerOut) {
        boolean zh = I18n.isChinese();
        String chId = ch != null ? ch.id : rel.channel;
        String chDisp = chName(chId);
        String desc = ch != null ? ch.description(zh) : "";

        StringBuilder msg = new StringBuilder();
        boolean danger = false;
        if (deviceMatch.isExplicitlyUnsupported()) {
            String r = deviceMatch.reason(zh);
            if (!r.isEmpty()) msg.append(r).append("\n\n");
            danger = true;
        }
        if ((ch != null && ch.isYanked()) || rel.isYanked()) {
            String yr = !rel.yankReason.isEmpty() ? rel.yankReason : (ch != null ? ch.yankReason : "");
            msg.append(formatYankNote(yr)).append("\n\n");
            danger = true;
        }
        dangerOut[0] = danger;
        msg.append(I18n.t(S.turnip_dl_target, targetLbl)).append('\n')
            .append(I18n.t(S.turnip_dl_version, rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date))).append('\n')
            .append(I18n.t(S.turnip_dl_variant, chDisp, desc.isEmpty() ? chId : desc)).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, TurnipRepo.formatSize(asset.size))).append('\n');
        if (asset.sha256.length() >= 12) msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("\u2026\n");
        appendMirrorLine(msg, instOrNull);
        msg.append('\n').append(footerDisclaimer);
        return msg.toString();
    }

    private void confirmRemoveDriver(boolean forHost) {
        UiKit.styledConfirmDialog(this, p,
            I18n.t(forHost ? S.turnip_confirm_rm_host_title : S.turnip_confirm_clear_global_title),
            I18n.t(forHost ? S.turnip_confirm_rm_host_msg : S.turnip_confirm_clear_global_msg),
            I18n.t(S.common_remove), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(forHost ? S.turnip_op_rm : S.turnip_op_clear_global), false, (cancel, progress) -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    if (forHost) {
                        TurnipStore.removeHostTurnip(app);
                        WaylandServer.clearCachedGpuFlags();
                    } else {
                        GuestGpuStore.clearGlobalCurrentPack(app);
                    }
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

    /* ======================== SECTION 5: GUEST GPU DRIVERS (/run/oronix/gpu) ======================== */

    private void renderGuestSection(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        if (focusedInst != null) renderFocusedInstanceCard(form, focusedInst, ls.findRow(focusedInst.id), ls);

        GuestGpuStore.InstalledPack curPack = ls.currentGuestPack;
        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_global_default));
        String gTitle, gSub;
        int gPillRes, gPillBg = p.surfaceMuted, gPillFg = p.textSecondary;
        if (curPack != null) {
            gTitle = curPack.displayName(catalog);
            gSub = formatGuestPackSub(curPack);
            boolean local = curPack.isCustomLocal();
            gPillRes = local ? S.turnip_pill_local : S.turnip_pill_active;
            gPillBg = local ? p.accentSoft : p.greenPill;
            gPillFg = local ? p.accentText : p.greenPillText;
        } else if (ls.legacyGlobalGuest != null) {
            gTitle = ls.legacyGlobalGuest.displayName(catalog);
            gSub = I18n.t(S.turnip_guest_legacy_local) + " \u00b7 " + I18n.t(S.turnip_guest_packs_empty_sub);
            gPillRes = S.turnip_pill_installed;
        } else {
            gTitle = I18n.t(S.turnip_not_configured);
            gSub = I18n.t(S.turnip_guest_global_unset_sub);
            gPillRes = S.turnip_pill_not_set;
        }
        card.info(gTitle, gSub, pill(gPillRes, gPillBg, gPillFg));

        if (curPack != null && !curPack.isCustomLocal()) {
            addChannelUpdateRowIfAvailable(card, false, curPack.channel, curPack.version,
                curPack.assetSha256, ls.hostVersionCode);
        }

        String impTitle = focusedInst != null
            ? I18n.t(S.turnip_import_guest_inst, focusedInst.name)
            : I18n.t(S.turnip_import_guest_global);
        card.nav(impTitle, null,
            () -> openDriverFilePicker(false, focusedInst != null ? focusedInst.id : null));

        if (curPack != null) {
            card.action(I18n.t(S.turnip_clear_global_default), null,
                true, () -> confirmRemoveDriver(false));
        }
        addCatalogToggleRow(card, false);

        if (guestCatalogExpanded) renderChannelBrowser(form, false, focusedInst, ls);
        renderInstalledPacksSection(form, focusedInst, ls);
        if (focusedInst == null && !ls.instanceRows.isEmpty()) renderAllInstancesGuestSection(form, ls);
    }

    private void renderFocusedInstanceCard(FormBuilder form, Instance inst,
                                           InstanceGpuRowState row, LocalGpuState ls) {
        String customIcd = row != null ? row.customIcd
            : (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
        String mode = row != null ? row.guestMode
            : GuestConfigLogic.normalizeGuestGpuMode(inst.guestGpuMode, inst.effectiveBaseProfile());
        GuestGpuStore.InstalledPack activePack = row != null ? row.resolvedPack : null;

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
            if (row != null && row.pinnedPack != null) {
                statusTitle = row.pinnedPack.displayName(catalog);
                statusSub = formatGuestPackSub(row.pinnedPack);
                pillBg = p.accentSoft; pillFg = p.accentText;
            } else if (row != null && row.legacyGuest != null) {
                statusTitle = row.legacyGuest.displayName(catalog);
                statusSub = I18n.t(S.turnip_guest_legacy_local);
            } else {
                statusTitle = I18n.t(S.turnip_not_configured);
                statusSub = I18n.t(S.turnip_using_mesa);
                pillRes = S.turnip_pill_not_set;
            }
        } else {
            pillRes = S.turnip_pill_follows_default;
            if (activePack != null) {
                statusTitle = activePack.displayName(catalog);
                statusSub = I18n.t(S.turnip_guest_inst_status_default_active);
                pillBg = p.greenPill; pillFg = p.greenPillText;
            } else if (row != null && row.legacyGuest != null) {
                statusTitle = row.legacyGuest.displayName(catalog);
                statusSub = I18n.t(S.turnip_guest_legacy_local);
            } else {
                statusTitle = I18n.t(S.turnip_mode_mesa_short);
                statusSub = I18n.t(S.turnip_guest_inst_status_default_unset);
            }
        }
        if (row != null && row.hasNix) {
            statusSub += " \u00b7 " + (row.wsiMissing()
                ? I18n.t(S.turnip_wsi_missing_short, row.wsiCheck.missingLibs.size())
                : I18n.t(S.turnip_wsi_ready_pill));
        }
        card.info(statusTitle, statusSub, pill(pillRes, pillBg, pillFg))
            .nav(I18n.t(S.turnip_guest_mode_title), guestModeSubtitle(mode, row, ls.currentGuestPack),
                guestModeShortLabel(mode), () -> showInstantInstanceModeDialog(inst, row, ls));
    }

    private void renderInstalledPacksSection(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        List<GuestGpuStore.InstalledPack> packs = ls.installedPacks;
        String currentId = ls.currentGuestPack != null ? ls.currentGuestPack.packId : "";
        Map<String, List<String>> pinnedBy = new LinkedHashMap<>();
        for (InstanceGpuRowState r : ls.instanceRows) {
            Instance inst = r.inst;
            if (inst == null || inst.guestGpuPackId == null) continue;
            String pid = inst.guestGpuPackId.trim();
            if (GpuCatalogLogic.isValidPackId(pid)) {
                List<String> names = pinnedBy.get(pid);
                if (names == null) pinnedBy.put(pid, names = new ArrayList<>());
                names.add(inst.name);
            }
        }

        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_packs));
        if (packs.isEmpty()) {
            card.info(I18n.t(S.turnip_guest_packs_empty), I18n.t(S.turnip_guest_packs_empty_sub));
            return;
        }
        int unusedCount = 0;
        for (GuestGpuStore.InstalledPack pk : packs) {
            boolean isCurrent = pk.packId.equals(currentId);
            List<String> pinNames = pinnedBy.get(pk.packId);
            boolean isPinned = pinNames != null && !pinNames.isEmpty();
            if (!isCurrent && !isPinned) unusedCount++;

            String sub = formatGuestPackSub(pk);
            if (isPinned) sub += "\n" + I18n.t(S.turnip_guest_inst_pinned, String.join(", ", pinNames));

            View badge = isCurrent
                ? smallPill(S.turnip_guest_pack_current_pill, p.greenPill, p.greenPillText, 22)
                : (isPinned ? smallPill(S.turnip_pill_pinned, p.accentSoft, p.accentText, 22) : null);

            card.row(pk.displayName(catalog), sub, pillChevronTrail(badge),
                () -> showInstalledPackActionsDialog(pk, isCurrent, isPinned, focusedInst));
        }
        if (unusedCount > 0) {
            card.action(I18n.t(S.turnip_guest_pack_gc_btn),
                I18n.t(S.turnip_guest_pack_gc_sub, unusedCount), false, () -> runGuestPackOp(2, null));
        }
    }

    private void showInstalledPackActionsDialog(GuestGpuStore.InstalledPack pack,
                                                boolean isCurrent, boolean isPinned, Instance focusedInst) {
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, pack.displayName(catalog));
        if (!isCurrent) {
            sb.addOption("default", I18n.t(S.turnip_guest_pack_switch_default), null);
        }
        if (focusedInst != null) {
            sb.addOption("pin_focused", I18n.t(S.turnip_guest_pack_pin_inst, focusedInst.name), pack.packId);
        }
        if (!isCurrent && !isPinned) {
            sb.addOption("delete", I18n.t(S.turnip_guest_pack_delete), pack.packId);
        } else {
            sb.addOption("in_use", I18n.t(S.turnip_guest_pack_in_use), pack.packId);
        }
        sb.onSelect(opt -> {
            if ("default".equals(opt.key)) {
                runGuestPackOp(0, pack);
            } else if ("pin_focused".equals(opt.key) && focusedInst != null) {
                applyInstantInstanceGuestMode(focusedInst, GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                    pack.packId, pack.displayName(catalog));
            } else if ("delete".equals(opt.key)) {
                runGuestPackOp(1, pack);
            } else if ("in_use".equals(opt.key)) {
                toast(I18n.t(S.turnip_guest_pack_in_use), false);
            }
        }).show();
    }

    /** Unified instant Guest pack store op: {@code 0} = set global default, {@code 1} = delete unused, {@code 2} = GC all unused. */
    private void runGuestPackOp(int op, GuestGpuStore.InstalledPack pack) {
        if (op != 2 && pack == null) return;
        Context app = getApplicationContext();
        String label = op == 0 ? pack.displayName(catalog) : "";
        runQuickOp(() -> {
            String msg;
            if (op == 0) {
                GuestGpuStore.setGlobalCurrentPack(app, pack.packId);
                msg = I18n.t(S.turnip_guest_pack_switched_toast, label);
            } else {
                List<Instance> insts = InstanceStore.list(app);
                if (op == 1) {
                    msg = GuestGpuStore.removePackIfUnused(app, pack.packId, insts)
                        ? I18n.t(S.turnip_guest_pack_gc_done_one, 1) : I18n.t(S.turnip_guest_pack_in_use);
                } else {
                    int n = GuestGpuStore.gcUnusedPacks(app, insts);
                    msg = n > 0
                        ? I18n.p(S.turnip_guest_pack_gc_done_one, S.turnip_guest_pack_gc_done_other, n, n)
                        : I18n.t(S.turnip_guest_pack_gc_none);
                }
            }
            UpdateHubStore.refreshSnapshotAsync(app);
            return msg;
        });
    }

    private void renderAllInstancesGuestSection(FormBuilder form, LocalGpuState ls) {
        String mesaShort = I18n.t(S.turnip_mode_mesa_short);
        String globalDisp = packOrLegacyName(ls.currentGuestPack, ls.legacyGlobalGuest, mesaShort);

        FormBuilder.CardBuilder card = form.addSectionCard(I18n.t(S.turnip_sec_guest_instances));
        for (InstanceGpuRowState row : ls.instanceRows) {
            Instance item = row.inst;
            String sub;
            if (!row.customIcd.isEmpty()) {
                sub = I18n.t(S.inst_set_turnip_custom_icd, row.customIcd);
            } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(row.guestMode)) {
                sub = mesaShort;
            } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(row.guestMode)) {
                sub = I18n.t(S.turnip_guest_inst_pinned, packOrLegacyName(row.pinnedPack, row.legacyGuest, mesaShort));
            } else {
                sub = I18n.t(S.turnip_guest_inst_follows_default, globalDisp);
            }

            boolean missingWsi = row.wsiMissing();
            if (missingWsi) sub += "\n" + I18n.t(S.turnip_wsi_missing_short, row.wsiCheck.missingLibs.size());

            View wsiBadge = null;
            if (row.hasNix) {
                if (missingWsi) {
                    LinearLayout wsiPill = smallPill(S.turnip_wsi_missing_pill, p.amberSoft, p.amberText, 22);
                    wsiPill.setOnClickListener(v -> runUpdateManagedBases(Collections.singletonList(item)));
                    wsiBadge = wsiPill;
                } else {
                    wsiBadge = smallPill(S.turnip_wsi_ready_pill, p.greenPill, p.greenPillText, 22);
                }
            }

            card.row(item.name, sub, pillChevronTrail(wsiBadge), () -> {
                if (!row.customIcd.isEmpty()) startActivity(TurnipActivity.intent(this, false, item.id));
                else showInstantInstanceModeDialog(item, row, ls);
            });
        }
    }

    private void showInstantInstanceModeDialog(Instance inst, InstanceGpuRowState row, LocalGpuState ls) {
        String curMode = row != null ? row.guestMode
            : GuestConfigLogic.normalizeGuestGpuMode(inst.guestGpuMode, inst.effectiveBaseProfile());
        String defaultSub = guestModeSubtitle(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, row, ls.currentGuestPack);
        String pinnedSub;
        if (row != null && row.pinnedPack != null) {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, row.pinnedPack.displayName(catalog));
        } else if (row != null && row.legacyGuest != null
                && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(curMode)) {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_legacy, row.legacyGuest.displayName(catalog));
        } else {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pick);
        }

        SelectionDialog.builder(this, p, I18n.t(S.turnip_inst_mode_picker_title) + " \u00b7 " + inst.name)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, I18n.t(S.turnip_mode_default_short), defaultSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_PINNED, I18n.t(S.turnip_mode_pinned_short), pinnedSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_MESA,
                I18n.t(S.turnip_mode_mesa_short), I18n.t(S.turnip_mode_mesa_opt_sub))
            .selectedKey(curMode)
            .onSelect(opt -> {
                if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(opt.key)) {
                    showPinPackPickerForInstance(inst, ls);
                } else if (!curMode.equals(opt.key)) {
                    applyInstantInstanceGuestMode(inst, opt.key, "", guestModeShortLabel(opt.key));
                }
            }).show();
    }

    private void showPinPackPickerForInstance(Instance inst, LocalGpuState ls) {
        List<GuestGpuStore.InstalledPack> packs = ls.installedPacks;
        if (packs.isEmpty()) {
            UiKit.styledConfirmDialog(this, p,
                I18n.t(S.turnip_guest_pack_pin_pick_title), I18n.t(S.turnip_guest_pack_pin_none_msg),
                I18n.t(S.common_ok), false, () -> {
                    guestCatalogExpanded = true;
                    render();
                });
            return;
        }
        String currentGlobalId = ls.currentGuestPack != null ? ls.currentGuestPack.packId : "";
        String curPinId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_guest_pack_pin_pick_title));
        for (GuestGpuStore.InstalledPack pk : packs) {
            String sub = formatGuestPackSub(pk);
            if (pk.packId.equals(currentGlobalId)) sub = I18n.t(S.turnip_guest_pack_current_pill) + " \u00b7 " + sub;
            sb.addOption(pk.packId, pk.displayName(catalog), sub);
        }
        if (!curPinId.isEmpty()) sb.selectedKey(curPinId);
        sb.onSelect(opt -> {
            for (GuestGpuStore.InstalledPack pk : packs) {
                if (pk.packId.equals(opt.key)) {
                    applyInstantInstanceGuestMode(inst, GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                        pk.packId, pk.displayName(catalog));
                    break;
                }
            }
        }).show();
    }

    private void applyInstantInstanceGuestMode(Instance inst, String mode, String packId, String displayLabel) {
        if (inst == null) return;
        Context app = getApplicationContext();
        String instId = inst.id;
        String instName = inst.name;
        runQuickOp(() -> {
            Instance cur = InstanceStore.find(app, instId);
            if (cur == null) throw new IOException(I18n.t(S.common_instance_not_found));
            cur.guestGpuMode = mode;
            cur.guestGpuPackId = (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode) && packId != null)
                ? packId.trim() : "";
            InstanceStore.save(app, cur);
            GuestFsSync.syncRuntimeConfig(app, cur);
            UpdateHubStore.refreshSnapshotAsync(app);
            return GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)
                ? I18n.t(S.turnip_guest_pack_pinned_toast, displayLabel, instName)
                : I18n.t(S.turnip_inst_mode_instant_toast, displayLabel);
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
        Instance patchelfHelper = resolvePatchelfHelper(app, guestPinInstIdOrNull);

        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(asHost ? S.turnip_op_imp_host : S.turnip_op_imp_guest_v2),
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
                    progress.onStage(I18n.t(allowRedirect ? S.turnip_stage_extract : S.turnip_stage_verify_save), 45);
                    installStagedLocalFile(app, tmp, displayName, asHost, guestPinInstIdOrNull,
                        patchelfHelper, progress, hostState, liveGpu);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    return Boolean.TRUE;
                } catch (GuestGpuStore.WrongAbiException wae) {
                    if (allowRedirect) {
                        boolean canRedirect = (asHost && wae.detectedAbi == Elf64InspectLogic.AbiKind.GUEST_GLIBC)
                            || (!asHost && wae.detectedAbi == Elf64InspectLogic.AbiKind.HOST_BIONIC);
                        if (canRedirect && tmp != null && tmp.isFile()) keepForRedirect[0] = true;
                    }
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
                if (allowRedirect && err instanceof GuestGpuStore.WrongAbiException && keepForRedirect[0]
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

    private Instance resolvePatchelfHelper(Context app, String guestPinInstIdOrNull) {
        if (guestPinInstIdOrNull != null && !guestPinInstIdOrNull.isEmpty()) {
            Instance pinned = InstanceStore.find(app, guestPinInstIdOrNull);
            if (pinned != null) return pinned;
        }
        return localState.patchelfHelperInst;
    }

    private static void installStagedLocalFile(Context app, File file, String displayName,
                                               boolean asHost, String guestPinInstIdOrNull,
                                               Instance patchelfHelper,
                                               InstanceProvisioner.InstallListener progress,
                                               int[] hostStateOut, String[] liveGpuOut) throws IOException {
        if (asHost) {
            try (InputStream in = new FileInputStream(file)) {
                TurnipStore.importHostTurnipStream(app, in, displayName);
            }
            WaylandServer.clearCachedGpuFlags();
            hostStateOut[0] = evaluateAndMaybeRestartWayland(app, progress);
            liveGpuOut[0] = WaylandServer.gpuStatusLabel(app);
        } else {
            boolean setGlobal = guestPinInstIdOrNull == null || guestPinInstIdOrNull.isEmpty();
            GuestGpuStore.installLocalGuestDriver(
                app, file, displayName, patchelfHelper, setGlobal, guestPinInstIdOrNull);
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
                        if (cancel != null) cancel.check();
                        total += n;
                        if (total > GpuCatalogLogic.MAX_PACK_BYTES) {
                            throw new IOException(I18n.t(S.distro_err_turnip_too_large));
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

    private String addFamilyChips(FormBuilder form, boolean forHost) {
        List<GpuCatalogLogic.GpuFamily> fams = new ArrayList<>(catalog.families.values());
        if (fams.isEmpty()) return "";
        String cur = forHost ? selectedHostFamily : selectedGuestFamily;
        if (cur.isEmpty() || catalog.family(cur) == null) {
            cur = (deviceMatch.supported && catalog.family(deviceMatch.familyId) != null)
                ? deviceMatch.familyId : fams.get(0).id;
            if (forHost) selectedHostFamily = cur;
            else selectedGuestFamily = cur;
        }
        if (fams.size() <= 1) return cur;

        boolean zh = I18n.isChinese();
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), dp(8), dp(2), dp(6));

        for (int i = 0; i < fams.size(); i++) {
            GpuCatalogLogic.GpuFamily fam = fams.get(i);
            boolean sel = fam.id.equals(cur);
            String name = fam.displayName(zh);
            String lbl = (deviceMatch.supported && fam.id.equals(deviceMatch.familyId))
                ? I18n.t(S.turnip_chip_rec, name) : name;
            int bg = sel ? p.accentSoft : p.surfaceMuted;
            LinearLayout chip = UiKit.pill(this, lbl, bg, sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
            chip.setBackground(UiKit.rippleRound(this, bg, sel ? p.accentPressed : p.surfacePressed, 999f));
            chip.setPadding(dp(12), dp(4), dp(12), dp(4));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (!sel) {
                    if (forHost) selectedHostFamily = fam.id;
                    else selectedGuestFamily = fam.id;
                    render();
                }
            });
            chips.addView(chip, UiKit.lpWrap(this, i == 0 ? 0 : 8, 0, 0, 0));
        }
        hsv.addView(chips);
        form.addView(hsv, 0);
        return cur;
    }

    private List<GpuCatalogLogic.GpuChannel> channelsForFamily(String famId, String target, boolean includeHostOnly) {
        if (catalog == null) return Collections.emptyList();
        List<GpuCatalogLogic.GpuChannel> out = new ArrayList<>();
        for (int rank = 0; rank < 4; rank++) {
            for (GpuCatalogLogic.GpuChannel ch : catalog.channels.values()) {
                if (ch == null || !famId.equals(ch.family)) continue;
                if (!includeHostOnly && !ch.supportsTarget(target)) continue;
                int r = (deviceMatch.supported && ch.id.equals(deviceMatch.channelId)) ? 0
                    : ch.isYanked() ? 3 : ch.experimental ? 2 : 1;
                if (r == rank) out.add(ch);
            }
        }
        return out;
    }

    private void addChannelMiniHeader(FormBuilder form, GpuCatalogLogic.GpuChannel ch, boolean zh) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(4), dp(12), dp(4), dp(6));

        UiKit.FlowLayout titleFlow = UiKit.flowRow(this, 6, 4);
        titleFlow.addView(UiKit.text(this, ch.displayName + " (" + ch.id + ")", 12.5f, p.textPrimary, UiKit.SANS_MED));

        if ((deviceMatch.supported && ch.id.equals(deviceMatch.channelId))
                || "recommended".equalsIgnoreCase(ch.status)) {
            titleFlow.addView(smallPill(S.turnip_badge_recommended, p.accentSoft, p.accentText, 20));
        }
        if (ch.experimental) {
            titleFlow.addView(smallPill(S.turnip_badge_experimental, p.surfaceMuted, p.textSecondary, 20));
        }
        if (!ch.supportsTarget(GpuCatalogLogic.TARGET_GUEST)) {
            titleFlow.addView(smallPill(S.turnip_badge_host_only, p.surfaceMuted, p.textSecondary, 20));
        }
        if (ch.isYanked()) {
            titleFlow.addView(smallPill(S.turnip_badge_yanked, p.dangerSoft, p.danger, 20));
        }
        addFull(wrap, titleFlow);

        String desc = ch.description(zh);
        if (!desc.isEmpty()) {
            TextView descTv = UiKit.text(this, desc, 11.5f, p.textTertiary, UiKit.SANS);
            descTv.setPadding(0, dp(2), 0, 0);
            addFull(wrap, descTv);
        }
        form.addView(wrap, 0);
    }

    private String formatGuestPackSub(GuestGpuStore.InstalledPack pk) {
        if (pk == null) return "";
        StringBuilder sb = new StringBuilder(I18n.t(pk.isCustomLocal()
            ? S.turnip_guest_pack_source_local : S.turnip_guest_pack_source_catalog));
        if (!pk.packId.isEmpty()) sb.append(" \u00b7 ").append(pk.packId);
        if (pk.sha256.length() >= 8) sb.append(" \u00b7 SHA-256 ").append(pk.sha256.substring(0, 8));
        if (!pk.vulkanApiVersion.isEmpty()) sb.append(" \u00b7 Vk ").append(pk.vulkanApiVersion);
        return sb.toString();
    }

    private String packOrLegacyName(GuestGpuStore.InstalledPack pack,
                                    TurnipLogic.InstalledGuestInfo legacy, String fallback) {
        if (pack != null) return pack.displayName(catalog);
        return legacy != null ? legacy.displayName(catalog) : fallback;
    }

    private String guestModeShortLabel(String mode) {
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) return I18n.t(S.turnip_mode_pinned_short);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_short);
        return I18n.t(S.turnip_mode_default_short);
    }

    private String guestModeSubtitle(String mode, InstanceGpuRowState row,
                                     GuestGpuStore.InstalledPack globalPack) {
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_opt_sub);
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            return (row != null && row.pinnedPack != null)
                ? I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, row.pinnedPack.displayName(catalog))
                : I18n.t(S.turnip_mode_pinned_opt_sub);
        }
        return globalPack != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set, globalPack.displayName(catalog))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
    }

    private void appendMirrorLine(StringBuilder msg, Instance instOrNull) {
        String effProxy = instOrNull != null ? instOrNull.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        String customMirror = PrefsStore.getGithubCustomMirror(this);
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
    }

    private String chName(String channelId) {
        return GpuCatalogLogic.channelDisplayName(catalog, channelId);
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

    private static TurnipRepo.ProgressCallback scaledRepoProgress(
            InstanceProvisioner.InstallListener progress, int basePct, int spanPct, String stagePrefix) {
        return new TurnipRepo.ProgressCallback() {
            private int lastPct = basePct;

            @Override
            public void onProgress(long done, long total) {
                if (progress != null && total > 0L) {
                    int sub = (int) Math.min(100L, (done * 100L) / total);
                    lastPct = Math.max(basePct, Math.min(99, basePct + (sub * spanPct) / 100));
                }
            }

            @Override
            public void onStage(String stage) {
                if (progress == null || stage == null) return;
                String text = (stagePrefix != null && !stagePrefix.isEmpty()) ? (stagePrefix + stage) : stage;
                progress.onStage(text, Math.max(1, lastPct));
            }
        };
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
