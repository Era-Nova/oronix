package today.honkai.oronix.store;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.template.TemplateSourceLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * Unified Package & Template Sources page:
 * 1. Built-in Nix Package Sources
 * 2. Custom Nix Flake Sources (with linked global binary caches)
 * 3. Template & Preset Sources (Official + up to 16 custom third-party catalogs)
 * 4. Download Acceleration cross-links (Primary Mirror & Binary Caches, Proxy & GitHub Acceleration)
 */
public final class SourcesActivity extends OronixActivity {
    private static final String CACHE_NEW_KEY = "__new__";
    private static final String ADD_FLAKE_KEY = "flake";
    private static final String ADD_TEMPLATE_KEY = "template";
    private static final Runnable NOOP = () -> {};

    private static final class LoadResult {
        final Map<String, NixStoreLogic.SourceState> states;
        final Map<String, Integer> counts;
        final Map<String, Integer> tplCounts;
        final Map<String, Long> tplUpdatedMs;

        LoadResult(Map<String, NixStoreLogic.SourceState> states, Map<String, Integer> counts,
                   Map<String, Integer> tplCounts, Map<String, Long> tplUpdatedMs) {
            this.states = states;
            this.counts = counts;
            this.tplCounts = tplCounts;
            this.tplUpdatedMs = tplUpdatedMs;
        }
    }

    private static final class BatchRefreshResult {
        int total;
        int updated;
        int failed;
        boolean skippedNixNoInstance;
        boolean cancelled;
        final StringBuilder summary = new StringBuilder();

        void appendLine(String line) {
            if (summary.length() > 0) summary.append('\n');
            summary.append(line);
        }
    }

    private final AtomicInteger loadGen = new AtomicInteger();
    private Map<String, NixStoreLogic.SourceState> states = new HashMap<>();
    private Map<String, Integer> counts = new HashMap<>();
    private Map<String, Integer> tplCounts = new HashMap<>();
    private Map<String, Long> tplUpdatedMs = new HashMap<>();
    private boolean tplMetaLoaded;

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
        initSubPage(I18n.t(S.source_title), null, true);

        ImageView refreshAll = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.source_refresh_all_cd));
        refreshAll.setOnClickListener(v -> refreshBatchSources(true, true));
        page.rightActions.addView(refreshAll);

        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.source_add_custom_cd));
        add.setOnClickListener(v -> showAddSourceChooser());
        page.rightActions.addView(add);

        render();
    }

    @Override
    protected void onOronixResume() {
        renderPage();
        reloadStatusesAsync();
    }

    private void reloadStatusesAsync() {
        int gen = loadGen.incrementAndGet();
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            Map<String, NixStoreLogic.SourceState> nextStates = new HashMap<>();
            Map<String, Integer> nextCounts = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : NixStoreRepo.allSources(app)) {
                NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, s.id);
                nextStates.put(s.id, st);
                nextCounts.put(s.id, NixStoreRepo.countIndexedPackages(app, st));
            }
            Map<String, Integer> nextTplCounts = new HashMap<>();
            Map<String, Long> nextTplUpdated = new HashMap<>();
            for (TemplateSourceLogic.TemplateSourceSpec src : TemplateStore.listSources(app)) {
                nextTplCounts.put(src.id, TemplatesActivity.templateSourcePresetCount(app, src));
                nextTplUpdated.put(src.id, TemplatesActivity.templateSourceLastUpdatedAtMs(app, src.id));
            }
            return new LoadResult(nextStates, nextCounts, nextTplCounts, nextTplUpdated);
        }, res -> {
            if (gen != loadGen.get()) return;
            states = res.states;
            counts = res.counts;
            tplCounts = res.tplCounts;
            tplUpdatedMs = res.tplUpdatedMs;
            tplMetaLoaded = true;
            render();
        }, null);
    }

    private void showAddSourceChooser() {
        int customTplCount = TemplateStore.listCustomSources(this).size();
        SelectionDialog.builder(this, p, I18n.t(S.source_add_menu_title))
            .addOption(ADD_FLAKE_KEY, I18n.t(S.source_add_flake), null)
            .addOption(ADD_TEMPLATE_KEY, I18n.t(S.tpl_src_add_title),
                I18n.t(S.tpl_src_sec_custom_n, customTplCount, TemplateSourceLogic.MAX_CUSTOM_SOURCES))
            .onSelect(opt -> {
                if (ADD_FLAKE_KEY.equals(opt.key)) showSourceDialog(null);
                else if (ADD_TEMPLATE_KEY.equals(opt.key)) showAddTemplateSourceDialog();
            })
            .show();
    }

    private void render() {
        renderPage();
    }

    @Override
    protected void onRenderPage(FormBuilder fb) {
        List<NixStoreLogic.SourceSpec> custom = StorePrefs.getCustomSources(this);
        List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();
        List<TemplateSourceLogic.TemplateSourceSpec> customTemplateSources = TemplateStore.listCustomSources(this);

        int enabledCaches = 0;
        for (MirrorLogic.ExtraCacheSpec c : extras) if (c.enabled && !c.url.isEmpty()) enabledCaches++;
        String activeMirrorName = MirrorLogic.displayName(PrefsStore.activeMirror(this));
        String cacheSub = extras.isEmpty()
            ? I18n.t(S.source_cache_summary_none, activeMirrorName)
            : I18n.t(S.source_cache_summary_some, activeMirrorName, enabledCaches, extras.size());

        String proxy = PrefsStore.getProxy(this);
        String netSub = I18n.t(S.main_set_network_sub,
            proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
            PrefsStore.githubMirrorSummaryLabel(this, proxy));

        /* 1. Built-in Nix Package Sources (+ one-tap update all Nix sources) */
        addSectionHeaderWithAction(I18n.t(S.source_sec_builtin), I18n.t(S.source_refresh_all_nix_btn),
            () -> refreshBatchSources(true, false));
        FormBuilder.CardBuilder builtinCard = fb.addCard(0);
        for (NixStoreLogic.SourceSpec b : builtins) {
            builtinCard.row(b.name, formatNixSourceSubtitle(b, extras, true),
                makeRefreshButton(() -> refreshSingleNixSource(b)), () -> showBuiltinInfo(b));
        }

        /* 2. Custom Nix Flake Sources */
        FormBuilder.CardBuilder customCard = fb.addSectionCard(I18n.t(S.source_sec_custom));
        for (NixStoreLogic.SourceSpec spec : custom) {
            LinearLayout trailing = makeTrailingActions(
                () -> refreshSingleNixSource(spec), v -> showSourceMenu(v, spec));
            customCard.row(spec.name, formatNixSourceSubtitle(spec, extras, false), trailing, () -> showSourceDialog(spec));
        }
        customCard.nav(I18n.t(S.source_add_flake), null, () -> showSourceDialog(null));

        /* 3. Template & Preset Sources (+ one-tap update all template sources) */
        addSectionHeaderWithAction(I18n.t(S.source_sec_template_sources), I18n.t(S.source_refresh_all_tpl_btn),
            () -> refreshBatchSources(false, true));
        FormBuilder.CardBuilder tplCard = fb.addCard(0);
        tplCard.custom(buildTemplateSourceRow(TemplateSourceLogic.officialSource(), true));
        for (TemplateSourceLogic.TemplateSourceSpec src : customTemplateSources) {
            tplCard.custom(buildTemplateSourceRow(src, false));
        }
        if (customTemplateSources.size() < TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            String addTplSub = customTemplateSources.isEmpty()
                ? null
                : I18n.t(S.tpl_src_sec_custom_n, customTemplateSources.size(), TemplateSourceLogic.MAX_CUSTOM_SOURCES);
            tplCard.nav(I18n.t(S.tpl_src_add_title), addTplSub, this::showAddTemplateSourceDialog);
        } else {
            tplCard.info(
                I18n.t(S.tpl_src_sec_custom_n, customTemplateSources.size(), TemplateSourceLogic.MAX_CUSTOM_SOURCES),
                I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
        }

        /* 4. Download Acceleration */
        fb.addSectionCard(I18n.t(S.source_sec_download_accel))
            .nav(I18n.t(S.mirror_title), cacheSub,
                () -> startActivity(new Intent(this, MirrorsActivity.class)))
            .nav(I18n.t(S.source_proxy_github_title), netSub,
                () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK)));
    }

    private void addSectionHeaderWithAction(String title, String actionLabel, Runnable onAction) {
        LinearLayout hdr = UiKit.buttonRow(this);
        LinearLayout.LayoutParams hlp = UiKit.lpMatchWrap(this, 18, 8);
        hlp.setMarginStart(dp(4));
        hlp.setMarginEnd(dp(4));
        hdr.addView(UiKit.text(this, title, 12.5f, p.textSecondary, UiKit.SANS_MED), StoreUi.lpWeight1(this, 0, 0));
        LinearLayout pill = UiKit.pill(this, actionLabel, p.accentSoft, p.accentText,
            R.drawable.ic_refresh, 26, 11.5f, 999f);
        pill.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 999f));
        pill.setClickable(true);
        pill.setFocusable(true);
        pill.setOnClickListener(v -> onAction.run());
        hdr.addView(pill, UiKit.lpWrap(this, 8, 0, 0, 0));
        page.col.addView(hdr, hlp);
    }

    private ImageView makeRefreshButton(Runnable onClick) {
        return StoreUi.compactIconButton(this, p, R.drawable.ic_refresh, p.accentText,
            I18n.t(S.store_refresh_source_cd), 7, v -> onClick.run());
    }

    private LinearLayout makeTrailingActions(Runnable onRefresh, View.OnClickListener onDots) {
        LinearLayout trailing = UiKit.buttonRow(this);
        trailing.addView(makeRefreshButton(onRefresh));
        ImageView dots = StoreUi.compactIconButton(this, p, R.drawable.ic_dots, p.textTertiary,
            I18n.t(S.mirror_actions), 7, onDots);
        trailing.addView(dots, UiKit.lpWrap(this, 2, 0, 0, 0));
        return trailing;
    }

    /* ======================== NIX PACKAGE SOURCES ======================== */

    private String formatNixSourceSubtitle(NixStoreLogic.SourceSpec spec,
                                           List<MirrorLogic.ExtraCacheSpec> extras, boolean builtin) {
        if (builtin && spec.isChannel()) {
            return I18n.t(S.source_builtin_channel_sub, formatStatus(spec.id));
        }
        StringBuilder sb = new StringBuilder();
        sb.append(spec.flakeUrl).append('\n')
            .append(builtin ? I18n.t(S.source_builtin_flake_prefix, formatStatus(spec.id)) : formatStatus(spec.id));
        MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, spec.cacheId);
        if (cache != null) {
            sb.append('\n').append(I18n.t(S.source_cache_line, cache.displayName()));
            if (!cache.enabled) sb.append(I18n.t(S.source_cache_disabled_suffix));
        }
        return sb.toString();
    }

    private String formatStatus(String sourceId) {
        NixStoreLogic.SourceState st = states.get(sourceId);
        if (st == null) st = NixStoreLogic.SourceState.defaultFor(sourceId);
        Integer cnt = counts.get(sourceId);
        String countPart = cnt == null ? I18n.t(S.source_status_reading) : StoreUi.formatPackageCount(cnt);
        return st.shortRev() + " · " + countPart;
    }

    private void showBuiltinInfo(NixStoreLogic.SourceSpec spec) {
        NixStoreLogic.SourceState st = states.get(spec.id);
        if (st == null) st = NixStoreRepo.loadSource(this, spec.id);
        Integer cnt = counts.get(spec.id);
        String countStr = (cnt != null && cnt >= 0)
            ? I18n.p(S.source_pkg_full_one, S.source_pkg_full_other, cnt, cnt)
            : I18n.t(S.source_index_not_fetched);
        String revStr = st.rev.isEmpty() ? I18n.t(S.nix_rev_unpinned) : st.rev;
        String msg;
        if (spec.isChannel()) {
            msg = I18n.t(S.source_info_channel, revStr, countStr, MirrorLogic.displayName(PrefsStore.activeMirror(this)));
        } else {
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), spec.cacheId);
            String cacheStr = cache == null ? I18n.t(S.common_none)
                : (cache.displayName() + I18n.t(cache.enabled ? S.source_cache_enabled_suffix : S.source_cache_disabled_suffix) + " · " + cache.url);
            msg = I18n.t(S.source_info_flake, spec.flakeUrl, revStr, countStr, cacheStr);
        }
        TextView msgTv = StoreUi.bodyText(this, p, msg, 14f, 3f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, msgTv);
        if (spec.isFlake() && !spec.cacheId.isEmpty()) {
            sd.addSecondaryAction(p, I18n.t(S.source_manage_caches), () -> {
                sd.dismiss();
                startActivity(new Intent(this, MirrorsActivity.class));
            });
        }
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.source_refresh_one_btn), () -> {
            sd.dismiss();
            refreshSingleNixSource(spec);
        });
        sd.show();
    }

    private void showSourceMenu(View anchor, NixStoreLogic.SourceSpec spec) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 3, 0, I18n.t(S.source_refresh_one_btn));
        pm.getMenu().add(0, 1, 1, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 2, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 3) refreshSingleNixSource(spec);
            else if (item.getItemId() == 1) showSourceDialog(spec);
            else if (item.getItemId() == 2) confirmDeleteSource(spec);
            return true;
        });
        pm.show();
    }

    /* ======================== DIRECT & BATCH SOURCE REFRESH ======================== */

    private static Instance pickHelperNixInstance(Context app) {
        Instance fallback = null;
        for (Instance inst : InstanceStore.list(app)) {
            if (inst == null || !new File(inst.rootfsDir(), "usr/bin/nix").exists()) continue;
            boolean usesGlobalMirror = inst.mirrorId == null || inst.mirrorId.trim().isEmpty();
            boolean usesGlobalProxy = inst.proxy == null || inst.proxy.trim().isEmpty();
            if (usesGlobalMirror && usesGlobalProxy) return inst;
            if (fallback == null) fallback = inst;
        }
        return fallback;
    }

    private void refreshSingleNixSource(NixStoreLogic.SourceSpec spec) {
        if (spec == null) return;
        Context app = getApplicationContext();
        String opTitle = I18n.t(S.store_op_refresh);
        AsyncActionRunner.runWithProgress(this, p, opTitle, I18n.t(S.tpl_refreshing_source, spec.name), true, opTitle,
            (cancel, progress) -> {
                Instance helper = pickHelperNixInstance(app);
                if (helper == null) throw new IOException(I18n.t(S.source_refresh_no_nix_instance));
                return NixStoreRepo.refreshSource(app, helper, spec.id, cancel, line -> progress.onStage(line, 0));
            },
            res -> {
                if (res != null && res.source != null) {
                    states.put(spec.id, res.source);
                    counts.put(spec.id, res.packageCount);
                }
                render();
                reloadStatusesAsync();
                if (res != null) Toast.makeText(this, StoreUi.formatRefreshToast(res), Toast.LENGTH_SHORT).show();
            },
            this::reloadStatusesAsync,
            e -> showRefreshErrorDialog(opTitle, StoreUi.errorMessage(e)));
    }

    private void refreshBatchSources(boolean includeNix, boolean includeTemplates) {
        Context app = getApplicationContext();
        String title = includeNix && includeTemplates
            ? I18n.t(S.source_refresh_all_title)
            : (includeNix ? I18n.t(S.source_refresh_all_nix_title) : I18n.t(S.source_refresh_all_tpl_title));
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), true, title,
            (cancel, progress) -> {
                List<NixStoreLogic.SourceSpec> nixSources = includeNix ? NixStoreRepo.allSources(app) : null;
                List<TemplateSourceLogic.TemplateSourceSpec> tplSources = includeTemplates ? TemplateStore.listSources(app) : null;
                Instance helper = includeNix ? pickHelperNixInstance(app) : null;
                if (includeNix && !includeTemplates && helper == null) {
                    throw new IOException(I18n.t(S.source_refresh_no_nix_instance));
                }

                BatchRefreshResult out = new BatchRefreshResult();
                out.skippedNixNoInstance = includeNix && helper == null;
                if (out.skippedNixNoInstance) out.appendLine(I18n.t(S.source_refresh_skipped_no_nix));

                int totalSteps = Math.max(1,
                    ((nixSources != null && helper != null) ? nixSources.size() : 0)
                    + (tplSources != null ? tplSources.size() : 0));
                int step = 0;

                if (nixSources != null && helper != null) {
                    for (NixStoreLogic.SourceSpec s : nixSources) {
                        if (isCancelled(cancel)) { out.cancelled = true; break; }
                        final int curStep = ++step;
                        progress.onStage(I18n.t(S.source_refresh_step, curStep, totalSteps, s.name), 0);
                        try {
                            NixStoreRepo.RefreshResult r = NixStoreRepo.refreshSource(app, helper, s.id, cancel,
                                line -> progress.onStage(
                                    I18n.t(S.source_refresh_step_detail, curStep, totalSteps, s.name, line), 0));
                            out.total++;
                            if (r.revChanged) out.updated++;
                            out.appendLine(I18n.t(
                                r.revChanged ? S.source_refresh_row_updated_nix : S.source_refresh_row_latest_nix,
                                s.name, r.source.shortRev(), r.packageCount));
                        } catch (Throwable e) {
                            if (recordBatchError(out, cancel, s.name, e)) break;
                        }
                    }
                }

                if (tplSources != null && !out.cancelled) {
                    boolean refreshedOfficial = false;
                    for (TemplateSourceLogic.TemplateSourceSpec src : tplSources) {
                        if (isCancelled(cancel)) { out.cancelled = true; break; }
                        progress.onStage(I18n.t(S.source_refresh_step, ++step, totalSteps, src.name), 0);
                        try {
                            TemplateStore.RefreshResult r = TemplatesActivity.refreshTemplateSource(app, src, cancel);
                            if (src.isOfficial()) refreshedOfficial = true;
                            out.total++;
                            if (!r.notModified) out.updated++;
                            out.appendLine(!r.notModified
                                ? I18n.t(S.source_refresh_row_updated_tpl, src.name, r.count)
                                : I18n.t(S.source_refresh_row_latest_tpl, src.name));
                        } catch (Throwable e) {
                            if (recordBatchError(out, cancel, src.name, e)) break;
                        }
                    }
                    if (refreshedOfficial && !isCancelled(cancel)) {
                        AppCompatStore.refreshBestEffort(app, cancel);
                    }
                    UpdateHubStore.refreshSnapshotAsync(app);
                }
                return out;
            },
            res -> {
                reloadStatusesAsync();
                if (res == null || res.cancelled) return;
                if (res.failed == 0 && !res.skippedNixNoInstance) {
                    if (res.updated == 0) {
                        Toast.makeText(this, I18n.t(S.source_refresh_all_up_to_date, res.total), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, I18n.t(S.source_refresh_all_done_toast, res.updated, res.total), Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                String sumTitle = I18n.t(S.source_refresh_summary_title);
                if (res.failed > 0) {
                    showRefreshErrorDialog(sumTitle, res.summary.toString());
                } else {
                    UiKit.styledConfirmDialog(this, p, sumTitle, res.summary.toString(), I18n.t(S.common_ok), false, null);
                }
            },
            this::reloadStatusesAsync,
            e -> showRefreshErrorDialog(title, StoreUi.errorMessage(e)));
    }

    private static boolean recordBatchError(BatchRefreshResult out, HttpClient.CancelToken cancel,
                                            String name, Throwable e) {
        if (e instanceof HttpClient.CancelledException || isCancelled(cancel)) {
            out.cancelled = true;
            return true;
        }
        out.total++;
        out.failed++;
        out.appendLine(I18n.t(S.source_refresh_row_failed, name, StoreUi.errorMessage(e)));
        return false;
    }

    private static boolean isCancelled(HttpClient.CancelToken cancel) {
        return cancel != null && cancel.isCancelled();
    }

    private void showRefreshErrorDialog(String title, String message) {
        TextView tv = StoreUi.bodyText(this, p, message, 13.5f, 3f);
        tv.setPadding(dp(2), 0, dp(2), 0);
        UiKit.StyledDialog sd = StoreUi.scrollDialog(this, p, title, tv, 0.55f);
        sd.addSecondaryAction(p, I18n.t(S.source_proxy_github_title), () -> {
            sd.dismiss();
            startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
        });
        sd.addPrimaryAction(p, I18n.t(S.common_ok), sd::dismiss);
        sd.show();
    }

    /* ======================== CUSTOM NIX SOURCE DIALOGS ======================== */

    private UiKit.InputField addField(LinearLayout parent, int labelId, int hintId,
                                      String value, int topMarginDp, boolean uri, boolean mono) {
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(labelId), I18n.t(hintId), value, false);
        if (uri) field.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        if (mono) field.setMonospace();
        parent.addView(field.root, UiKit.lpMatchWrap(this, topMarginDp, 0));
        return field;
    }

    private void showSourceDialog(NixStoreLogic.SourceSpec editing) {
        LinearLayout box = StoreUi.vBox(this);
        UiKit.InputField nameField = addField(box, S.mirror_field_name, S.source_field_name_hint,
            editing != null ? editing.name : "", 0, false, false);
        UiKit.InputField flakeField = addField(box, S.source_field_flake_url, S.source_field_flake_hint,
            editing != null ? editing.flakeUrl : "", 10, true, false);

        final String[] selectedCacheId = { "" };
        if (editing != null && MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), editing.cacheId) != null) {
            selectedCacheId[0] = editing.cacheId;
        }
        final boolean[] cacheTouched = { false };
        addCachePickerSection(box, selectedCacheId, cacheTouched);

        final boolean[] advOpen = { editing != null && (!editing.indexUrl.isEmpty() || !editing.attrStripPrefix.isEmpty()) };
        TextView advToggle = UiKit.text(this, "", 12.5f, p.accentText, UiKit.SANS_MED);
        advToggle.setPadding(dp(2), dp(14), dp(2), dp(6));
        advToggle.setClickable(true);
        box.addView(advToggle);

        LinearLayout advBox = StoreUi.vBox(this);
        UiKit.InputField idxField = addField(advBox, S.source_field_index_url, S.source_field_index_hint,
            editing != null ? editing.indexUrl : "", 0, true, false);
        UiKit.InputField stripField = addField(advBox, S.source_field_strip, S.source_field_strip_hint,
            editing != null ? editing.attrStripPrefix : "", 10, false, false);
        box.addView(advBox);

        Runnable syncAdv = () -> {
            advToggle.setText((advOpen[0] ? "▾ " : "▸ ") + I18n.t(S.source_adv_toggle));
            advBox.setVisibility(advOpen[0] ? View.VISIBLE : View.GONE);
        };
        syncAdv.run();
        advToggle.setOnClickListener(v -> { advOpen[0] = !advOpen[0]; syncAdv.run(); });

        UiKit.StyledDialog sd = StoreUi.scrollDialog(this, p,
            I18n.t(editing != null ? S.source_edit_title : S.source_add_flake), box, 0.65f);
        sd.dialog.setOnDismissListener(d -> { if (cacheTouched[0]) render(); });
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            if (saveCustomNixSource(editing, nameField, flakeField, idxField, stripField,
                    selectedCacheId[0], advOpen, syncAdv)) {
                cacheTouched[0] = false;
                sd.dismiss();
            }
        });
        sd.show();
    }

    private void addCachePickerSection(LinearLayout box, String[] selectedCacheId, boolean[] cacheTouched) {
        LinearLayout cacheHeader = UiKit.buttonRow(this);
        cacheHeader.setPadding(dp(2), dp(14), dp(2), dp(6));
        cacheHeader.addView(UiKit.text(this, I18n.t(S.source_cache_label), 12.5f, p.textSecondary, UiKit.SANS_MED),
            StoreUi.lpWeight1(this, 0, 0));
        TextView editCacheBtn = UiKit.text(this, I18n.t(S.source_cache_edit), 12.5f, p.accentText, UiKit.SANS_MED);
        editCacheBtn.setPadding(dp(8), dp(2), dp(2), dp(2));
        editCacheBtn.setClickable(true);
        cacheHeader.addView(editCacheBtn);
        box.addView(cacheHeader);

        LinearLayout cacheBox = UiKit.buttonRow(this);
        cacheBox.setMinimumHeight(dp(44));
        cacheBox.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 12f));
        cacheBox.setPadding(dp(14), dp(10), dp(10), dp(10));
        cacheBox.setClickable(true);
        cacheBox.setFocusable(true);
        TextView cacheText = UiKit.text(this, "", 13.5f, p.textPrimary, UiKit.SANS);
        cacheBox.addView(cacheText, StoreUi.lpWeight1(this, 0, 0));
        cacheBox.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
        box.addView(cacheBox, UiKit.lpMatchWrap(this, 0, 0));

        Runnable updateCacheBox = () -> {
            MirrorLogic.ExtraCacheSpec c = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), selectedCacheId[0]);
            if (c == null) {
                selectedCacheId[0] = "";
                cacheText.setTextColor(p.textSecondary);
                cacheText.setText(I18n.t(S.source_cache_unlinked));
                editCacheBtn.setVisibility(View.GONE);
            } else {
                cacheText.setTextColor(p.textPrimary);
                cacheText.setText(c.displayName() + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix))
                    + "\n" + c.effectiveUrl());
                editCacheBtn.setVisibility(c.builtin ? View.GONE : View.VISIBLE);
            }
        };
        updateCacheBox.run();

        cacheBox.setOnClickListener(v -> {
            SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.source_cache_pick_title))
                .addOption("", I18n.t(S.source_cache_none_opt), null)
                .selectedKey(selectedCacheId[0]);
            for (MirrorLogic.ExtraCacheSpec c : PrefsStore.getExtraCaches(this)) {
                sb.addOption(c.id, c.displayName(), c.url + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix)));
            }
            sb.addOption(SelectionDialog.Option.withIcon(CACHE_NEW_KEY, I18n.t(S.source_cache_new_opt), null, R.drawable.ic_add))
                .onSelect(opt -> {
                    if (CACHE_NEW_KEY.equals(opt.key)) {
                        MirrorsActivity.showExtraCacheDialog(this, p, null, I18n.t(S.source_cache_create_note), created -> {
                            selectedCacheId[0] = created.id;
                            cacheTouched[0] = true;
                            updateCacheBox.run();
                        });
                    } else {
                        selectedCacheId[0] = opt.key;
                        updateCacheBox.run();
                    }
                })
                .show();
        });

        editCacheBtn.setOnClickListener(v -> {
            MirrorLogic.ExtraCacheSpec cur = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), selectedCacheId[0]);
            if (cur == null || cur.builtin) return;
            MirrorsActivity.showExtraCacheDialog(this, p, cur, I18n.t(S.source_cache_edit_note), updated -> {
                cacheTouched[0] = true;
                updateCacheBox.run();
            });
        });
    }

    private boolean saveCustomNixSource(NixStoreLogic.SourceSpec editing, UiKit.InputField nameField,
                                        UiKit.InputField flakeField, UiKit.InputField idxField,
                                        UiKit.InputField stripField, String cacheId,
                                        boolean[] advOpen, Runnable syncAdv) {
        String name = nameField.getTrimmed();
        if (name.isEmpty()) { nameField.setError(I18n.t(S.source_err_name_empty)); return false; }
        String flakeUrl = NixStoreLogic.normalizeFlakeUrl(flakeField.getText());
        if (flakeUrl.isEmpty()) { flakeField.setError(I18n.t(S.source_err_flake_invalid)); return false; }
        String idxRaw = idxField.getTrimmed();
        String idxUrl = idxRaw.isEmpty() ? "" : MirrorLogic.normalizeUrl(idxRaw);
        if (!idxRaw.isEmpty() && idxUrl.isEmpty()) {
            advOpen[0] = true;
            syncAdv.run();
            idxField.setError(I18n.t(S.source_err_index_invalid));
            return false;
        }
        if (!cacheId.isEmpty() && MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), cacheId) == null) {
            cacheId = "";
        }
        List<NixStoreLogic.SourceSpec> list = StorePrefs.getCustomSources(this);
        String id = editing != null ? editing.id : uniqueSourceId(list, name);
        NixStoreLogic.SourceSpec spec = new NixStoreLogic.SourceSpec(
            id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, idxUrl, stripField.getTrimmed(), cacheId, false);
        boolean indexChanged = editing != null && editing.indexConfigChanged(spec);
        if (editing != null) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
            }
        } else {
            list.add(spec);
        }
        StorePrefs.saveCustomSources(this, list);
        if (indexChanged) {
            states.remove(spec.id);
            counts.remove(spec.id);
            Toast.makeText(this, I18n.t(S.source_saved_cleared), Toast.LENGTH_LONG).show();
        }
        render();
        if (indexChanged) {
            Context app = getApplicationContext();
            String sid = spec.id;
            AsyncActionRunner.runAsync(this, () -> { NixStoreRepo.deleteCustomSourceState(app, sid); return null; },
                ignored -> reloadStatusesAsync(), null);
        } else {
            reloadStatusesAsync();
        }
        return true;
    }

    private void confirmDeleteSource(NixStoreLogic.SourceSpec spec) {
        MirrorLogic.ExtraCacheSpec linked = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), spec.cacheId);
        int others = linked != null ? NixStoreLogic.countSourcesUsingCache(NixStoreRepo.allSources(this), linked.id, spec.id) : 0;

        String msg = I18n.t(S.source_del_msg_base);
        if (linked != null && linked.builtin) {
            msg += "\n\n" + I18n.t(S.source_del_msg_builtin_cache, linked.displayName());
        } else if (linked != null && others > 0) {
            msg += "\n\n" + I18n.p(S.source_del_msg_shared_cache_one, S.source_del_msg_shared_cache_other,
                others, linked.displayName(), others);
        }

        LinearLayout box = StoreUi.vBox(this);
        TextView msgTv = StoreUi.bodyText(this, p, msg, 13.5f, 3f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        box.addView(msgTv);

        final CheckBox rmCacheCb = (linked != null && !linked.builtin && others == 0)
            ? StoreUi.checkBox(this, p, I18n.t(S.source_del_cb_cache, linked.displayName()), 13.5f, false)
            : null;
        if (rmCacheCb != null) box.addView(rmCacheCb, UiKit.lpMatchWrap(this, 12, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.source_del_title, spec.name), box);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addDangerAction(p, I18n.t(S.common_delete), () -> {
            sd.dismiss();
            List<NixStoreLogic.SourceSpec> list = StorePrefs.getCustomSources(this);
            list.removeIf(x -> x.id.equals(spec.id));
            StorePrefs.saveCustomSources(this, list);
            Context app = getApplicationContext();
            String sid = spec.id;
            AsyncActionRunner.runBackground(() -> NixStoreRepo.deleteCustomSourceState(app, sid));
            states.remove(spec.id);
            counts.remove(spec.id);
            if (spec.id.equals(StorePrefs.getLastStoreSource(this))) {
                StorePrefs.setLastStoreSource(this, NixStoreLogic.DEFAULT_SOURCE_ID);
            }
            if (rmCacheCb != null && rmCacheCb.isChecked() && linked != null) {
                List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
                extras.removeIf(c -> c.id.equals(linked.id));
                PrefsStore.saveExtraCaches(this, extras);
                MirrorsActivity.syncCachesWithNotice(this, I18n.t(S.source_deleted_with_cache));
            } else {
                Toast.makeText(this, I18n.t(S.source_deleted, spec.name), Toast.LENGTH_SHORT).show();
            }
            render();
        });
        sd.show();
    }

    /* ======================== TEMPLATE / PRESET SOURCES ======================== */

    private String formatTemplateMeta(String id, boolean official) {
        if (!tplMetaLoaded || (!official && !tplUpdatedMs.containsKey(id))) {
            return I18n.t(S.common_preparing);
        }
        int cnt = tplCounts.containsKey(id) ? tplCounts.get(id) : 0;
        long upd = tplUpdatedMs.containsKey(id) ? tplUpdatedMs.get(id) : 0L;
        if (upd <= 0L && !official) return I18n.t(S.tpl_src_not_cached);
        return I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, cnt, cnt)
            + " · " + (upd > 0L ? I18n.t(S.tpl_src_updated_at, StoreUi.formatShortTime(upd))
                : I18n.t(S.tpl_subtitle_seed_short));
    }

    private View buildTemplateSourceRow(TemplateSourceLogic.TemplateSourceSpec src, boolean official) {
        LinearLayout row = UiKit.buttonRow(this);
        row.setPadding(dp(18), dp(12), dp(12), dp(12));
        row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout texts = StoreUi.vBox(this);
        LinearLayout head = UiKit.buttonRow(this);
        head.addView(UiKit.text(this, src.name, 15f, p.textPrimary, UiKit.SANS_MED), StoreUi.lpWeight1(this, 0, 6));
        int badgeBg = official ? p.accentSoft : (p.dark ? 0xFF3B2A12 : 0xFFFEF3C7);
        int badgeFg = official ? p.accentText : (p.dark ? 0xFFFBBF24 : 0xFFB45309);
        head.addView(UiKit.pill(this, I18n.t(official ? S.tpl_badge_official : S.tpl_badge_third_party),
            badgeBg, badgeFg, 0, 19, 10f, 999f));
        texts.addView(head, UiKit.lpMatchWrap(this, 0, 0));

        TextView urlTv = UiKit.text(this, src.url, 11.5f, p.textSecondary, Typeface.MONOSPACE);
        urlTv.setPadding(0, dp(3), 0, 0);
        texts.addView(urlTv);

        TextView metaTv = UiKit.text(this, formatTemplateMeta(src.id, official), 12f, p.textTertiary, UiKit.SANS);
        metaTv.setPadding(0, dp(2), 0, 0);
        texts.addView(metaTv);

        row.addView(texts, StoreUi.lpWeight1(this, 0, 8));

        Runnable onRefresh = () -> refreshSingleTemplateSource(src);
        if (official) {
            row.setOnClickListener(v -> onRefresh.run());
            row.addView(makeRefreshButton(onRefresh));
        } else {
            View.OnClickListener openMenu = anchor -> {
                PopupMenu pm = new PopupMenu(this, anchor);
                pm.getMenu().add(0, 1, 0, I18n.t(S.tpl_src_act_refresh));
                pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
                pm.setOnMenuItemClickListener(item -> {
                    if (item.getItemId() == 1) onRefresh.run();
                    else if (item.getItemId() == 2) confirmDeleteTemplateSource(src);
                    return true;
                });
                pm.show();
            };
            LinearLayout trailing = makeTrailingActions(onRefresh, openMenu);
            View dots = trailing.getChildAt(1);
            row.setOnClickListener(v -> openMenu.onClick(dots));
            row.addView(trailing);
        }
        return row;
    }

    private void showAddTemplateSourceDialog() {
        if (TemplateStore.listCustomSources(this).size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            Toast.makeText(this, I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES),
                Toast.LENGTH_LONG).show();
            return;
        }

        LinearLayout box = StoreUi.vBox(this);
        UiKit.InputField nameField = addField(box, S.tpl_src_field_name, S.tpl_src_field_name_hint, "", 0, false, false);
        UiKit.InputField urlField = addField(box, S.tpl_src_field_url, S.tpl_src_field_url_hint, "", 10, true, true);

        TextView note = UiKit.text(this, I18n.t(S.tpl_src_add_security_note), 12f, p.textTertiary, UiKit.SANS);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(2), dp(10), dp(2), 0);
        box.addView(note);

        UiKit.StyledDialog sd = StoreUi.scrollDialog(this, p, I18n.t(S.tpl_src_add_title), box, 0.58f);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.tpl_src_add_fetch_btn), () -> {
            String rawUrl = urlField.getText();
            String normUrl = TemplateSourceLogic.normalizeCatalogUrl(rawUrl);
            if (normUrl.isEmpty()) { urlField.setError(I18n.t(S.tpl_src_err_url_invalid)); return; }
            List<TemplateSourceLogic.TemplateSourceSpec> existing = TemplateStore.listCustomSources(this);
            if (existing.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
                urlField.setError(I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
                return;
            }
            boolean dup = TemplatesActivity.officialCatalogUrl().equals(normUrl);
            for (TemplateSourceLogic.TemplateSourceSpec s : existing) {
                if (normUrl.equals(s.url)) { dup = true; break; }
            }
            if (dup) { urlField.setError(I18n.t(S.tpl_src_err_duplicate_url)); return; }
            String rawName = nameField.getTrimmed();
            sd.dismiss();

            Context app = getApplicationContext();
            runTemplateOp(S.tpl_src_adding_title, I18n.t(S.tpl_src_adding_msg, normUrl), S.tpl_src_add_failed,
                (cancel, progress) -> {
                    TemplatesActivity.AddedTemplateSourceResult added =
                        TemplatesActivity.fetchAndAddTemplateSource(app, rawName, rawUrl, cancel);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    return added;
                },
                added -> {
                    tplCounts.put(added.source.id, added.refresh.count);
                    tplUpdatedMs.put(added.source.id, added.refresh.updatedAtMs);
                    render();
                    reloadStatusesAsync();
                    Toast.makeText(this, I18n.p(S.tpl_src_added_toast_one, S.tpl_src_added_toast_other,
                        added.refresh.count, added.source.name, added.refresh.count), Toast.LENGTH_LONG).show();
                });
        });
        sd.show();
    }

    private void refreshSingleTemplateSource(TemplateSourceLogic.TemplateSourceSpec src) {
        Context app = getApplicationContext();
        runTemplateOp(S.tpl_refreshing_title, I18n.t(S.tpl_refreshing_source, src.name), S.tpl_refresh_failed,
            (cancel, progress) -> {
                TemplateStore.RefreshResult res = TemplatesActivity.refreshTemplateSource(app, src, cancel);
                if (src.isOfficial()) AppCompatStore.refreshBestEffort(app, cancel);
                UpdateHubStore.refreshSnapshotAsync(app);
                return res;
            },
            res -> {
                if (!res.notModified) {
                    tplCounts.put(src.id, res.count);
                    if (res.updatedAtMs > 0L) tplUpdatedMs.put(src.id, res.updatedAtMs);
                }
                render();
                reloadStatusesAsync();
                Toast.makeText(this, res.notModified
                    ? I18n.t(S.tpl_src_refresh_up_to_date, src.name)
                    : I18n.p(S.tpl_src_refresh_updated_one, S.tpl_src_refresh_updated_other,
                        res.count, src.name, res.count), Toast.LENGTH_SHORT).show();
            });
    }

    private <T> void runTemplateOp(int titleId, String initialMsg, int failTitleId,
                                   AsyncActionRunner.ProgressTask<T> task, Consumer<T> onSuccess) {
        String failTitle = I18n.t(failTitleId);
        AsyncActionRunner.runWithProgress(this, p, I18n.t(titleId), initialMsg, true, failTitle,
            task, onSuccess, NOOP,
            e -> UiKit.styledConfirmDialog(this, p, failTitle, StoreUi.errorMessage(e), I18n.t(S.common_ok), false, null));
    }

    private void confirmDeleteTemplateSource(TemplateSourceLogic.TemplateSourceSpec src) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_src_del_title, src.name),
            I18n.t(S.tpl_src_del_msg, src.url), I18n.t(S.common_delete), true, () -> {
                Context app = getApplicationContext();
                AsyncActionRunner.runAsync(this, () -> {
                    TemplatesActivity.removeTemplateSource(app, src.id);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    return Boolean.TRUE;
                }, ok -> {
                    tplCounts.remove(src.id);
                    tplUpdatedMs.remove(src.id);
                    render();
                    reloadStatusesAsync();
                    Toast.makeText(this, I18n.t(S.tpl_src_deleted_toast, src.name), Toast.LENGTH_SHORT).show();
                }, null);
            });
    }

    private static String uniqueSourceId(List<NixStoreLogic.SourceSpec> list, String name) {
        String base = NixStoreLogic.sanitizeSourceId(name);
        if (base.isEmpty() || NixStoreLogic.isBuiltinSourceId(base)) base = "src";
        String cand = base;
        int n = 2;
        while (true) {
            boolean used = NixStoreLogic.isBuiltinSourceId(cand);
            for (NixStoreLogic.SourceSpec s : list) if (s.id.equals(cand)) { used = true; break; }
            if (!used) return cand;
            cand = base + "-" + (n++);
        }
    }
}
