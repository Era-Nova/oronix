package today.honkai.oronix.store;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.StoreCatalogLogic;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.widget.UiKit;

/**
 * Modal workflows extracted from {@link StoreActivity}:
 * dry-run cache probe & install, channel package install, local build confirmation,
 * installed package details, per-package rollback/history, source rev history, and whitelist add.
 */
final class StorePackageDialog {
    private StorePackageDialog() {}

    /* ======================== SOURCE HISTORY & SWITCH ======================== */

    static void showSourceHistoryDialog(StoreActivity act) {
        NixStoreLogic.SourceSpec spec = act.sourceSpec;
        NixStoreLogic.SourceState state = act.sourceState;
        if (spec == null || state == null) return;
        UiKit.Palette p = act.palette();

        LinearLayout box = StoreUi.vBox(act);
        String curTime = StoreUi.formatShortTime(state.updatedAtMs);
        String curLine = I18n.t(S.store_cur_ver_prefix, state.shortRev())
            + (curTime.isEmpty() ? "" : (" · " + curTime))
            + " · " + StoreUi.formatPackageCount(act.indexedCount);
        addHistoryHeader(act, p, box, curLine, S.store_history_hint);

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, I18n.t(S.store_source_history_title, spec.name), box, 0.6f);
        List<NixStoreLogic.SourceRev> hist = state.history;
        if (hist.isEmpty()) {
            box.addView(UiKit.text(act, I18n.t(S.store_history_empty, NixStoreLogic.MAX_SOURCE_HISTORY),
                13f, p.textTertiary, UiKit.SANS));
        } else {
            for (NixStoreLogic.SourceRev h : hist) {
                int avail = NixStoreRepo.sourceRevAvailability(act, spec, h);
                String status = I18n.t(avail == NixStoreRepo.AVAIL_LOCAL ? S.store_avail_local_switch
                    : (avail == NixStoreRepo.AVAIL_REMOTE ? S.store_avail_remote_refetch : S.store_avail_none_rollback));
                String t = StoreUi.formatShortTime(h.updatedAtMs);
                box.addView(StoreUi.actionRow(act, p, h.shortRev(), (t.isEmpty() ? "" : (t + " · ")) + status,
                    avail != NixStoreRepo.AVAIL_NONE, v -> {
                        if (avail == NixStoreRepo.AVAIL_NONE) {
                            Toast.makeText(act, I18n.t(spec.isChannel() ? S.store_err_gc_channel : S.store_err_gc_flake),
                                Toast.LENGTH_LONG).show();
                            return;
                        }
                        sd.dismiss();
                        confirmSwitchSourceRev(act, spec, h, avail == NixStoreRepo.AVAIL_REMOTE);
                    }));
            }
        }
        sd.addSecondaryAction(p, I18n.t(S.store_update_to_latest), () -> {
            sd.dismiss();
            act.startRefreshSource();
        });
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void confirmSwitchSourceRev(StoreActivity act, NixStoreLogic.SourceSpec spec,
                                               NixStoreLogic.SourceRev target, boolean remote) {
        String msg = I18n.t(S.store_switch_rev_msg, spec.name, target.shortRev());
        if (remote) {
            msg += "\n\n" + I18n.t(S.store_switch_rev_remote);
            if (!spec.indexUrl.isEmpty()) msg += I18n.t(S.store_switch_rev_ext_index);
        }
        UiKit.styledConfirmDialog(act, act.palette(), I18n.t(S.store_switch_rev_title), msg,
            I18n.t(remote ? S.store_fetch_and_switch : S.store_switch_btn), false,
            () -> act.runCancellableOp(I18n.t(S.store_op_switch_source),
                (cancel, onStatus) -> NixStoreRepo.switchSourceToRev(
                    act.getApplicationContext(), act.instance, spec.id, target, cancel, onStatus),
                res -> {
                    Toast.makeText(act, I18n.t(S.store_switched_rev, res.source.shortRev(), res.packageCount),
                        Toast.LENGTH_SHORT).show();
                    act.reloadStateAsync();
                }));
    }

    /* ======================== WHITELIST ADD ======================== */

    static void showAddWhitelistDialog(StoreActivity act) {
        UiKit.Palette p = act.palette();
        UiKit.InputField attrField = UiKit.inputField(act, p, null, I18n.t(S.store_wl_input_hint), "", false);
        attrField.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_wl_add_title), attrField.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_add), () -> {
            String attr = attrField.getTrimmed();
            if (!NixStoreLogic.isValidAttr(attr)) {
                attrField.setError(I18n.t(S.store_err_attr_invalid));
                return;
            }
            act.setWhitelisted(attr, true);
            sd.dismiss();
        });
        sd.show();
    }

    /* ======================== PACKAGE PROBE & INSTALL ======================== */

    static void showPackageDialog(StoreActivity act, NixStoreLogic.PkgRow row) {
        showPackageDialog(act, act.sourceSpec, act.sourceState, row, null, "", false);
    }

    static void showPackageDialog(StoreActivity act, NixStoreLogic.SourceSpec targetSpec,
                                  NixStoreLogic.SourceState targetState, NixStoreLogic.PkgRow row,
                                  NixStoreLogic.InstalledPkg explicitExisting, String overrideFlakeRef, boolean isSwitch) {
        new PackageProbeSession(act, targetSpec, targetState, row, explicitExisting, overrideFlakeRef, isSwitch).show();
    }

    private static final class PackageProbeSession implements View.OnClickListener {
        private final StoreActivity act;
        private final UiKit.Palette p;
        private final NixStoreLogic.SourceSpec targetSpec;
        private final NixStoreLogic.PkgRow row;
        private final String sid;
        private final NixStoreLogic.InstalledPkg existing;
        private final String overrideFlakeRef;
        private final boolean isSwitch;

        private NixStoreLogic.SourceState curState;
        private HttpClient.CancelToken probeTok;
        private NixStoreLogic.DryRunPlan curPlan;
        private boolean curAllowUnfree;

        private UiKit.StyledDialog sd;
        private TextView metaTv;
        private ProgressBar pb;
        private TextView probeMsg;
        private TextView preview;
        private LinearLayout neuBtn;
        private LinearLayout posBtn;

        PackageProbeSession(StoreActivity act, NixStoreLogic.SourceSpec targetSpec,
                            NixStoreLogic.SourceState targetState, NixStoreLogic.PkgRow row,
                            NixStoreLogic.InstalledPkg explicitExisting, String overrideFlakeRef, boolean isSwitch) {
            this.act = act;
            this.p = act.palette();
            this.targetSpec = targetSpec;
            this.curState = targetState;
            this.row = row;
            this.sid = targetState != null && !targetState.sourceId.isEmpty() ? targetState.sourceId : targetSpec.id;
            this.existing = explicitExisting != null ? explicitExisting : act.findInstalled(row.attr);
            this.overrideFlakeRef = overrideFlakeRef;
            this.isSwitch = isSwitch;
        }

        void show() {
            LinearLayout box = StoreUi.vBox(act);
            metaTv = UiKit.text(act, formatPkgMeta(row, sid, curState), 12.5f, p.textSecondary, UiKit.SANS_MED);
            box.addView(metaTv);
            if (!row.description.isEmpty()) {
                TextView dv = UiKit.text(act, row.description, 13.5f, p.textPrimary, UiKit.SANS);
                dv.setPadding(0, UiKit.dp(act, 8), 0, 0);
                box.addView(dv);
            }

            String fhsBase = NixStoreLogic.fhsBaseAttr(row.attr);
            TextView fhsAltBtn = addFhsWarningBanner(act, p, box, fhsBase);

            LinearLayout probeRow = UiKit.buttonRow(act);
            pb = new ProgressBar(act, null, android.R.attr.progressBarStyleSmall);
            probeRow.addView(pb);
            probeMsg = UiKit.text(act, I18n.t(S.store_probe_preparing), 13f, p.textSecondary, UiKit.SANS);
            probeMsg.setPadding(UiKit.dp(act, 8), 0, 0, 0);
            probeRow.addView(probeMsg, StoreUi.lpWeight1(act, 0, 0));
            box.addView(probeRow, UiKit.lpMatchWrap(act, 12, 0));

            preview = StoreUi.monoBox(act, p, "", 11.5f, p.textSecondary);
            preview.setVisibility(View.GONE);
            box.addView(preview, UiKit.lpMatchWrap(act, 8, 0));

            CheckBox wlCb = StoreUi.checkBox(act, p, I18n.t(S.store_wl_checkbox), 13.5f, act.isWhitelisted(row.attr));
            wlCb.setOnCheckedChangeListener((b, checked) -> {
                act.setWhitelisted(row.attr, checked);
                syncButtons();
            });
            box.addView(wlCb, UiKit.lpMatchWrap(act, 10, 0));

            sd = StoreUi.scrollDialog(act, p, row.attr, box, 0.6f);
            sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
            neuBtn = sd.addSecondaryAction(p, I18n.t(S.store_reprobe), null);
            posBtn = sd.addPrimaryAction(p, I18n.t(S.common_install), null);
            neuBtn.setOnClickListener(this);
            posBtn.setOnClickListener(this);
            StoreUi.setButtonState(posBtn, I18n.t(S.common_install), false);
            sd.dialog.setOnDismissListener(d -> { if (probeTok != null) probeTok.cancel(); });
            sd.show();

            if (fhsAltBtn != null && curState != null && !curState.rev.isEmpty()) {
                probeFhsAlternativeAsync(fhsBase, fhsAltBtn);
            }
            if (row.unfree && !act.isWhitelisted(row.attr)) {
                curPlan = new NixStoreLogic.DryRunPlan(
                    Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                    "", true, "", false, 0, -1, false);
                syncButtons();
            } else {
                startProbe(row.unfree || act.isWhitelisted(row.attr));
            }
        }

        private void probeFhsAlternativeAsync(String fhsBase, TextView fhsAltBtn) {
            Context app = act.getApplicationContext();
            NixStoreLogic.SourceState initState = curState;
            String sys = NixStoreRepo.currentSystem();
            AsyncActionRunner.runBackground(() -> {
                if (sys == null) return;
                File idx = NixStoreRepo.indexFile(app, sid, initState.rev, sys);
                if (idx == null || !idx.isFile()) return;
                try (InputStream in = new FileInputStream(idx)) {
                    NixStoreLogic.PkgRow alt = NixStoreLogic.lookupAttrsInIndex(
                        in, Collections.singleton(fhsBase)).get(fhsBase);
                    if (alt == null) return;
                    act.main.post(() -> {
                        if (!sd.isShowing() || !act.isAlive()) return;
                        fhsAltBtn.setVisibility(View.VISIBLE);
                        fhsAltBtn.setOnClickListener(v -> {
                            sd.dismiss();
                            showPackageDialog(act, targetSpec, initState, alt, null, "", false);
                        });
                    });
                } catch (Throwable ignored) {}
            });
        }

        private void startProbe(boolean allowUnfree) {
            if (probeTok != null) probeTok.cancel();
            HttpClient.CancelToken tok = new HttpClient.CancelToken();
            probeTok = tok;
            curPlan = null;
            curAllowUnfree = allowUnfree;
            pb.setVisibility(View.VISIBLE);
            probeMsg.setTextColor(p.textSecondary);
            probeMsg.setText(I18n.t(allowUnfree ? S.store_probing_unfree : S.store_probing));
            syncButtons();

            Context app = act.getApplicationContext();
            NixStoreLogic.SourceState initialState = curState;
            AsyncActionRunner.runBackground(() -> {
                try {
                    Consumer<String> onProbeLine = msg -> act.main.post(() -> {
                        if (sd.isShowing() && probeTok == tok && curPlan == null) probeMsg.setText(msg);
                    });
                    NixStoreLogic.SourceState effState = initialState;
                    if ((overrideFlakeRef == null || overrideFlakeRef.isEmpty())
                            && targetSpec != null && targetSpec.isFlake()
                            && !NixStoreRepo.isSourceStorePresent(app, effState)) {
                        effState = NixStoreRepo.ensureFlakeSourceFetched(app, act.instance, targetSpec, tok, onProbeLine);
                        NixStoreLogic.SourceState fetched = effState;
                        act.main.post(() -> {
                            if (!sd.isShowing() || probeTok != tok) return;
                            curState = fetched;
                            metaTv.setText(formatPkgMeta(row, sid, fetched));
                        });
                    }
                    NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                        app, act.instance, targetSpec, effState, overrideFlakeRef, row.attr, allowUnfree, tok, onProbeLine);
                    NixStoreLogic.SourceState finalState = effState;
                    act.main.post(() -> finishProbe(tok, finalState, plan));
                } catch (HttpClient.CancelledException ignored) {
                } catch (Throwable t) {
                    String err = t.getMessage();
                    NixStoreLogic.DryRunPlan errPlan = new NixStoreLogic.DryRunPlan(
                        Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                        "", false, err, false, (err != null && !err.isEmpty()) ? 1 : 0, -1, false);
                    act.main.post(() -> finishProbe(tok, curState, errPlan));
                }
            });
        }

        private void finishProbe(HttpClient.CancelToken tok, NixStoreLogic.SourceState state,
                                 NixStoreLogic.DryRunPlan plan) {
            if (!sd.isShowing() || probeTok != tok) return;
            curState = state;
            curPlan = plan;
            syncButtons();
        }

        private void syncButtons() {
            boolean inWl = act.isWhitelisted(row.attr);
            preview.setVisibility(View.GONE);
            if (curPlan == null) {
                probeMsg.setPadding(UiKit.dp(act, 8), 0, 0, 0);
                StoreUi.setButtonState(posBtn, I18n.t(S.common_install), false);
                neuBtn.setVisibility(View.GONE);
                return;
            }
            pb.setVisibility(View.GONE);
            probeMsg.setPadding(0, 0, 0, 0);
            neuBtn.setVisibility(View.VISIBLE);
            String skippedNote = curPlan.skippedCaches.isEmpty() ? ""
                : ("\n" + I18n.t(S.store_skipped_caches, TextUtils.join(", ", curPlan.skippedCaches)));
            boolean sameRev = existing != null && existing.isManaged() && curState != null
                && sid.equals(existing.sourceId)
                && ((!curState.rev.isEmpty() && curState.rev.equals(existing.rev))
                    || (!curState.storePath.isEmpty() && curState.storePath.equals(existing.immutableSourceStorePath())));

            if (curPlan.unfreeBlocked) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText(I18n.t(S.store_probe_unfree_blocked));
                StoreUi.setButtonState(posBtn, I18n.t(S.store_need_unfree_btn), false);
                StoreUi.setButtonText(neuBtn, I18n.t(S.store_allow_unfree_probe));
            } else if (!curPlan.error.isEmpty()) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText(I18n.t(S.store_probe_failed, curPlan.error) + skippedNote);
                boolean sigkill = curPlan.exitCode == 137;
                StoreUi.setButtonState(posBtn, I18n.t(sigkill ? S.rel_btn_diagnose_fix : S.store_cannot_install), sigkill);
                StoreUi.setButtonText(neuBtn, I18n.t(S.store_reprobe));
            } else if (curPlan.isCacheHit()) {
                probeMsg.setTextColor(p.greenPillText);
                if (curPlan.isAlreadyInStore()) {
                    probeMsg.setText(I18n.t(S.store_all_in_store));
                } else {
                    String sz = curPlan.fetchSummary.isEmpty() ? "" : (": " + curPlan.fetchSummary);
                    String fb = curPlan.usedFallback ? I18n.t(S.store_fallback_cache_suffix) : "";
                    int fn = curPlan.toFetch.size();
                    probeMsg.setText(I18n.p(S.store_cache_hit_fetch_one, S.store_cache_hit_fetch_other, fn, fn, sz, fb) + skippedNote);
                }
                boolean alreadySame = sameRev && curPlan.isAlreadyInStore();
                StoreUi.setButtonState(posBtn, alreadySame ? I18n.t(S.store_tab_installed)
                    : installActionLabel(existing, isSwitch, curState, curPlan.isAlreadyInStore()), !alreadySame);
                StoreUi.setButtonText(neuBtn, I18n.t(existing != null ? S.common_uninstall : S.store_reprobe));
            } else {
                probeMsg.setTextColor(p.danger);
                String fetchPart = formatFetchPart(curPlan, S.store_also_fetch_one, S.store_also_fetch_other);
                int bn = curPlan.truncated
                    ? Math.max(curPlan.declaredBuildCount, Math.max(1, curPlan.toBuild.size()))
                    : curPlan.toBuild.size();
                boolean canBuild = !curPlan.truncated && inWl;
                String missMsg = canBuild
                    ? I18n.p(S.store_cache_miss_wl_one, S.store_cache_miss_wl_other, bn, bn, fetchPart)
                    : I18n.p(S.store_cache_miss_blocked_one, S.store_cache_miss_blocked_other, bn, bn, fetchPart);
                probeMsg.setText(missMsg + skippedNote);
                if (!curPlan.truncated) {
                    preview.setText(formatBuildPreview(curPlan.toBuild));
                    preview.setVisibility(View.VISIBLE);
                }
                String posLabel = curPlan.truncated ? I18n.t(S.store_cannot_install)
                    : (inWl ? I18n.t(S.store_local_build_n, curPlan.toBuild.size()) : I18n.t(S.store_needs_local_build));
                StoreUi.setButtonState(posBtn, posLabel, canBuild);
                StoreUi.setButtonText(neuBtn, I18n.t(S.store_reprobe));
            }
        }

        @Override
        public void onClick(View v) {
            if (v == posBtn) {
                if (curPlan == null) return;
                if (!curPlan.error.isEmpty() && curPlan.exitCode == 137) {
                    ReliabilityMonitor.Incident inc = ReliabilityMonitor.findRecentIncident(act.instanceId, 60_000L);
                    if (inc != null) ReliabilityUi.showSigkillDialog(act, p, inc);
                    else act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_RELIABILITY));
                    return;
                }
                if (curPlan.isCacheHit()) {
                    sd.dismiss();
                    startInstall(act, targetSpec, curState, overrideFlakeRef, row.attr, row.version,
                        false, curAllowUnfree, !curPlan.skippedCaches.isEmpty(), null);
                } else if (!curPlan.truncated && !curPlan.toBuild.isEmpty() && act.isWhitelisted(row.attr)) {
                    confirmLocalBuild(act, targetSpec, curState, overrideFlakeRef, row.attr, row.version,
                        curPlan, curAllowUnfree, sd);
                }
            } else if (v == neuBtn) {
                if (curPlan != null && curPlan.unfreeBlocked) {
                    startProbe(true);
                } else if (curPlan != null && curPlan.isCacheHit() && existing != null) {
                    sd.dismiss();
                    act.confirmRemove(existing);
                } else {
                    startProbe(curAllowUnfree);
                }
            }
        }
    }

    private static TextView addFhsWarningBanner(Context ctx, UiKit.Palette p, LinearLayout box, String fhsBase) {
        if (fhsBase.isEmpty()) return null;
        LinearLayout warn = StoreUi.vBox(ctx);
        warn.setBackground(UiKit.roundRect(ctx, p.accentSoft, 10f));
        warn.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10), UiKit.dp(ctx, 12), UiKit.dp(ctx, 10));
        warn.addView(UiKit.text(ctx, I18n.t(S.store_fhs_warn, fhsBase), 12.5f, p.textPrimary, UiKit.SANS));
        TextView altBtn = UiKit.text(ctx, I18n.t(S.store_fhs_switch, fhsBase), 13f, p.accentText, UiKit.SANS_MED);
        altBtn.setPadding(0, UiKit.dp(ctx, 6), 0, UiKit.dp(ctx, 2));
        altBtn.setClickable(true);
        altBtn.setFocusable(true);
        altBtn.setVisibility(View.GONE);
        warn.addView(altBtn);
        box.addView(warn, UiKit.lpMatchWrap(ctx, 10, 0));
        return altBtn;
    }

    private static String installActionLabel(NixStoreLogic.InstalledPkg existing, boolean isSwitch,
                                             NixStoreLogic.SourceState effState, boolean alreadyInStore) {
        if (existing != null) {
            boolean forward = !isSwitch && effState != null && effState.historyIndexOf(existing.rev) >= 0;
            return I18n.t(isSwitch ? S.store_switch_install
                : (forward ? S.store_update_install : S.store_switch_or_update));
        }
        return I18n.t(alreadyInStore ? S.store_install_cached : S.common_install);
    }

    private static String formatFetchPart(NixStoreLogic.DryRunPlan plan, int oneId, int otherId) {
        int fn = plan.toFetch.size();
        if (fn == 0) return "";
        String szPart = plan.fetchSummary.isEmpty() ? "" : (" (" + plan.fetchSummary + ")");
        return I18n.p(oneId, otherId, fn, fn, szPart);
    }

    private static void confirmLocalBuild(StoreActivity act, NixStoreLogic.SourceSpec targetSpec,
                                          NixStoreLogic.SourceState targetState, String overrideFlakeRef,
                                          String attr, String version, NixStoreLogic.DryRunPlan plan,
                                          boolean allowUnfree, UiKit.StyledDialog parentDlg) {
        UiKit.Palette p = act.palette();
        LinearLayout box = StoreUi.vBox(act);

        int bn = plan.toBuild.size();
        String fetchPart = formatFetchPart(plan, S.store_build_confirm_fetch_one, S.store_build_confirm_fetch_other);
        StringBuilder hsb = new StringBuilder();
        hsb.append(I18n.p(S.store_build_confirm_base_one, S.store_build_confirm_base_other, bn, bn, fetchPart));
        if (allowUnfree) hsb.append('\n').append(I18n.t(S.store_build_confirm_unfree));
        if (!plan.skippedCaches.isEmpty()) {
            hsb.append('\n').append(I18n.t(S.store_build_confirm_skipped, TextUtils.join(", ", plan.skippedCaches)));
        }
        hsb.append('\n').append(I18n.t(S.store_build_confirm_caution));
        box.addView(UiKit.text(act, hsb.toString(), 13f, p.textSecondary, UiKit.SANS));

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bn; i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(NixStoreLogic.drvDisplayName(plan.toBuild.get(i)));
        }
        TextView listTv = UiKit.text(act, sb.toString(), 11.5f, p.textPrimary, Typeface.MONOSPACE);
        listTv.setPadding(UiKit.dp(act, 10), UiKit.dp(act, 8), UiKit.dp(act, 10), UiKit.dp(act, 8));
        ScrollView sv = new ScrollView(act);
        sv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        sv.addView(listTv);
        int listH = bn <= 8 ? ViewGroup.LayoutParams.WRAP_CONTENT : UiKit.dp(act, 240);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH);
        slp.topMargin = UiKit.dp(act, 10);
        box.addView(sv, slp);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_build_confirm_title, attr), box);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.store_build_confirm_btn), () -> {
            sd.dismiss();
            if (parentDlg.isShowing()) parentDlg.dismiss();
            startInstall(act, targetSpec, targetState, overrideFlakeRef, attr, version,
                true, allowUnfree, false, null);
        });
        sd.show();
    }

    private static void startInstall(StoreActivity act, NixStoreLogic.SourceSpec targetSpec,
                                     NixStoreLogic.SourceState targetState, String overrideFlakeRef,
                                     String attr, String version, boolean allowLocalBuild,
                                     boolean allowUnfree, boolean allowFallback, Integer profilePriority) {
        String title = I18n.t(allowLocalBuild ? S.store_op_build_install : S.store_op_install, attr);
        act.runCancellableOp(title, (cancel, onStatus) -> checked(act,
            NixStoreRepo.installPackage(act.getApplicationContext(), act.instance, targetSpec, targetState,
                overrideFlakeRef, attr, version, allowLocalBuild, allowUnfree, allowFallback,
                profilePriority, cancel, onStatus), cancel),
            done -> onInstalled(act, done),
            err -> handleConflictOrError(act, attr, err, prio ->
                startInstall(act, targetSpec, targetState, overrideFlakeRef, attr, version,
                    allowLocalBuild, allowUnfree, allowFallback, prio)));
    }

    /* ======================== CHANNEL PACKAGE ======================== */

    static void showChannelItemDialog(StoreActivity act, StoreCatalogLogic.Item item,
                                      NixStoreLogic.InstalledPkg existing) {
        UiKit.Palette p = act.palette();
        boolean zh = I18n.isChinese();
        LinearLayout box = StoreUi.vBox(act);
        box.addView(UiKit.text(act, item.attr + (item.version.isEmpty() ? "" : (" " + item.version))
            + " · " + I18n.t(S.store_channel_source) + (item.unfree ? I18n.t(S.store_unfree_tag) : ""),
            12.5f, p.textSecondary, UiKit.SANS_MED));
        String desc = item.displayDescription(zh);
        if (!desc.isEmpty()) {
            TextView dv = UiKit.text(act, desc, 13.5f, p.textPrimary, UiKit.SANS);
            dv.setPadding(0, UiKit.dp(act, 8), 0, 0);
            box.addView(dv);
        }
        if (item.unfree) {
            TextView note = UiKit.text(act, I18n.t(S.store_channel_unfree_note, item.displayName(zh)),
                13f, p.textSecondary, UiKit.SANS);
            note.setPadding(0, UiKit.dp(act, 10), 0, 0);
            box.addView(note);
        }

        ChannelLogic.Package pkg = ChannelLogic.packageOf(item);
        boolean current = existing != null && item.out.equals(existing.storePath);
        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, item.displayName(zh), box, 0.6f);
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (existing != null) {
            sd.addDangerAction(p, I18n.t(S.common_uninstall), () -> {
                sd.dismiss();
                act.confirmRemove(existing);
            });
        }
        String label = current ? I18n.t(S.store_tab_installed)
            : I18n.t(existing != null ? S.store_update_install
                : (item.unfree ? S.store_channel_accept_build : S.common_install));
        LinearLayout pos = sd.addPrimaryAction(p, label, () -> {
            sd.dismiss();
            startChannelInstall(act, pkg, item.displayName(zh), null);
        });
        StoreUi.setButtonState(pos, label, !current);
        sd.show();
    }

    private static void startChannelInstall(StoreActivity act, ChannelLogic.Package pkg, String name,
                                            Integer profilePriority) {
        String title = I18n.t(pkg.drv.isEmpty() ? S.store_op_install : S.store_op_build_install, name);
        act.runCancellableOp(title, (cancel, onStatus) -> checked(act,
            NixStoreRepo.installStorePath(act.getApplicationContext(), act.instance,
                pkg, profilePriority, cancel, onStatus), cancel),
            done -> onInstalled(act, done),
            err -> handleConflictOrError(act, name, err, prio -> startChannelInstall(act, pkg, name, prio)));
    }

    private static void startReplace(StoreActivity act, NixStoreLogic.InstalledPkg bundle, ChannelLogic.Target target) {
        String name = bundle.displayTitle();
        boolean split = target.kind == ChannelLogic.Target.Kind.SPLIT;
        act.runCancellableOp(I18n.t(split ? S.store_op_split : S.store_op_move, name), (cancel, onStatus) ->
            NixStoreRepo.replaceInstall(act.getApplicationContext(), act.instance, bundle, target, cancel, onStatus),
            entries -> {
                Toast.makeText(act, split ? I18n.t(S.store_split_done_toast, name, entries.size())
                    : I18n.t(S.store_move_done_toast, name), Toast.LENGTH_SHORT).show();
                act.reloadStateAsync();
            });
    }

    /** An installed package and whether it runs on an older glibc than the instance's graphics driver. */
    private static final class Installed {
        final NixStoreLogic.InstalledPkg entry;
        final boolean olderGlibc;

        Installed(NixStoreLogic.InstalledPkg entry, boolean olderGlibc) {
            this.entry = entry;
            this.olderGlibc = olderGlibc;
        }
    }

    private static Installed checked(StoreActivity act, NixStoreLogic.InstalledPkg entry,
                                     HttpClient.CancelToken cancel) throws IOException {
        return new Installed(entry, !NixStoreRepo.olderGlibcThanDriver(act.getApplicationContext(), act.instance,
            Collections.singletonList(entry), cancel).isEmpty());
    }

    private static void onInstalled(StoreActivity act, Installed done) {
        NixStoreLogic.InstalledPkg entry = done.entry;
        int dn = entry.desktopKeys.size();
        String note = dn == 0 ? "" : I18n.p(S.store_installed_apps_added_one, S.store_installed_apps_added_other, dn, dn);
        Toast.makeText(act, I18n.t(S.store_installed_toast, entry.attr, note), Toast.LENGTH_SHORT).show();
        act.reloadStateAsync();
        if (!done.olderGlibc) return;
        UiKit.Palette p = act.palette();
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_glibc_older_title),
            StoreUi.bodyText(act, p, I18n.t(S.store_glibc_older_msg, entry.displayTitle()), 13.5f, 2f));
        sd.addPrimaryAction(p, I18n.t(S.common_ok), sd::dismiss);
        sd.show();
    }

    private static void handleConflictOrError(StoreActivity act, String targetName, Throwable err,
                                              Consumer<Integer> onRetryWithPriority) {
        if (err instanceof NixStoreRepo.ProfileConflictException) {
            showProfileConflictDialog(act, targetName, (NixStoreRepo.ProfileConflictException) err, onRetryWithPriority);
        } else {
            AsyncActionRunner.showError(act, act.palette(), I18n.t(S.turnip_op_failed), err);
        }
    }

    private static void showProfileConflictDialog(StoreActivity act, String targetName,
                                                  NixStoreRepo.ProfileConflictException ex,
                                                  Consumer<Integer> onRetryWithPriority) {
        if (!act.isAlive()) return;
        UiKit.Palette p = act.palette();
        NixCommonLogic.ProfileConflict c = ex.conflict;
        String existingName = !ex.existingDisplayName.isEmpty() ? ex.existingDisplayName : I18n.t(S.store_info_external);

        LinearLayout box = StoreUi.vBox(act);
        box.addView(StoreUi.bodyText(act, p, I18n.t(S.store_conflict_msg, targetName, existingName), 13.5f, 2f));

        StringBuilder detail = new StringBuilder();
        String file = c != null ? c.displayFile() : "";
        if (!file.isEmpty()) detail.append(I18n.t(S.store_conflict_detail_file, file));
        String existingDetail = existingName;
        if (c != null && !c.existingPkgName.isEmpty() && !c.existingPkgName.equals(existingName)) {
            existingDetail += " (" + c.existingPkgName + ")";
        }
        if (c != null && c.hasConflictPriority) existingDetail += " [priority " + c.conflictPriority + "]";
        if (detail.length() > 0) detail.append('\n');
        detail.append(I18n.t(S.store_conflict_detail_existing, existingDetail));
        String newDetail = (c != null && !c.newPkgName.isEmpty()) ? c.newPkgName : targetName;
        detail.append('\n').append(I18n.t(S.store_conflict_detail_new, newDetail));
        box.addView(StoreUi.monoBox(act, p, detail.toString(), 11.5f, p.textPrimary), UiKit.lpMatchWrap(act, 10, 4));

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, I18n.t(S.store_conflict_title, targetName), box, 0.62f);
        box.addView(StoreUi.actionRow(act, p,
            I18n.t(S.store_conflict_prefer_new_title, targetName, ex.preferNewPriority),
            I18n.t(S.store_conflict_prefer_new_sub, targetName, existingName), true, v -> {
                sd.dismiss();
                onRetryWithPriority.accept(ex.preferNewPriority);
            }));
        box.addView(StoreUi.actionRow(act, p,
            I18n.t(S.store_conflict_prefer_existing_title, existingName, ex.preferExistingPriority),
            I18n.t(S.store_conflict_prefer_existing_sub, existingName, targetName), true, v -> {
                sd.dismiss();
                onRetryWithPriority.accept(ex.preferExistingPriority);
            }));
        if (ex.existingInstalledPkg != null) {
            box.addView(StoreUi.actionRow(act, p,
                I18n.t(S.store_conflict_uninstall_existing_title, existingName),
                I18n.t(S.store_conflict_uninstall_existing_sub, targetName), true, v -> {
                    sd.dismiss();
                    act.confirmRemove(ex.existingInstalledPkg);
                }));
        }
        sd.addPrimaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.show();
    }

    /* ======================== INSTALLED INFO & PACKAGE HISTORY ======================== */

    static void showInstalledInfo(StoreActivity act, NixStoreLogic.InstalledPkg pkg) {
        UiKit.Palette p = act.palette();
        NixStoreRepo.UpdateInfo upd = act.findUpdate(pkg.profileKey);
        List<NixStoreLogic.PkgVersion> hist = act.findHistory(pkg.profileKey);

        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t(S.store_info_attr, pkg.displayTitle())).append('\n');
        sb.append(I18n.t(S.store_info_source,
            pkg.isManaged() ? (pkg.sourceId + " @ " + NixStoreLogic.shortRev(pkg.rev)) : I18n.t(S.store_info_external))).append('\n');
        if (!pkg.version.isEmpty()) sb.append(I18n.t(S.store_info_version, pkg.version)).append('\n');
        if (upd != null) {
            String curSrcVal = (upd.target != null ? I18n.t(S.store_channel_source) : upd.state.shortRev())
                + (!upd.row.version.isEmpty() ? (" (" + upd.row.version + ")") : "");
            sb.append(I18n.t(S.store_info_cur_source, curSrcVal)).append('\n');
        }
        if (!pkg.profileKey.isEmpty()) sb.append(I18n.t(S.store_info_profile_key, pkg.profileKey)).append('\n');
        if (pkg.priority != NixStoreLogic.DEFAULT_PROFILE_PRIORITY) {
            sb.append(I18n.t(S.store_info_priority, pkg.priority)).append('\n');
        }
        if (!pkg.storePath.isEmpty()) sb.append(I18n.t(S.store_info_store_path, pkg.storePath)).append('\n');
        if (!pkg.desktopKeys.isEmpty()) {
            sb.append(I18n.t(S.store_info_desktop_entries, TextUtils.join(", ", pkg.desktopKeys)));
        }

        LinearLayout box = StoreUi.vBox(act);
        TextView infoTv = StoreUi.bodyText(act, p, sb.toString().trim(), 13f, 2f);
        infoTv.setPadding(0, 0, 0, UiKit.dp(act, 8));
        box.addView(infoTv);

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, pkg.displayTitle(), box, 0.6f);
        if (upd != null && upd.target != null && upd.target.replacesInstall()) {
            List<String> attrs = new ArrayList<>();
            for (ChannelLogic.Package q : upd.target.packages) attrs.add(q.attr);
            boolean split = upd.target.kind == ChannelLogic.Target.Kind.SPLIT;
            box.addView(StoreUi.actionRow(act, p,
                split ? I18n.t(S.store_split_into, attrs.size()) : I18n.t(S.store_move_title),
                I18n.t(split ? S.store_split_sub : S.store_move_sub, TextUtils.join(", ", attrs)), true, v -> {
                sd.dismiss();
                startReplace(act, pkg, upd.target);
            }));
        } else if (upd != null && upd.target != null) {
            String title = upd.sameVersion ? I18n.t(S.store_update_install)
                : I18n.t(S.store_update_to, upd.row.version);
            String sub = upd.sameVersion ? I18n.t(S.store_same_ver_rev_changed)
                : I18n.t(S.store_info_source, I18n.t(S.store_channel_source));
            box.addView(StoreUi.actionRow(act, p, title, sub, true, v -> {
                sd.dismiss();
                startChannelInstall(act, upd.target.packages.get(0), pkg.displayTitle(), null);
            }));
        } else if (upd != null) {
            String title = !upd.sameVersion
                ? I18n.t(upd.isForward ? S.store_update_to : S.store_switch_to, upd.row.version)
                : I18n.t(S.store_check_switch_cur, upd.state.shortRev());
            String sub = upd.sameVersion ? I18n.t(S.store_same_ver_rev_changed)
                : I18n.t(S.store_info_source, upd.spec.name + " @ " + upd.state.shortRev());
            box.addView(StoreUi.actionRow(act, p, title, sub, true, v -> {
                sd.dismiss();
                showPackageDialog(act, upd.spec, upd.state, upd.row, pkg, "", !upd.isForward);
            }));
        }
        if (hist != null && !hist.isEmpty()) {
            box.addView(StoreUi.actionRow(act, p, I18n.t(S.store_pkg_history_row, hist.size()),
                I18n.t(S.store_pkg_history_row_sub), true, v -> {
                    sd.dismiss();
                    showPkgHistoryDialog(act, pkg, hist);
                }));
        }
        sd.addDangerAction(p, I18n.t(S.common_uninstall), () -> {
            sd.dismiss();
            act.confirmRemove(pkg);
        });
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void showPkgHistoryDialog(StoreActivity act, NixStoreLogic.InstalledPkg pkg,
                                             List<NixStoreLogic.PkgVersion> hist) {
        UiKit.Palette p = act.palette();
        LinearLayout box = StoreUi.vBox(act);
        String curVer = !pkg.version.isEmpty() ? pkg.version : NixStoreLogic.storePathDisplayName(pkg.storePath);
        String curLine = I18n.t(S.store_cur_ver_prefix,
            curVer + (pkg.rev.isEmpty() ? "" : (" (" + NixStoreLogic.shortRev(pkg.rev) + ")")));
        addHistoryHeader(act, p, box, curLine, S.store_pkg_history_hint);

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p,
            I18n.t(S.store_source_history_title, pkg.displayTitle()), box, 0.6f);
        for (NixStoreLogic.PkgVersion h : hist) {
            boolean local = NixStoreRepo.isLocalStorePathPresent(act, h.storePath);
            boolean remote = !local && h.isRemoteRefetchable();
            String status = I18n.t(local ? S.store_avail_local_rollback
                : (remote ? S.store_avail_remote_check : S.store_avail_none_rollback));
            StringBuilder sub = new StringBuilder();
            if (!h.rev.isEmpty()) sub.append(NixStoreLogic.shortRev(h.rev)).append(" · ");
            String t = StoreUi.formatShortTime(h.installedAtMs);
            if (!t.isEmpty()) sub.append(t).append(" · ");
            sub.append(status);
            box.addView(StoreUi.actionRow(act, p, h.displayVersion(), sub.toString(), local || remote, v -> {
                if (!local && !remote) {
                    Toast.makeText(act, I18n.t(S.store_err_gc_pkg), Toast.LENGTH_LONG).show();
                    return;
                }
                sd.dismiss();
                if (local) {
                    UiKit.styledConfirmDialog(act, p, I18n.t(S.store_rollback_title, h.displayVersion()),
                        I18n.t(S.store_rollback_msg, pkg.displayTitle()), I18n.t(S.store_rollback_btn), false,
                        () -> startRollback(act, pkg, h, null));
                } else {
                    String sid = !h.sourceId.isEmpty() ? h.sourceId : "flake";
                    NixStoreLogic.SourceSpec spec = NixStoreRepo.findSource(act, sid);
                    if (!spec.isFlake() || !sid.equals(spec.id)) {
                        spec = new NixStoreLogic.SourceSpec(sid, sid, NixStoreLogic.SOURCE_TYPE_FLAKE,
                            h.lockedUrl, "", "", "", false);
                    }
                    NixStoreLogic.SourceState st = new NixStoreLogic.SourceState(
                        h.sourceId, h.rev, "", "", h.lockedUrl, h.installedAtMs, Collections.emptyList());
                    NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(h.attr, h.attr, h.version, h.unfree, "");
                    showPackageDialog(act, spec, st, row, pkg, h.lockedUrl, true);
                }
            }));
        }
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void startRollback(StoreActivity act, NixStoreLogic.InstalledPkg pkg,
                                      NixStoreLogic.PkgVersion target, Integer profilePriority) {
        act.runCancellableOp(I18n.t(S.store_op_rollback, pkg.displayTitle()),
            (cancel, onStatus) -> NixStoreRepo.restoreLocalPackage(
                act.getApplicationContext(), act.instance, pkg, target, profilePriority, cancel, onStatus),
            entry -> {
                Toast.makeText(act, I18n.t(S.store_rolled_back, target.displayVersion()), Toast.LENGTH_SHORT).show();
                act.reloadStateAsync();
            },
            err -> handleConflictOrError(act, pkg.displayTitle(), err,
                prio -> startRollback(act, pkg, target, prio)));
    }

    /* ======================== HELPERS ======================== */

    private static void addHistoryHeader(Context ctx, UiKit.Palette p, LinearLayout box,
                                         String curLine, int hintId) {
        box.addView(UiKit.text(ctx, curLine, 13f, p.textPrimary, UiKit.SANS_MED));
        TextView hint = UiKit.text(ctx, I18n.t(hintId), 12f, p.textSecondary, UiKit.SANS);
        hint.setPadding(0, UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 10));
        box.addView(hint);
    }

    private static String formatPkgMeta(NixStoreLogic.PkgRow row, String sid, NixStoreLogic.SourceState st) {
        return (row.pname.isEmpty() ? row.attr : row.pname)
            + (row.version.isEmpty() ? "" : (" " + row.version))
            + " · " + sid + " @ " + (st != null ? st.shortRev() : I18n.t(S.nix_rev_unpinned))
            + (row.unfree ? I18n.t(S.store_unfree_tag) : "");
    }

    private static String formatBuildPreview(List<String> toBuild) {
        StringBuilder pv = new StringBuilder();
        int show = Math.min(5, toBuild.size());
        for (int i = 0; i < show; i++) {
            if (i > 0) pv.append('\n');
            pv.append("• ").append(NixStoreLogic.drvDisplayName(toBuild.get(i)));
        }
        if (toBuild.size() > show) pv.append('\n').append(I18n.t(S.store_more_items, toBuild.size() - show));
        return pv.toString();
    }
}
