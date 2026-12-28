package today.honkai.oronix.store;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.util.Log;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.platform.GuestCommandRunner;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.widget.UiKit;

/**
 * Batch "Update All (N)" workflow for {@link StoreActivity}'s Installed tab:
 * 1. Sequential cancellable dry-run preflight across candidate updates (preserving each package's
 *    sourceId & allowUnfree flag), classifying each as READY, ALREADY_CURRENT, LOCAL_BUILD (skipped), or ERROR.
 *    Channel packages name their target store path, so they are READY without a probe.
 * 2. Confirmation dialog showing update count, estimated total download size, skipped items, and an
 *    optional "Include same-version rebuilds (M)" toggle (default OFF, probed on-demand).
 * 3. Sequential cancellable --max-jobs 0 updates (never stopping on a single package failure).
 * 4. Summary dialog with succeeded/failed/skipped blocks, SIGKILL diagnostics, and "Retry failed".
 */
final class StoreBatchUpdateHelper {
    private static final String TAG = "StoreBatchUpdate";

    private static final int STATUS_READY = 0;
    private static final int STATUS_ALREADY_CURRENT = 1;
    private static final int STATUS_LOCAL_BUILD = 2;
    private static final int STATUS_ERROR = 3;

    private static final class PreflightItem {
        final NixStoreLogic.UpdateCandidate cand;
        final NixStoreLogic.SourceState effState;
        final NixStoreLogic.DryRunPlan plan;
        final int status;
        final String note;
        final long downloadBytes;

        PreflightItem(NixStoreLogic.UpdateCandidate cand, NixStoreLogic.SourceState effState,
                      NixStoreLogic.DryRunPlan plan, int status, String note, long downloadBytes) {
            this.cand = cand;
            this.effState = effState != null ? effState : cand.state;
            this.plan = plan;
            this.status = status;
            this.note = note != null ? note : "";
            this.downloadBytes = downloadBytes;
        }
    }

    private static final class FailedUpdate {
        final PreflightItem item;
        final String error;
        final ReliabilityMonitor.Incident sigkillIncident;

        FailedUpdate(PreflightItem item, String error, ReliabilityMonitor.Incident sigkillIncident) {
            this.item = item;
            this.error = (error != null && !error.isEmpty()) ? error : I18n.t(S.tapply_unknown_error);
            this.sigkillIncident = sigkillIncident;
        }
    }

    private static final class BatchSession {
        final NixStoreLogic.UpdateSummary summary;
        final boolean rebuildsOnlyMode;
        List<PreflightItem> forwardItems;
        List<PreflightItem> rebuildItems;
        boolean includeRebuilds;

        BatchSession(NixStoreLogic.UpdateSummary summary, boolean rebuildsOnlyMode) {
            this.summary = summary;
            this.rebuildsOnlyMode = rebuildsOnlyMode;
            this.includeRebuilds = rebuildsOnlyMode;
        }
    }

    private StoreBatchUpdateHelper() {}

    static void startBatchUpdate(Activity act, UiKit.Palette p, Instance inst,
                                 NixStoreLogic.UpdateSummary summary,
                                 boolean rebuildsOnlyMode, Runnable onFinished) {
        if (act == null || act.isFinishing() || act.isDestroyed() || inst == null || summary == null) {
            if (onFinished != null) onFinished.run();
            return;
        }
        List<NixStoreLogic.UpdateCandidate> initial = rebuildsOnlyMode
            ? summary.sameVersionRebuilds : summary.forwardUpgrades;
        if (initial.isEmpty()) {
            if (onFinished != null) onFinished.run();
            return;
        }
        BatchSession session = new BatchSession(summary, rebuildsOnlyMode);
        runPreflight(act, p, inst, initial, probed -> {
            if (rebuildsOnlyMode) {
                session.forwardItems = new ArrayList<>();
                session.rebuildItems = probed;
            } else {
                session.forwardItems = probed;
            }
            showConfirmDialog(act, p, inst, session, onFinished);
        }, onFinished);
    }

    /* ======================== STEP 1: SEQUENTIAL DRY-RUN PREFLIGHT ======================== */

    private static void runPreflight(Activity act, UiKit.Palette p, Instance inst,
                                     List<NixStoreLogic.UpdateCandidate> candidates,
                                     Consumer<List<PreflightItem>> onProbed,
                                     Runnable onAbort) {
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.store_batch_preflight_title),
            I18n.t(S.store_batch_preflight_checking), true, I18n.t(S.store_batch_preflight_failed),
            (cancel, progress) -> {
                FlakeAssetSync.syncRuntimeConfig(app, inst);
                Map<String, NixStoreLogic.SourceState> fetchedSources = new HashMap<>();
                Map<String, String> sourceFetchErrs = new HashMap<>();
                int total = candidates.size();
                List<PreflightItem> items = new ArrayList<>(total);

                for (int i = 0; i < total; i++) {
                    cancel.check();
                    NixStoreLogic.UpdateCandidate c = candidates.get(i);
                    int idx = i + 1;
                    int pct = Math.max(5, (i * 100) / total);
                    String title = c.pkg.displayTitle();
                    Consumer<String> onStepLine = line -> progress.onStage(
                        I18n.t(S.store_batch_preflight_step_line, idx, total, title, line), pct);
                    progress.onStage(I18n.t(S.store_batch_preflight_step, idx, total, title), pct);

                    if (c.target != null) {
                        String note = targetNote(c.target);
                        items.add(new PreflightItem(c, null, null, STATUS_READY, note, -1L));
                        continue;
                    }
                    String prevErr = sourceFetchErrs.get(c.spec.id);
                    if (prevErr != null) {
                        items.add(new PreflightItem(c, c.state, null, STATUS_ERROR, prevErr, -1L));
                        continue;
                    }
                    try {
                        NixStoreLogic.SourceState effState = fetchedSources.get(c.spec.id);
                        if (effState == null) {
                            effState = c.state;
                            if (c.spec.isFlake() && !NixStoreRepo.isSourceStorePresent(app, effState)) {
                                try {
                                    effState = NixStoreRepo.ensureFlakeSourceFetched(app, inst, c.spec, cancel, onStepLine);
                                } catch (HttpClient.CancelledException ce) {
                                    throw ce;
                                } catch (Throwable fetchErr) {
                                    String errMsg = StoreUi.errorMessage(fetchErr);
                                    sourceFetchErrs.put(c.spec.id, errMsg);
                                    items.add(new PreflightItem(c, effState, null, STATUS_ERROR, errMsg, -1L));
                                    continue;
                                }
                            }
                            fetchedSources.put(c.spec.id, effState);
                        }
                        if (!effState.rev.isEmpty() && effState.rev.equals(c.pkg.rev)) {
                            items.add(new PreflightItem(c, effState, null, STATUS_ALREADY_CURRENT,
                                I18n.t(S.store_batch_note_current), 0L));
                            continue;
                        }
                        String flakeRef = NixStoreRepo.resolveFlakeRef(app, c.spec, effState);
                        if (flakeRef.isEmpty()) {
                            items.add(new PreflightItem(c, effState, null, STATUS_ERROR,
                                I18n.t(S.repo_err_source_not_imported), -1L));
                            continue;
                        }
                        NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                            app, inst, c.spec, effState, flakeRef, c.pkg.attr, c.pkg.unfree, cancel, onStepLine);
                        items.add(classifyPreflight(c, effState, plan));
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable t) {
                        items.add(new PreflightItem(c, c.state, null, STATUS_ERROR, StoreUi.errorMessage(t), -1L));
                    }
                }
                return items;
            },
            onProbed,
            () -> {
                Toast.makeText(act, I18n.t(S.store_batch_preflight_cancelled), Toast.LENGTH_SHORT).show();
                if (onAbort != null) onAbort.run();
            },
            t -> ReliabilityUi.showOperationErrorDialog(act, p, I18n.t(S.store_batch_preflight_failed), t, onAbort));
    }

    private static PreflightItem classifyPreflight(NixStoreLogic.UpdateCandidate c,
                                                   NixStoreLogic.SourceState effState,
                                                   NixStoreLogic.DryRunPlan plan) {
        if (plan == null) {
            return new PreflightItem(c, effState, null, STATUS_ERROR, I18n.t(S.tapply_unknown_error), -1L);
        }
        if (plan.unfreeBlocked) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR, I18n.t(S.store_batch_note_unfree_blocked), -1L);
        }
        if (!plan.error.isEmpty()) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR, plan.error, -1L);
        }
        if (plan.truncated || !plan.toBuild.isEmpty()) {
            int bn = Math.max(plan.declaredBuildCount, Math.max(1, plan.toBuild.size()));
            return new PreflightItem(c, effState, plan, STATUS_LOCAL_BUILD,
                I18n.p(S.store_batch_note_local_build_one, S.store_batch_note_local_build_other, bn, bn), -1L);
        }
        if (!plan.isCacheHit()) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR, I18n.t(S.tapply_unknown_error), -1L);
        }
        if (plan.isAlreadyInStore()) {
            return c.sameVersion
                ? new PreflightItem(c, effState, plan, STATUS_ALREADY_CURRENT, I18n.t(S.store_batch_note_current), 0L)
                : new PreflightItem(c, effState, plan, STATUS_READY, I18n.t(S.store_batch_note_cached), 0L);
        }
        long dlBytes = NixStoreLogic.parseFetchDownloadBytes(plan.fetchSummary);
        int fn = plan.toFetch.size();
        String fetchText = !plan.fetchSummary.isEmpty() ? plan.fetchSummary
            : I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn);
        return new PreflightItem(c, effState, plan, STATUS_READY, fetchText, dlBytes);
    }

    /* ======================== STEP 2: CONFIRMATION DIALOG ======================== */

    private static void showConfirmDialog(Activity act, UiKit.Palette p, Instance inst,
                                          BatchSession session, Runnable onFinished) {
        LinearLayout body = StoreUi.vBox(act);
        TextView metaTv = StoreUi.bodyText(act, p, "", 13f, 2f);
        body.addView(metaTv);

        LinearLayout listCard = UiKit.groupedCard(act, p);
        listCard.setBackground(UiKit.roundRect(act, p.bg, 14f));
        body.addView(listCard, UiKit.lpMatchWrap(act, 10, 0));

        int rebuildCnt = session.summary.rebuildCount();
        CheckBox rebuildCb = (!session.rebuildsOnlyMode && rebuildCnt > 0)
            ? StoreUi.checkBox(act, p, I18n.p(S.store_batch_include_rebuilds_cb_one,
                S.store_batch_include_rebuilds_cb_other, rebuildCnt, rebuildCnt), 13f, session.includeRebuilds)
            : null;
        if (rebuildCb != null) body.addView(rebuildCb, UiKit.lpMatchWrap(act, 10, 0));

        TextView guardNote = UiKit.text(act, I18n.t(S.store_batch_guard_note), 11.5f, p.textTertiary, UiKit.SANS);
        guardNote.setPadding(UiKit.dp(act, 2), UiKit.dp(act, 8), UiKit.dp(act, 2), 0);
        body.addView(guardNote);

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, I18n.t(S.store_batch_confirm_title), body, 0.56f);
        sd.dialog.setCancelable(false);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), () -> {
            sd.dismiss();
            if (onFinished != null) onFinished.run();
        });

        LinearLayout startBtn = sd.addPrimaryAction(p, I18n.t(S.store_batch_nothing_ready), () -> {
            List<PreflightItem> toUpdate = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (PreflightItem it : activeItems(session)) {
                if (it.status == STATUS_READY) toUpdate.add(it);
                else skipped.add(it.cand.pkg.displayTitle() + " — " + it.note);
            }
            sd.dismiss();
            if (toUpdate.isEmpty()) {
                if (onFinished != null) onFinished.run();
                return;
            }
            executeBatchUpdates(act, p, inst, toUpdate, new ArrayList<>(), skipped, false, onFinished);
        });

        if (rebuildCb != null) {
            rebuildCb.setOnCheckedChangeListener((buttonView, checked) -> {
                if (checked && session.rebuildItems == null) {
                    sd.dismiss();
                    runPreflight(act, p, inst, session.summary.sameVersionRebuilds,
                        probed -> {
                            session.rebuildItems = probed;
                            session.includeRebuilds = true;
                            showConfirmDialog(act, p, inst, session, onFinished);
                        },
                        () -> {
                            session.includeRebuilds = false;
                            showConfirmDialog(act, p, inst, session, onFinished);
                        });
                    return;
                }
                session.includeRebuilds = checked;
                refreshConfirmUi(act, p, session, metaTv, listCard, startBtn);
            });
        }

        refreshConfirmUi(act, p, session, metaTv, listCard, startBtn);
        sd.show();
    }

    private static void refreshConfirmUi(Activity act, UiKit.Palette p, BatchSession session,
                                         TextView metaTv, LinearLayout listCard, LinearLayout startBtn) {
        List<PreflightItem> active = activeItems(session);
        int readyCnt = 0, currentCnt = 0, skipCnt = 0;
        long totalBytes = 0L;
        boolean hasBytes = false, allCached = true;
        for (PreflightItem it : active) {
            if (it.status == STATUS_READY) {
                readyCnt++;
                if (it.downloadBytes > 0L) {
                    totalBytes += it.downloadBytes;
                    hasBytes = true;
                    allCached = false;
                } else if (it.downloadBytes < 0L) {
                    allCached = false;
                }
            } else if (it.status == STATUS_ALREADY_CURRENT) {
                currentCnt++;
            } else {
                skipCnt++;
            }
        }

        StringBuilder meta = new StringBuilder(I18n.t(S.store_batch_meta_ready, readyCnt));
        if (readyCnt > 0) {
            if (hasBytes) meta.append(I18n.t(S.store_batch_meta_dl, NixStoreLogic.formatBinaryBytes(totalBytes)));
            else if (allCached) meta.append(I18n.t(S.store_batch_meta_dl, I18n.t(S.store_batch_meta_dl_zero)));
        }
        if (currentCnt > 0) meta.append(I18n.t(S.store_batch_meta_current, currentCnt));
        if (skipCnt > 0) meta.append(I18n.t(S.store_batch_meta_skipped, skipCnt));
        metaTv.setText(meta.toString());

        listCard.removeAllViews();
        for (int i = 0; i < active.size(); i++) {
            if (i > 0) listCard.addView(UiKit.hairline(act, p, 14));
            listCard.addView(buildPreflightRow(act, p, active.get(i)));
        }
        StoreUi.setButtonState(startBtn, readyCnt > 0
            ? I18n.t(S.store_batch_start_btn_n, readyCnt)
            : I18n.t(S.store_batch_nothing_ready), readyCnt > 0);
    }

    private static List<PreflightItem> activeItems(BatchSession session) {
        List<PreflightItem> out = new ArrayList<>();
        if (session.forwardItems != null) out.addAll(session.forwardItems);
        if (session.includeRebuilds && session.rebuildItems != null) out.addAll(session.rebuildItems);
        return out;
    }

    private static LinearLayout buildPreflightRow(Activity act, UiKit.Palette p, PreflightItem it) {
        LinearLayout row = StoreUi.vBox(act);
        row.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));

        LinearLayout head = UiKit.buttonRow(act);
        String verDelta = formatVersionDelta(it.cand);
        String title = it.cand.pkg.displayTitle() + (verDelta.isEmpty() ? "" : ("  " + verDelta));
        TextView titleTv = UiKit.text(act, title, 13f, p.textPrimary, Typeface.MONOSPACE);
        UiKit.ellipsizeSingle(titleTv);
        head.addView(titleTv, StoreUi.lpWeight1(act, 0, 0));

        String pillLbl;
        int pillBg, pillFg;
        if (it.status == STATUS_READY) {
            pillLbl = I18n.t(S.store_batch_pill_ready); pillBg = p.greenPill; pillFg = p.greenPillText;
        } else if (it.status == STATUS_ALREADY_CURRENT) {
            pillLbl = I18n.t(S.store_batch_pill_current); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
        } else {
            pillLbl = I18n.t(it.status == STATUS_LOCAL_BUILD ? S.store_batch_pill_local_build : S.store_batch_pill_error);
            pillBg = p.dangerSoft; pillFg = p.danger;
        }
        head.addView(UiKit.pill(act, pillLbl, pillBg, pillFg, 0, 20, 10.5f, 999f), UiKit.lpWrap(act, 6, 0, 0, 0));
        row.addView(head);

        String srcPrefix = it.cand.spec == null || NixStoreLogic.DEFAULT_SOURCE_ID.equals(it.cand.spec.id)
            ? "" : ("[" + it.cand.spec.id + "] ");
        int subColor = (it.status == STATUS_ERROR || it.status == STATUS_LOCAL_BUILD) ? p.danger : p.textSecondary;
        TextView subTv = UiKit.text(act, srcPrefix + it.note, 12f, subColor, UiKit.SANS);
        subTv.setPadding(0, UiKit.dp(act, 3), 0, 0);
        row.addView(subTv);
        return row;
    }

    private static String formatVersionDelta(NixStoreLogic.UpdateCandidate c) {
        if (c.sameVersion) return c.row.version;
        if (!c.pkg.version.isEmpty() && !c.row.version.isEmpty()) return c.pkg.version + " → " + c.row.version;
        return !c.row.version.isEmpty() ? ("→ " + c.row.version) : "";
    }

    /* ======================== STEP 3: SEQUENTIAL --MAX-JOBS 0 UPDATES ======================== */

    private static void executeBatchUpdates(Activity act, UiKit.Palette p, Instance inst,
                                            List<PreflightItem> queue, List<String> prevSucceeded,
                                            List<String> skipped, boolean reprobeBeforeInstall,
                                            Runnable onFinished) {
        Context app = act.getApplicationContext();
        int qSize = queue.size();
        List<String> succeeded = new ArrayList<>(prevSucceeded);
        List<FailedUpdate> failed = new ArrayList<>();
        List<NixStoreLogic.InstalledPkg> installed = new ArrayList<>();
        List<String> olderGlibc = new ArrayList<>();

        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.store_batch_running_title),
            I18n.p(S.store_batch_running_prep_one, S.store_batch_running_prep_other, qSize, qSize),
            true, I18n.t(S.store_batch_running_title),
            (cancel, progress) -> {
                boolean cancelled = false;
                if (reprobeBeforeInstall) FlakeAssetSync.syncRuntimeConfig(app, inst);

                for (int i = 0; i < qSize; i++) {
                    if (cancel.isCancelled()) {
                        cancelled = true;
                        markRemainingCancelled(queue, i, failed);
                        break;
                    }
                    PreflightItem it = queue.get(i);
                    int idx = i + 1;
                    int basePct = Math.max(5, (i * 100) / qSize);
                    String title = it.cand.pkg.displayTitle();
                    Consumer<String> onStepLine = line -> progress.onStage(
                        I18n.t(S.store_batch_running_step_line, idx, qSize, title, line), basePct);
                    progress.onStage(I18n.t(reprobeBeforeInstall
                        ? S.store_batch_preflight_step : S.store_batch_running_step, idx, qSize, title), basePct);

                    try {
                        if (it.cand.target != null && it.cand.target.replacesInstall()) {
                            installed.addAll(NixStoreRepo.replaceInstall(app, inst, it.cand.pkg, it.cand.target, cancel, onStepLine));
                            succeeded.add(title + " (" + targetNote(it.cand.target) + ")");
                            continue;
                        }
                        if (it.cand.target != null) {
                            installed.add(NixStoreRepo.installStorePath(app, inst, it.cand.target.packages.get(0), null,
                                cancel, onStepLine));
                            String verDelta = formatVersionDelta(it.cand);
                            succeeded.add(verDelta.isEmpty() ? title : (title + " (" + verDelta + ")"));
                            continue;
                        }
                        NixStoreLogic.SourceState effState = it.effState;
                        NixStoreLogic.DryRunPlan effPlan = it.plan;
                        String flakeRef = NixStoreRepo.resolveFlakeRef(app, it.cand.spec, effState);
                        if (flakeRef.isEmpty()) {
                            failed.add(new FailedUpdate(it, I18n.t(S.repo_err_source_not_imported), null));
                            continue;
                        }
                        if (reprobeBeforeInstall) {
                            effPlan = NixStoreRepo.probePackage(app, inst, it.cand.spec, effState, flakeRef,
                                it.cand.pkg.attr, it.cand.pkg.unfree, cancel, onStepLine);
                            PreflightItem re = classifyPreflight(it.cand, effState, effPlan);
                            if (re.status == STATUS_ALREADY_CURRENT) {
                                skipped.add(title + " — " + re.note);
                                continue;
                            }
                            if (re.status != STATUS_READY) {
                                failed.add(new FailedUpdate(it, re.note, null));
                                continue;
                            }
                            progress.onStage(I18n.t(S.store_batch_running_step, idx, qSize, title), basePct);
                        }

                        boolean allowFallback = effPlan != null && !effPlan.skippedCaches.isEmpty();
                        installed.add(NixStoreRepo.installPackage(
                            app, inst, it.cand.spec, effState, flakeRef,
                            it.cand.pkg.attr, it.cand.row.version,
                            false /* strictly enforce --max-jobs 0 */,
                            it.cand.pkg.unfree, allowFallback, null, cancel, onStepLine));
                        String verDelta = formatVersionDelta(it.cand);
                        succeeded.add(verDelta.isEmpty() ? title : (title + " (" + verDelta + ")"));
                    } catch (HttpClient.CancelledException ce) {
                        cancelled = true;
                        markRemainingCancelled(queue, i, failed);
                        break;
                    } catch (Throwable t) {
                        GuestCommandRunner.GuestCommandException gce = ReliabilityUi.findGuestCommandException(t);
                        ReliabilityMonitor.Incident sigInc = (gce != null && gce.exitCode == 137)
                            ? (gce.incident != null ? gce.incident : ReliabilityMonitor.findRecentIncident(inst.id, 30_000L))
                            : null;
                        failed.add(new FailedUpdate(it, StoreUi.errorMessage(t), sigInc));
                    }
                }
                AppCatalog.invalidate(inst.id);
                FlakeAssetSync.syncRuntimeConfig(app, inst);
                if (!cancelled) {
                    try {
                        olderGlibc.addAll(NixStoreRepo.olderGlibcThanDriver(app, inst, installed, cancel));
                    } catch (IOException e) {
                        Log.w(TAG, "glibc check failed: " + e.getMessage());
                    }
                }
                return cancelled;
            },
            wasCancelled -> showSummaryDialog(act, p, inst, succeeded, skipped, failed, olderGlibc,
                Boolean.TRUE.equals(wasCancelled), onFinished),
            onFinished,
            t -> ReliabilityUi.showOperationErrorDialog(act, p, I18n.t(S.store_batch_running_title), t, onFinished));
    }

    private static String targetNote(ChannelLogic.Target target) {
        switch (target.kind) {
            case SPLIT: return I18n.t(S.store_split_into, target.packages.size());
            case MOVE: return I18n.t(S.store_move_title);
            default: return I18n.t(S.store_channel_source);
        }
    }

    private static void markRemainingCancelled(List<PreflightItem> queue, int fromIdx, List<FailedUpdate> failed) {
        String reason = I18n.t(S.tapply_cancelled_reason);
        for (int j = fromIdx; j < queue.size(); j++) {
            failed.add(new FailedUpdate(queue.get(j), reason, null));
        }
    }

    /* ======================== STEP 4: SUMMARY & RETRY FAILED ======================== */

    private static void showSummaryDialog(Activity act, UiKit.Palette p, Instance inst,
                                          List<String> succeeded, List<String> skipped,
                                          List<FailedUpdate> failed, List<String> olderGlibc, boolean cancelled,
                                          Runnable onFinished) {
        LinearLayout body = StoreUi.vBox(act);
        String header = I18n.t(cancelled ? S.store_batch_summary_cancelled
                : (failed.isEmpty() ? S.store_batch_summary_done : S.store_batch_summary_partial))
            + "\n" + I18n.t(S.store_batch_summary_ok, succeeded.size())
            + (skipped.isEmpty() ? "" : I18n.t(S.store_batch_summary_skipped, skipped.size()))
            + (failed.isEmpty() ? "" : I18n.t(S.store_batch_summary_failed, failed.size()));
        body.addView(StoreUi.bodyText(act, p, header, 13.5f, 2f));

        if (!succeeded.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_updated, succeeded.size()), succeeded, p.greenPillText);
        }
        if (!failed.isEmpty()) {
            List<String> flines = new ArrayList<>(failed.size());
            for (FailedUpdate f : failed) flines.add(f.item.cand.pkg.displayTitle() + " — " + f.error);
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_failed, failed.size()), flines, p.danger);
        }
        if (!olderGlibc.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.store_glibc_older_block, olderGlibc.size()), olderGlibc, p.amberText);
        }
        if (!skipped.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_skipped, skipped.size()), skipped, p.textSecondary);
        }

        UiKit.StyledDialog sd = StoreUi.scrollDialog(act, p, I18n.t(S.store_batch_summary_title), body, 0.55f);
        sd.dialog.setCancelable(false);

        ReliabilityMonitor.Incident firstSigkill = null;
        for (FailedUpdate f : failed) {
            if (f.sigkillIncident != null) { firstSigkill = f.sigkillIncident; break; }
        }
        if (firstSigkill != null) {
            final ReliabilityMonitor.Incident incRef = firstSigkill;
            sd.addDangerAction(p, I18n.t(S.rel_btn_diagnose_fix), () -> ReliabilityUi.showSigkillDialog(act, p, incRef));
        }
        if (!failed.isEmpty()) {
            sd.addAction(I18n.t(S.store_batch_retry_failed), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
                sd.dismiss();
                List<PreflightItem> retryQueue = new ArrayList<>(failed.size());
                for (FailedUpdate f : failed) retryQueue.add(f.item);
                executeBatchUpdates(act, p, inst, retryQueue, succeeded, skipped, true, onFinished);
            });
        }
        sd.addPrimaryAction(p, I18n.t(S.store_batch_done_btn), () -> {
            sd.dismiss();
            if (onFinished != null) onFinished.run();
        });
        sd.show();
    }

    private static void addSummaryBlock(Activity act, UiKit.Palette p, LinearLayout parent,
                                        String title, List<String> lines, int textColor) {
        TextView hdr = UiKit.text(act, title, 12.5f, p.textPrimary, UiKit.SANS_BOLD);
        hdr.setPadding(0, UiKit.dp(act, 12), 0, UiKit.dp(act, 4));
        parent.addView(hdr);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append("• ").append(lines.get(i));
        }
        parent.addView(StoreUi.monoBox(act, p, sb.toString(), 12f, textColor), UiKit.lpMatchWrap(act, 0, 0));
    }
}
