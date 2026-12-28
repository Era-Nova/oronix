package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.MirrorCatalogLogic;
import today.honkai.oronix.core.MirrorCatalogStore;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.DistroPrefs;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.store.SourcesActivity;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.UiKit;

/** Dedicated page for catalog quick profiles, primary mirrors, extra binary caches, and HTTP headers. */
public final class MirrorsActivity extends OronixActivity {
    private final Runnable catalogListener = () -> {
        if (isAlive()) renderPage();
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
        initSubPage(I18n.t(S.mirror_title), null, false);

        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.mirror_add_custom));
        add.setOnClickListener(v -> showMirrorDialog(null));
        page.rightActions.addView(add);

        renderPage();
    }

    @Override
    protected void onOronixResume() {
        MirrorCatalogStore.addListener(catalogListener);
        if (!MirrorCatalogStore.isLoaded()) MirrorCatalogStore.warmAsync(this);
        renderPage();
    }

    @Override
    protected void onOronixPause() {
        MirrorCatalogStore.removeListener(catalogListener);
    }

    @Override
    protected void onDestroy() {
        MirrorCatalogStore.removeListener(catalogListener);
        super.onDestroy();
    }

    @Override
    protected void onRenderPage(FormBuilder form) {
        MirrorCatalogLogic.MirrorCatalog cat = MirrorCatalogStore.activeCatalog(this);
        MirrorLogic.MirrorSpec active = PrefsStore.activeMirror(this);
        String ghMode = PrefsStore.getGithubMirrorMode(this);
        List<MirrorLogic.MirrorSpec> custom = PrefsStore.getCustomMirrors(this);
        List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);

        String customUa = PrefsStore.getCustomUserAgent(this);
        String uaSub = customUa.isEmpty()
            ? I18n.t(S.mirror_ua_default, PrefsStore.defaultUserAgent())
            : I18n.t(S.mirror_ua_custom, customUa);

        String proxy = PrefsStore.getProxy(this);
        String netSub = I18n.t(S.main_set_network_sub,
            proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
            PrefsStore.githubMirrorSummaryLabel(this, proxy));
        String sourcesSub = I18n.t(S.mirror_related_sources_sub,
            NixStoreRepo.allSources(this).size(),
            TemplateStore.listCustomSources(this).size());

        form.section(I18n.t(S.mirror_catalog_sec), 4, card -> {
                LinearLayout refreshBtn = UiKit.compactTonalButton(this, I18n.t(S.common_refresh), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                refreshBtn.setOnClickListener(v -> refreshCatalogNow());
                String catSub = (cat.description.isEmpty() ? "" : (cat.description + " \u00b7 ")) + "#" + cat.catalogSeq;
                card.row(cat.name, catSub, refreshBtn, this::refreshCatalogNow);
                for (MirrorCatalogLogic.ProfileSpec prof : cat.profiles) {
                    boolean sel = prof.defaultMirrorId.equals(active.id)
                        && prof.githubMirrorMode.equals(ghMode);
                    card.option(prof.name, prof.description, sel, () -> applyQuickProfile(prof));
                }
            })
            .section(I18n.t(S.mirror_sec_builtin), card -> {
                for (MirrorLogic.MirrorSpec m : MirrorLogic.builtinMirrors()) {
                    addMirrorRow(card, m, active.id);
                }
            })
            .section(I18n.t(S.mirror_sec_custom), card -> {
                for (MirrorLogic.MirrorSpec m : custom) {
                    addMirrorRow(card, m, active.id);
                }
                card.nav(I18n.t(S.mirror_add_custom), null, () -> showMirrorDialog(null));
            })
            .section(I18n.t(S.mirror_sec_extra_caches), card -> {
                for (MirrorLogic.ExtraCacheSpec c : extras) {
                    addExtraCacheRow(card, c);
                }
                card.nav(I18n.t(S.mirror_add_extra_cache), null, () -> showExtraCacheDialog(null));
            })
            .section(I18n.t(S.mirror_sec_sync_headers), card -> card
                .toggle(I18n.t(S.mirror_sync_on_start), null,
                    PrefsStore.isSyncMirrorsEnabled(this), on -> {
                        PrefsStore.setSyncMirrorsEnabled(this, on);
                        if (on) syncAllAsync();
                    })
                .nav("User-Agent", uaSub, this::showUserAgentDialog))
            .section(I18n.t(S.mirror_sec_related), card -> card
                .nav(I18n.t(S.source_proxy_github_title), netSub,
                    () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK)))
                .nav(I18n.t(S.source_title), sourcesSub,
                    () -> startActivity(new Intent(this, SourcesActivity.class))));
    }

    private void applyQuickProfile(MirrorCatalogLogic.ProfileSpec prof) {
        MirrorCatalogStore.applyProfile(this, prof);
        renderPage();
        if (PrefsStore.isSyncMirrorsEnabled(this)) syncAllAsync();
        Toast.makeText(this, I18n.t(S.mirror_profile_applied, prof.name), Toast.LENGTH_SHORT).show();
    }

    private void refreshCatalogNow() {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.mirror_catalog_sec),
            I18n.t(S.setsec_comp_check_stage_mirrors),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> MirrorCatalogStore.refreshOfficialCatalog(app, cancel),
            res -> {
                if (!isAlive() || res == null) return;
                if (res.status == MirrorCatalogStore.RefreshStatus.UPDATED) {
                    Toast.makeText(this, I18n.t(S.mirror_catalog_updated, res.catalog.catalogSeq),
                        Toast.LENGTH_SHORT).show();
                    renderPage();
                } else if (res.status == MirrorCatalogStore.RefreshStatus.NOT_MODIFIED
                        || res.status == MirrorCatalogStore.RefreshStatus.UNCONFIGURED_KEYS) {
                    Toast.makeText(this, I18n.t(S.mirror_catalog_up_to_date), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, res.error.isEmpty() ? I18n.t(S.setsec_op_failed) : res.error,
                        Toast.LENGTH_LONG).show();
                }
            },
            null, null);
    }

    private void addMirrorRow(FormBuilder.CardBuilder card, MirrorLogic.MirrorSpec m, String activeId) {
        boolean sel = m.id.equals(activeId);
        View trailing = m.builtin
            ? (!m.healthy ? UiKit.pill(this, I18n.t(S.mirror_unhealthy_badge), p.amberSoft, p.amberText, 0, 22, 11f, 999f) : null)
            : makeDotsButton(v -> showCustomMenu(v, m));
        card.option(MirrorLogic.displayName(m), MirrorLogic.subtitle(m), sel, trailing, () -> selectMirror(m));
    }

    private ImageView makeDotsButton(View.OnClickListener onClick) {
        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(onClick);
        return dots;
    }

    private void selectMirror(MirrorLogic.MirrorSpec m) {
        PrefsStore.setMirror(this, m.id);
        renderPage();
        String label = MirrorLogic.displayName(m);
        if (PrefsStore.isSyncMirrorsEnabled(this)) {
            syncAllAsync();
            Toast.makeText(this, I18n.t(S.mirror_switched_synced, label), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, I18n.t(S.mirror_switched_only_new, label), Toast.LENGTH_SHORT).show();
        }
    }

    private void showCustomMenu(View anchor, MirrorLogic.MirrorSpec m) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                showMirrorDialog(m);
            } else if (item.getItemId() == 2) {
                List<MirrorLogic.MirrorSpec> list = PrefsStore.getCustomMirrors(this);
                list.removeIf(x -> x.id.equals(m.id));
                PrefsStore.saveCustomMirrors(this, list);
                boolean instChanged = false;
                for (Instance inst : InstanceStore.list(this)) {
                    if (m.id.equals(inst.mirrorId)) { inst.mirrorId = null; instChanged = true; }
                }
                if (instChanged) InstanceStore.save(this);
                if (m.id.equals(PrefsStore.getMirror(this))) {
                    PrefsStore.setMirror(this, PrefsStore.defaultMirrorId(this));
                    if (PrefsStore.isSyncMirrorsEnabled(this)) syncAllAsync();
                } else if (instChanged) {
                    syncAllAsync();
                }
                renderPage();
            }
            return true;
        });
        pm.show();
    }

    private void showMirrorDialog(MirrorLogic.MirrorSpec editing) {
        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.mirror_field_name),
            I18n.t(S.mirror_field_name_hint), editing != null ? editing.name : "", false);
        UiKit.InputField baseField = UiKit.inputField(this, p, I18n.t(S.mirror_field_base),
            "https://mirrors.example.com", editing != null ? editing.baseUrl : "", false);
        baseField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        UiKit.InputField nixField = UiKit.inputField(this, p, I18n.t(S.mirror_field_nix),
            "https://.../nix-channels/store", editing != null ? editing.nix : "", false);
        nixField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        UiKit.StyledDialog sd = UiKit.detailDialog(this, p,
            I18n.t(editing != null ? S.mirror_edit_title : S.mirror_add_custom), 0.65f)
            .addBodyView(nameField.root, 0, 0)
            .addBodyView(baseField.root, 10, 0)
            .addBodyView(nixField.root, 10, 0);
        sd.addCancelAction(p);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError(I18n.t(S.mirror_err_name_empty));
                return;
            }
            UiKit.InputField[] urlFields = { baseField, nixField };
            String[] norms = new String[urlFields.length];
            for (int i = 0; i < urlFields.length; i++) {
                String t = urlFields[i].getTrimmed();
                if (t.isEmpty()) { norms[i] = ""; continue; }
                norms[i] = MirrorLogic.normalizeUrl(t);
                if (norms[i].isEmpty()) {
                    urlFields[i].setError(I18n.t(S.mirror_err_url_invalid, t));
                    return;
                }
            }
            List<MirrorLogic.MirrorSpec> list = PrefsStore.getCustomMirrors(this);
            String id = editing != null ? editing.id : uniqueCustomId(list, name);
            String alpine = editing != null ? editing.alpine : "";
            MirrorLogic.MirrorSpec spec = new MirrorLogic.MirrorSpec(id, name, norms[0], alpine, norms[1], false);
            if (!spec.hasAnyUrl()) {
                baseField.setError(I18n.t(S.mirror_err_need_url));
                return;
            }
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            PrefsStore.saveCustomMirrors(this, list);
            if (editing == null || editing.id.equals(PrefsStore.getMirror(this))) {
                PrefsStore.setMirror(this, spec.id);
                if (PrefsStore.isSyncMirrorsEnabled(this)) syncAllAsync();
            }
            sd.dismiss();
            renderPage();
        });
        sd.show();
    }

    private void addExtraCacheRow(FormBuilder.CardBuilder card, MirrorLogic.ExtraCacheSpec c) {
        LinearLayout trailing = new LinearLayout(this);
        trailing.setOrientation(LinearLayout.HORIZONTAL);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        Switch sw = new Switch(this);
        sw.setChecked(c.enabled);
        sw.setOnCheckedChangeListener((b, on) -> {
            List<MirrorLogic.ExtraCacheSpec> list = PrefsStore.getExtraCaches(this);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(c.id)) {
                    MirrorLogic.ExtraCacheSpec o = list.get(i);
                    list.set(i, new MirrorLogic.ExtraCacheSpec(o.id, o.name, o.url, o.publicKey, o.priority, on, o.builtin));
                    break;
                }
            }
            PrefsStore.saveExtraCaches(this, list);
            syncCachesWithNotice(this, null);
        });
        trailing.addView(sw);
        if (!c.builtin) {
            trailing.addView(makeDotsButton(v -> showExtraCacheMenu(v, c)), UiKit.lpWrap(this, 4, 0, 0, 0));
        }

        String keyShort = c.publicKey.length() > 30 ? (c.publicKey.substring(0, 30) + "…") : c.publicKey;
        String sub = (c.builtin ? I18n.t(S.mirror_builtin_prefix) : "") + c.effectiveUrl()
            + (keyShort.isEmpty() ? "" : ("\n" + keyShort));
        card.row(c.displayName(), sub, trailing,
            c.builtin ? sw::toggle : () -> showExtraCacheDialog(c));
    }

    private void showExtraCacheMenu(View anchor, MirrorLogic.ExtraCacheSpec c) {
        if (c.builtin) return;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                showExtraCacheDialog(c);
            } else if (item.getItemId() == 2) {
                List<MirrorLogic.ExtraCacheSpec> list = PrefsStore.getExtraCaches(this);
                list.removeIf(x -> x.id.equals(c.id));
                PrefsStore.saveExtraCaches(this, list);
                StorePrefs.clearSourceCacheRefs(this, c.id);
                syncCachesWithNotice(this, I18n.t(S.mirror_extra_deleted));
                renderPage();
            }
            return true;
        });
        pm.show();
    }

    private void showExtraCacheDialog(MirrorLogic.ExtraCacheSpec editing) {
        showExtraCacheDialog(this, p, editing, null, spec -> renderPage());
    }

    public static void showExtraCacheDialog(Activity act, UiKit.Palette p, MirrorLogic.ExtraCacheSpec editing,
                                     String extraNote, Consumer<MirrorLogic.ExtraCacheSpec> onSaved) {
        UiKit.InputField nameField = UiKit.inputField(act, p, I18n.t(S.mirror_extra_field_name),
            I18n.t(S.mirror_extra_field_name_hint), editing != null ? editing.name : "", false);
        UiKit.InputField urlField = UiKit.inputField(act, p, I18n.t(S.mirror_extra_field_url),
            "https://xxx.cachix.org", editing != null ? editing.url : "", false);
        urlField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        UiKit.InputField keyField = UiKit.inputField(act, p, I18n.t(S.mirror_extra_field_key),
            "name-1:base64...", editing != null ? editing.publicKey : "", false);
        keyField.setMonospace();
        UiKit.InputField prioField = UiKit.inputField(act, p, I18n.t(S.mirror_extra_field_prio),
            I18n.t(S.mirror_extra_field_prio_hint),
            editing != null && editing.priority > 0 ? String.valueOf(editing.priority) : "", false);
        prioField.edit.setInputType(InputType.TYPE_CLASS_NUMBER);

        UiKit.StyledDialog sd = UiKit.detailDialog(act, p,
            I18n.t(editing != null ? S.mirror_extra_edit_title : S.mirror_add_extra_cache), 0.65f)
            .addInfoText(p, extraNote)
            .addBodyView(nameField.root, 0, 0)
            .addBodyView(urlField.root, 10, 0)
            .addBodyView(keyField.root, 10, 0)
            .addBodyView(prioField.root, 10, 0);
        sd.addCancelAction(p);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String url = MirrorLogic.normalizeUrl(urlField.getText());
            if (url.isEmpty()) {
                urlField.setError(I18n.t(S.mirror_extra_err_url));
                return;
            }
            String key = keyField.getTrimmed();
            if (!MirrorLogic.isValidPublicKey(key)) {
                keyField.setError(I18n.t(S.mirror_extra_err_key));
                return;
            }
            int prio = 0;
            String pRaw = prioField.getTrimmed();
            if (!pRaw.isEmpty()) {
                try { prio = Integer.parseInt(pRaw); } catch (NumberFormatException ignored) {}
                if (prio < 1 || prio > 1000) {
                    prioField.setError(I18n.t(S.mirror_extra_err_prio));
                    return;
                }
            }
            List<MirrorLogic.ExtraCacheSpec> list = PrefsStore.getExtraCaches(act);
            String excludeId = editing != null ? editing.id : null;
            if (MirrorLogic.findExtraCacheByUrl(list, url, excludeId) != null) {
                urlField.setError(I18n.t(S.mirror_extra_err_dup));
                return;
            }
            String name = nameField.getTrimmed();
            String id = editing != null ? editing.id : ("cache-" + System.currentTimeMillis());
            boolean enabled = editing == null || editing.enabled;
            MirrorLogic.ExtraCacheSpec spec = new MirrorLogic.ExtraCacheSpec(id, name, url, key, prio, enabled);
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            PrefsStore.saveExtraCaches(act, list);
            syncCachesWithNotice(act, I18n.t(S.mirror_saved_label));
            sd.dismiss();
            if (onSaved != null) onSaved.accept(spec);
        });
        sd.show();
    }

    private void showUserAgentDialog() {
        UiKit.InputField uaField = UiKit.inputField(this, p, null,
            I18n.t(S.mirror_ua_hint, PrefsStore.defaultUserAgent()), PrefsStore.getCustomUserAgent(this), true);
        uaField.edit.setMinLines(2);
        uaField.edit.setMaxLines(4);
        TextView def = UiKit.text(this, I18n.t(S.mirror_ua_current_default, PrefsStore.defaultUserAgent()),
            11.5f, p.textTertiary, UiKit.SANS);
        def.setPadding(dp(2), dp(8), dp(2), 0);

        UiKit.StyledDialog sd = UiKit.detailDialog(this, p, I18n.t(S.mirror_ua_dialog_title), 0f)
            .addBodyView(uaField.root, 0, 0)
            .addBodyView(def, 0, 0);
        sd.addCancelAction(p);
        sd.addSecondaryAction(p, I18n.t(S.common_reset_default), () -> {
            PrefsStore.setCustomUserAgent(this, "");
            sd.dismiss();
            renderPage();
        });
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            PrefsStore.setCustomUserAgent(this, uaField.getText());
            sd.dismiss();
            renderPage();
        });
        sd.show();
    }

    private static String uniqueCustomId(List<MirrorLogic.MirrorSpec> list, String name) {
        String base = "custom-" + InstanceStore.sanitizeId(name);
        if ("custom-".equals(base)) base = "custom-" + (System.currentTimeMillis() % 100000);
        String cand = base;
        int n = 2;
        while (MirrorLogic.isBuiltinId(cand) || containsId(list, cand)) {
            cand = base + "-" + (n++);
        }
        return cand;
    }

    private static boolean containsId(List<MirrorLogic.MirrorSpec> list, String id) {
        for (MirrorLogic.MirrorSpec m : list) if (m.id.equals(id)) return true;
        return false;
    }

    public static void syncCachesWithNotice(Context ctx, String actionLabel) {
        Context app = ctx.getApplicationContext();
        String prefix = (actionLabel != null && !actionLabel.isEmpty()) ? actionLabel : I18n.t(S.mirror_updated_label);
        if (!PrefsStore.isSyncMirrorsEnabled(app)) {
            if (actionLabel != null) {
                Toast.makeText(ctx, I18n.t(S.mirror_sync_disabled_notice, prefix), Toast.LENGTH_LONG).show();
            }
            return;
        }
        AsyncActionRunner.runBackground(() -> FlakeAssetSync.syncAllInstalled(app));
        int manual = DistroPrefs.countManualMirrorInstances(app);
        if (manual > 0) {
            Toast.makeText(ctx, I18n.p(S.mirror_sync_manual_one, S.mirror_sync_manual_other, manual, prefix, manual), Toast.LENGTH_LONG).show();
        } else if (actionLabel != null) {
            Toast.makeText(ctx, I18n.t(S.mirror_sync_done_notice, prefix), Toast.LENGTH_SHORT).show();
        }
    }

    private void syncAllAsync() {
        Context app = getApplicationContext();
        AsyncActionRunner.runBackground(() -> FlakeAssetSync.syncAllInstalled(app));
    }
}
