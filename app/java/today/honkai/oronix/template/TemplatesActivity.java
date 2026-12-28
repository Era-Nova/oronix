package today.honkai.oronix.template;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.store.SourcesActivity;
import today.honkai.oronix.ui.CreateInstanceActivity;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.widget.UiKit;

/**
 * Browser of the official templates and of the templates flake sources export, keeping third-party
 * templates apart from official ones. Flake sources are managed in {@link SourcesActivity}.
 */
public final class TemplatesActivity extends OronixActivity {
    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.tpl_title), I18n.t(S.tpl_subtitle_official), true);

        ImageView sourcesBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.tpl_src_manage_cd));
        sourcesBtn.setOnClickListener(v -> startActivity(new Intent(this, SourcesActivity.class)));
        page.rightActions.addView(sourcesBtn);

        renderPage();
    }

    @Override
    protected void onOronixResume() {
        renderPage();
    }

    @Override
    protected void onRenderPage(FormBuilder fb) {
        List<TemplateLogic.TemplateSpec> official = new ArrayList<>(TemplateStore.listOfficialPresets(this));
        official.add(BuiltinTemplates.buildMinimal());
        FormBuilder.CardBuilder offCard = fb.addSectionCard(I18n.t(S.tpl_sec_official_n, official.size()));
        for (TemplateLogic.TemplateSpec spec : official) {
            offCard.custom(buildPresetRow(spec));
        }

        for (NixStoreLogic.SourceSpec src : NixStoreRepo.allSources(this)) {
            List<TemplateLogic.TemplateSpec> srcPresets = TemplateStore.listFlakePresets(this, src);
            if (srcPresets.isEmpty()) continue;
            FormBuilder.CardBuilder card = fb.addSectionCard(I18n.t(S.tpl_sec_custom_n, src.name, srcPresets.size()));
            for (TemplateLogic.TemplateSpec spec : srcPresets) {
                card.custom(buildPresetRow(spec));
            }
        }
    }

    private View buildPresetRow(TemplateLogic.TemplateSpec spec) {
        StringBuilder sub = new StringBuilder();
        sub.append(TemplateLogic.formatPackageSummary(spec));
        if (!spec.description.isEmpty()) sub.append('\n').append(spec.description);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(18), dp(12), dp(16), dp(12));
        row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> showPresetDetail(spec));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, spec.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginEnd(dp(8));
        titleRow.addView(titleTv, titleLp);

        if (!spec.official) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_third_party),
                p.amberSoft, p.amberText, 0, 20, 10.5f, 999f));
        } else {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official),
                p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        }
        texts.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, sub.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(3), 0, 0);
        texts.addView(subTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(12));
        row.addView(texts, tlp);
        row.addView(UiKit.chevron(this, p));
        return row;
    }

    /* ======================== DETAIL & ACTIONS ======================== */

    private void showPresetDetail(TemplateLogic.TemplateSpec spec) {
        UiKit.StyledDialog sd = UiKit.detailDialog(this, p, spec.name, 0.64f);
        LinearLayout body = sd.body();

        LinearLayout metaRow = UiKit.buttonRow(this);
        if (spec.official) {
            metaRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        } else {
            String srcName = (spec.sourceName != null && !spec.sourceName.isEmpty()) ? spec.sourceName : spec.sourceId;
            metaRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_third_party_source, srcName),
                p.amberSoft, p.amberText, 0, 22, 11f, 999f));
        }
        int pkgN = spec.packages.size();
        metaRow.addView(UiKit.pill(this, I18n.p(S.tpl_pkg_count_one, S.tpl_pkg_count_other, pkgN, pkgN),
            p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f), UiKit.lpWrap(this, 6, 0, 0, 0));
        body.addView(metaRow);

        if (!spec.description.isEmpty()) {
            TextView desc = UiKit.text(this, spec.description, 13.5f, p.textSecondary, UiKit.SANS);
            desc.setPadding(dp(2), dp(10), dp(2), 0);
            body.addView(desc);
        }

        if (!spec.official) {
            TemplateRiskLogic.PresetRiskSummary risk = TemplateRiskLogic.inspectRisks(spec);
            String warnText = risk.hasSensitiveItems()
                ? I18n.t(S.tpl_detail_tp_sensitive_warn, formatRiskFlags(risk))
                : I18n.t(S.tpl_detail_tp_warn);
            TextView warnTv = UiKit.text(this, warnText, 12f, p.amberText, UiKit.SANS_MED);
            warnTv.setLineSpacing(dp(2), 1f);
            warnTv.setBackground(UiKit.roundRect(this, p.amberSoft, 10f));
            warnTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(warnTv, UiKit.lpMatchWrap(this, 10, 0));
        }

        /* Packages */
        addDetailBlock(body, I18n.t(S.tpl_sec_pkg_list), 12,
            pkgN == 0 ? I18n.t(S.tpl_no_extra_pkgs) : formatPackageList(spec),
            pkgN == 0 ? p.textTertiary : p.textPrimary,
            pkgN > 0);

        /* Portable settings */
        String settingsDesc = describeAllSettings(spec);
        if (!settingsDesc.isEmpty()) {
            addDetailBlock(body, I18n.t(S.tpl_sec_settings_overrides), 10, settingsDesc, p.textSecondary, false);
        }

        /* Explicit env vars & args preview for third-party presets */
        if (!spec.official) {
            TemplateRiskLogic.PresetRiskSummary risk = TemplateRiskLogic.inspectRisks(spec);
            if (risk.hasExtraEnvOrArgs()) {
                StringBuilder ea = new StringBuilder();
                for (String line : risk.extraEnvLines) {
                    if (ea.length() > 0) ea.append('\n');
                    ea.append("env: ").append(line);
                }
                for (String entry : risk.extraArgsEntries) {
                    if (ea.length() > 0) ea.append('\n');
                    ea.append("args: ").append(entry);
                }
                addDetailBlock(body, I18n.t(S.tapply_tp_sec_env_args), 10, ea.toString(), p.textSecondary, true);
            }
        }

        /* Custom app launchers */
        if (!spec.customApps.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spec.customApps.size(); i++) {
                TemplateLogic.TemplateCustomApp ca = spec.customApps.get(i);
                if (i > 0) sb.append('\n');
                sb.append("• ").append(ca.name).append("  (").append(ca.exec).append(')');
            }
            addDetailBlock(body, I18n.t(S.tpl_sec_custom_apps), 10, sb.toString(), p.textSecondary, true);
        }

        /* Actions */
        FormBuilder.CardBuilder actCard = sd.addActionCard(p, 14);
        actCard.nav(I18n.t(S.tpl_btn_create_instance), null,
            () -> startActivity(CreateInstanceActivity.intentWithPreset(this, spec.id)));

        List<Instance> nixInstances = listNixInstances();
        if (spec.hasAnythingToApply() && !nixInstances.isEmpty()) {
            actCard.nav(I18n.t(S.tpl_act_apply), I18n.t(S.tpl_act_apply_sub),
                () -> pickInstanceAndApply(spec, nixInstances));
        }

        sd.addCloseAction(p);
        sd.show();
    }

    private String formatRiskFlags(TemplateRiskLogic.PresetRiskSummary risk) {
        List<String> flags = new ArrayList<>();
        if (risk.hasCustomApps()) flags.add(I18n.t(S.tpl_risk_flag_custom_apps));
        if (risk.hasExtraEnvOrArgs()) flags.add(I18n.t(S.tpl_risk_flag_env_args));
        if (risk.hasUnfreePackages()) flags.add(I18n.t(S.tpl_risk_flag_unfree));
        if (risk.hasCustomSourcePackages()) flags.add(I18n.t(S.tpl_risk_flag_custom_sources));
        if (risk.hasStrippedDangerousEnvKeys()) flags.add(I18n.t(S.tpl_risk_flag_blocked_env));
        return String.join(" · ", flags);
    }

    private void addDetailBlock(LinearLayout parent, String header, int topMarginDp,
                                String content, int textColor, boolean monospace) {
        TextView hdr = UiKit.text(this, header, 12.5f, p.textSecondary, UiKit.SANS_MED);
        hdr.setPadding(dp(2), dp(topMarginDp), dp(2), dp(6));
        parent.addView(hdr);
        TextView tv = UiKit.text(this, content, monospace ? 12f : 12.5f, textColor,
            monospace ? Typeface.MONOSPACE : UiKit.SANS);
        tv.setBackground(UiKit.roundRect(this, p.bg, 10f));
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        parent.addView(tv, UiKit.lpMatchWrap(this, 0, 0));
    }

    private static String formatPackageList(TemplateLogic.TemplateSpec spec) {
        StringBuilder sb = new StringBuilder();
        for (TemplateLogic.TemplatePkg pkg : spec.packages) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("• ");
            if (!pkg.isChannel()) sb.append(pkg.sourceId).append('#');
            sb.append(pkg.attr);
            if (pkg.allowUnfree) sb.append(" [unfree]");
        }
        return sb.toString();
    }

    private List<Instance> listNixInstances() {
        List<Instance> out = new ArrayList<>();
        for (Instance inst : InstanceStore.list(this)) {
            if (inst != null && SharedNixStore.hasNix(this, inst.rootfsDir())) out.add(inst);
        }
        return out;
    }

    private void pickInstanceAndApply(TemplateLogic.TemplateSpec spec, List<Instance> instances) {
        if (instances.isEmpty()) {
            Toast.makeText(this, I18n.t(S.tpl_no_instances), Toast.LENGTH_LONG).show();
            return;
        }
        if (instances.size() == 1) {
            TemplateApplyHelper.apply(this, p, instances.get(0), spec, false, null);
            return;
        }
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.tpl_pick_target_instance));
        for (Instance inst : instances) {
            sb.addOption(inst.id, inst.name, inst.id + " · " + inst.effectiveHome());
        }
        sb.onSelectIndex(idx -> TemplateApplyHelper.apply(this, p, instances.get(idx), spec, false, null))
            .show();
    }

    private static String describeAllSettings(TemplateLogic.TemplateSpec spec) {
        List<String> parts = new ArrayList<>();
        if (Boolean.TRUE.equals(spec.fakeRoot)) parts.add(I18n.t(S.tpl_suggested_user, "root (fake-root)"));
        else if (spec.username != null && !spec.username.isEmpty()) parts.add(I18n.t(S.tpl_suggested_user, spec.username));
        String portable = TemplateApplyHelper.describePortableSettings(spec);
        if (!portable.isEmpty()) parts.add(portable);
        return String.join(" · ", parts);
    }
}
