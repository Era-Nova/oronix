package today.honkai.oronix.store;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * Package sources page:
 * 1. Built-in Nix Package Sources
 * 2. Custom Nix Flake Sources (with linked global binary caches and the templates they export)
 * 3. Download Acceleration cross-links (Primary Mirror & Binary Caches, Proxy & GitHub Acceleration)
 */
public final class SourcesActivity extends OronixActivity {
    private static final String CACHE_NEW_KEY = "__new__";
    private static final String ADD_FLAKE_KEY = "flake";
    private static final String ADD_SUGGESTED_KEY = "suggested";

    private static final class LoadResult {
        final Map<String, NixStoreLogic.SourceState> states;
        final Map<String, Integer> counts;
        final Map<String, Integer> tplCounts;

        LoadResult(Map<String, NixStoreLogic.SourceState> states, Map<String, Integer> counts,
                   Map<String, Integer> tplCounts) {
            this.states = states;
            this.counts = counts;
            this.tplCounts = tplCounts;
        }
    }

    private static final class BatchRefreshResult {
        int total;
        int updated;
        int failed;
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
        refreshAll.setOnClickListener(v -> refreshAllSources());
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
            Map<String, Integer> nextTplCounts = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : NixStoreRepo.allSources(app)) {
                NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, s.id);
                nextStates.put(s.id, st);
                nextCounts.put(s.id, NixStoreRepo.countIndexedPackages(app, st));
                nextTplCounts.put(s.id, TemplateStore.listFlakePresets(app, s).size());
            }
            return new LoadResult(nextStates, nextCounts, nextTplCounts);
        }, res -> {
            if (gen != loadGen.get()) return;
            states = res.states;
            counts = res.counts;
            tplCounts = res.tplCounts;
            render();
        }, null);
    }

    private void showAddSourceChooser() {
        NixStoreLogic.Suggestion suggested = NixStoreLogic.QRZBING_NUR_SUGGESTION;
        boolean suggestedAdded = false;
        for (NixStoreLogic.SourceSpec s : StorePrefs.getCustomSources(this)) {
            if (s.flakeUrl.equals(suggested.source.flakeUrl)) { suggestedAdded = true; break; }
        }
        SelectionDialog.Builder b = SelectionDialog.builder(this, p, I18n.t(S.source_add_menu_title))
            .addOption(ADD_FLAKE_KEY, I18n.t(S.source_add_flake), null);
        if (!suggestedAdded) {
            b.addOption(ADD_SUGGESTED_KEY, suggested.source.name, I18n.t(S.source_suggest_qrzbing_sub));
        }
        b.onSelect(opt -> {
                if (ADD_FLAKE_KEY.equals(opt.key)) showSourceDialog(null, null);
                else if (ADD_SUGGESTED_KEY.equals(opt.key)) showSuggestionDialog(suggested);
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
            this::refreshAllSources);
        FormBuilder.CardBuilder builtinCard = fb.addCard(0);
        for (NixStoreLogic.SourceSpec b : builtins) {
            builtinCard.row(b.name, formatNixSourceSubtitle(b, extras, true),
                makeRefreshButton(() -> refreshSingleNixSource(b)), () -> showBuiltinInfo(b));
        }
        builtinCard.toggle(I18n.t(S.source_nixpkgs_index), I18n.t(S.source_nixpkgs_index_sub),
            StorePrefs.usesNixpkgsIndex(this), on -> StorePrefs.setUsesNixpkgsIndex(this, on));

        /* 2. Custom Nix Flake Sources */
        FormBuilder.CardBuilder customCard = fb.addSectionCard(I18n.t(S.source_sec_custom));
        for (NixStoreLogic.SourceSpec spec : custom) {
            LinearLayout trailing = makeTrailingActions(
                () -> refreshSingleNixSource(spec), v -> showSourceMenu(v, spec));
            customCard.row(spec.name, formatNixSourceSubtitle(spec, extras, false), trailing, () -> showSourceDialog(spec, null));
        }
        customCard.nav(I18n.t(S.source_add_flake), null, () -> showSourceDialog(null, null));

        /* 3. Download Acceleration */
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
        Integer tpl = tplCounts.get(spec.id);
        if (tpl != null && tpl > 0) {
            sb.append('\n').append(I18n.p(S.source_templates_one, S.source_templates_other, tpl, tpl));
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
            else if (item.getItemId() == 1) showSourceDialog(spec, null);
            else if (item.getItemId() == 2) confirmDeleteSource(spec);
            return true;
        });
        pm.show();
    }

    /* ======================== DIRECT & BATCH SOURCE REFRESH ======================== */

    private static Instance pickHelperNixInstance(Context app) {
        Instance fallback = null;
        for (Instance inst : InstanceStore.list(app)) {
            if (inst == null || !SharedNixStore.hasNix(app, inst.rootfsDir())) continue;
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

    private void refreshAllSources() {
        Context app = getApplicationContext();
        String title = I18n.t(S.source_refresh_all_title);
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), true, title,
            (cancel, progress) -> {
                List<NixStoreLogic.SourceSpec> nixSources = NixStoreRepo.allSources(app);
                Instance helper = pickHelperNixInstance(app);
                if (helper == null) throw new IOException(I18n.t(S.source_refresh_no_nix_instance));

                BatchRefreshResult out = new BatchRefreshResult();
                int totalSteps = nixSources.size();
                int step = 0;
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
                return out;
            },
            res -> {
                reloadStatusesAsync();
                if (res == null || res.cancelled) return;
                if (res.failed == 0) {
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

    /**
     * Prefills a new source from {@code suggested}, linked to the user's cache with the suggested URL or, until the
     * source is saved, to the suggested cache itself.
     */
    private void showSuggestionDialog(NixStoreLogic.Suggestion suggested) {
        MirrorLogic.ExtraCacheSpec existing =
            MirrorLogic.findExtraCacheByUrl(PrefsStore.getExtraCaches(this), suggested.cache.url, null);
        MirrorLogic.ExtraCacheSpec offered = existing != null ? existing : suggested.cache;
        NixStoreLogic.SourceSpec src = suggested.source;
        showSourceDialog(null, new NixStoreLogic.SourceSpec(src.id, src.name, src.type, src.flakeUrl, src.indexUrl,
            src.attrStripPrefix, offered.id, false), offered);
    }

    /** Edits {@code editing}, or adds a new source with its fields prefilled from {@code prefill} when given. */
    private void showSourceDialog(NixStoreLogic.SourceSpec editing, NixStoreLogic.SourceSpec prefill) {
        showSourceDialog(editing, prefill, null);
    }

    /** {@code offered} is a cache the new source links to that is added and enabled when the source is saved. */
    private void showSourceDialog(NixStoreLogic.SourceSpec editing, NixStoreLogic.SourceSpec prefill,
                                  MirrorLogic.ExtraCacheSpec offered) {
        NixStoreLogic.SourceSpec initial = editing != null ? editing : prefill;
        LinearLayout box = StoreUi.vBox(this);
        UiKit.InputField nameField = addField(box, S.mirror_field_name, S.source_field_name_hint,
            initial != null ? initial.name : "", 0, false, false);
        UiKit.InputField flakeField = addField(box, S.source_field_flake_url, S.source_field_flake_hint,
            initial != null ? initial.flakeUrl : "", 10, true, false);

        final String[] selectedCacheId = { "" };
        if (initial != null && findCache(initial.cacheId, offered) != null) {
            selectedCacheId[0] = initial.cacheId;
        }
        final boolean[] cacheTouched = { false };
        addCachePickerSection(box, selectedCacheId, cacheTouched, offered);

        final boolean[] advOpen = { initial != null && (!initial.indexUrl.isEmpty() || !initial.attrStripPrefix.isEmpty()) };
        TextView advToggle = UiKit.text(this, "", 12.5f, p.accentText, UiKit.SANS_MED);
        advToggle.setPadding(dp(2), dp(14), dp(2), dp(6));
        advToggle.setClickable(true);
        box.addView(advToggle);

        LinearLayout advBox = StoreUi.vBox(this);
        UiKit.InputField idxField = addField(advBox, S.source_field_index_url, S.source_field_index_hint,
            initial != null ? initial.indexUrl : "", 0, true, false);
        UiKit.InputField stripField = addField(advBox, S.source_field_strip, S.source_field_strip_hint,
            initial != null ? initial.attrStripPrefix : "", 10, false, false);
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
                    selectedCacheId[0], offered, advOpen, syncAdv)) {
                cacheTouched[0] = false;
                sd.dismiss();
            }
        });
        sd.show();
    }

    /** The user's cache {@code id}, or {@code offered} when it has that id and the user has not added it yet. */
    private MirrorLogic.ExtraCacheSpec findCache(String id, MirrorLogic.ExtraCacheSpec offered) {
        MirrorLogic.ExtraCacheSpec c = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), id);
        return c == null && offered != null && offered.id.equals(id) ? offered : c;
    }

    private void addCachePickerSection(LinearLayout box, String[] selectedCacheId, boolean[] cacheTouched,
                                       MirrorLogic.ExtraCacheSpec offered) {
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
            MirrorLogic.ExtraCacheSpec c = findCache(selectedCacheId[0], offered);
            boolean stored = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), selectedCacheId[0]) != null;
            if (c == null) {
                selectedCacheId[0] = "";
                cacheText.setTextColor(p.textSecondary);
                cacheText.setText(I18n.t(S.source_cache_unlinked));
                editCacheBtn.setVisibility(View.GONE);
            } else {
                cacheText.setTextColor(p.textPrimary);
                cacheText.setText(c.displayName() + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix))
                    + "\n" + c.effectiveUrl());
                editCacheBtn.setVisibility(stored ? View.VISIBLE : View.GONE);
            }
        };
        updateCacheBox.run();

        cacheBox.setOnClickListener(v -> {
            SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.source_cache_pick_title))
                .addOption("", I18n.t(S.source_cache_none_opt), null)
                .selectedKey(selectedCacheId[0]);
            List<MirrorLogic.ExtraCacheSpec> caches = PrefsStore.getExtraCaches(this);
            if (offered != null && MirrorLogic.findExtraCacheById(caches, offered.id) == null) caches.add(0, offered);
            for (MirrorLogic.ExtraCacheSpec c : caches) {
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
            if (cur == null) return;
            MirrorsActivity.showExtraCacheDialog(this, p, cur, I18n.t(S.source_cache_edit_note), updated -> {
                cacheTouched[0] = true;
                updateCacheBox.run();
            });
        });
    }

    /** Adds {@code cache} to the user's caches, or enables the one with its id. */
    private void enableCache(MirrorLogic.ExtraCacheSpec cache) {
        List<MirrorLogic.ExtraCacheSpec> list = PrefsStore.getExtraCaches(this);
        MirrorLogic.ExtraCacheSpec cur = MirrorLogic.findExtraCacheById(list, cache.id);
        if (cur != null && cur.enabled) return;
        MirrorLogic.ExtraCacheSpec on = cur != null ? cur : cache;
        on = new MirrorLogic.ExtraCacheSpec(on.id, on.name, on.url, on.publicKey, on.priority, true);
        if (cur != null) list.set(list.indexOf(cur), on);
        else list.add(on);
        PrefsStore.saveExtraCaches(this, list);
        MirrorsActivity.syncCachesWithNotice(this, null);
    }

    private boolean saveCustomNixSource(NixStoreLogic.SourceSpec editing, UiKit.InputField nameField,
                                        UiKit.InputField flakeField, UiKit.InputField idxField,
                                        UiKit.InputField stripField, String cacheId,
                                        MirrorLogic.ExtraCacheSpec offered, boolean[] advOpen, Runnable syncAdv) {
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
        if (offered != null && offered.id.equals(cacheId)) enableCache(offered);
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
        if (linked != null && others > 0) {
            msg += "\n\n" + I18n.p(S.source_del_msg_shared_cache_one, S.source_del_msg_shared_cache_other,
                others, linked.displayName(), others);
        }

        LinearLayout box = StoreUi.vBox(this);
        TextView msgTv = StoreUi.bodyText(this, p, msg, 13.5f, 3f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        box.addView(msgTv);

        final CheckBox rmCacheCb = (linked != null && others == 0)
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
