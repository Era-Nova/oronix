package today.honkai.oronix.ui;

import android.app.Activity;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.DisplayPrefs;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.InputPrefs;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.UiKit;

/**
 * Display-related settings sections: Status Bar, Display Cutout, External Display, and Performance HUD.
 */
final class SettingsDisplaySection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;

    private TextView cutoutDetectTv;
    private String cutoutDraft = "";

    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = this::onExternalDisplayChanged;

    SettingsDisplaySection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    private void onExternalDisplayChanged() {
        if (host.isAlive()) host.scheduleRender();
    }

    @Override
    public void onCreate(String section) {
        if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            int cut = DisplayPrefs.getCutoutMaxDp(host.activity());
            if (cut > 0 && cut != 36 && cut != 48 && cut != 64) {
                cutoutDraft = Integer.toString(cut);
            }
            host.page().root.post(this::refreshCutoutHint);
        }
    }

    @Override
    public void onResume(String section) {
        if (SettingsSectionActivity.SECTION_EXT_DISPLAY.equals(section)) {
            Activity act = host.activity();
            ExternalDisplayController.getInstance().ensureMonitoring(act);
            ExternalDisplayController.getInstance().addListener(extDisplayListener);
            host.render();
        } else if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            host.page().root.post(this::refreshCutoutHint);
        }
    }

    @Override
    public void onPause(String section) {
        unregisterListeners();
    }

    @Override
    public void onDestroy(String section) {
        unregisterListeners();
    }

    @Override
    public void onConfigurationChanged(String section) {
        if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            host.page().root.post(this::refreshCutoutHint);
        }
    }

    private void unregisterListeners() {
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
    }

    @Override
    public void render(String section, FormBuilder form) {
        cutoutDetectTv = null;
        switch (section) {
            case SettingsSectionActivity.SECTION_CUTOUT:
                renderCutout(form);
                break;
            case SettingsSectionActivity.SECTION_FILE_DIALOG:
                renderFileDialog(form);
                break;
            case SettingsSectionActivity.SECTION_EXT_DISPLAY:
                renderExtDisplay(form);
                break;
            case SettingsSectionActivity.SECTION_HUD:
                renderHud(form);
                break;
            case SettingsSectionActivity.SECTION_STATUS_BAR:
            default:
                renderStatusBar(form);
                break;
        }
    }

    /* ======================== STATUS BAR ======================== */

    private void renderStatusBar(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_status_bar));
        host.page().setSubtitle(null);

        String cur = DisplayPrefs.getStatusBarMode(act);
        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_LANDSCAPE,
                I18n.t(S.setsec_sb_land_title), null),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_HIDE,
                I18n.t(S.distro_status_bar_hide), null),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_SHOW,
                I18n.t(S.distro_status_bar_show), null)
        );
        form.radioCard(6, opts, cur, key -> {
            DisplayPrefs.setStatusBarMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });
    }

    /* ======================== DISPLAY CUTOUT ======================== */

    private void renderCutout(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_cutout));
        host.page().setSubtitle(null);

        int cur = DisplayPrefs.getCutoutMaxDp(act);

        form.surfaceCard(6, infoCard -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_cut_detect_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(act, DisplayPrefs.cutoutMaxDpLabel(cur), p.accentSoft, p.accentText, 0, 24, 11.5f, 999f));
            infoCard.addView(head);

            cutoutDetectTv = UiKit.text(act, formatCutoutDetectText(), 13f, p.textSecondary, UiKit.SANS);
            cutoutDetectTv.setPadding(0, host.dpPx(6), 0, 0);
            infoCard.addView(cutoutDetectTv);
        });

        List<FormBuilder.RadioOption> presets = Arrays.asList(
            FormBuilder.RadioOption.of("0", I18n.t(S.distro_cutout_avoid), null),
            FormBuilder.RadioOption.of("36", I18n.t(S.setsec_cut_le_dp, 36), null),
            FormBuilder.RadioOption.of("48", I18n.t(S.setsec_cut_le_dp, 48), null),
            FormBuilder.RadioOption.of("64", I18n.t(S.setsec_cut_le_dp, 64), null),
            FormBuilder.RadioOption.of(Integer.toString(ViewportLayoutLogic.CUTOUT_IGNORE_ALL),
                I18n.t(S.distro_cutout_ignore_all), null)
        );
        form.radioSection(I18n.t(S.setsec_cut_sec_presets), presets, Integer.toString(cur), key -> {
            DisplayPrefs.setCutoutMaxDp(act, Integer.parseInt(key));
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        form.header(I18n.t(S.setsec_cut_sec_custom))
            .inlineCustomForm(f -> f
                .topMargin(0)
                .label(I18n.t(S.setsec_cut_custom_label))
                .hint(I18n.t(S.setsec_cut_custom_hint, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT))
                .value(cutoutDraft)
                .inputType(InputType.TYPE_CLASS_NUMBER)
                .onDraftChanged(v -> cutoutDraft = v)
                .primary(I18n.t(S.setsec_cut_apply_btn), raw -> {
                    if (raw.isEmpty()) {
                        return I18n.t(S.setsec_cut_err_empty, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    int parsed;
                    try {
                        parsed = Integer.parseInt(raw);
                    } catch (NumberFormatException e) {
                        return I18n.t(S.setsec_cut_err_nan, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    if (parsed < 0 || parsed > ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT) {
                        return I18n.t(S.setsec_cut_err_range, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    cutoutDraft = Integer.toString(parsed);
                    DisplayPrefs.setCutoutMaxDp(act, parsed);
                    WaylandServer.refreshDisplaySettings();
                    Toast.makeText(act, I18n.t(S.setsec_cut_applied, DisplayPrefs.cutoutMaxDpLabel(parsed)),
                        Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                }));
    }

    private void refreshCutoutHint() {
        if (cutoutDetectTv != null && host.isAlive()) {
            cutoutDetectTv.setText(formatCutoutDetectText());
        }
    }

    private String formatCutoutDetectText() {
        String hint = UiKit.detectCutoutHint(host.activity());
        return hint.isEmpty() ? I18n.t(S.setsec_cut_none_detected)
            : I18n.t(S.setsec_cut_detected, hint);
    }

    /* ======================== EXTERNAL DISPLAY ======================== */

    private void renderExtDisplay(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_ext_display));
        host.page().setSubtitle(null);

        form.addView(GuideBanners.externalDisplayStatusCard(act, p), 6);

        /* External Display Mode (Auto / Presentation / Native Desktop) */
        List<FormBuilder.RadioOption> extModeOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ExternalDisplayLogic.EXT_MODE_AUTO,
                I18n.t(S.setsec_ext_mode_auto_title), I18n.t(S.setsec_ext_mode_auto_sub)),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.EXT_MODE_PRESENTATION,
                I18n.t(S.setsec_ext_mode_pres_title), I18n.t(S.setsec_ext_mode_pres_sub)),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.EXT_MODE_NATIVE_DESKTOP,
                I18n.t(S.setsec_ext_mode_native_title), I18n.t(S.setsec_ext_mode_native_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_mode), extModeOpts, DisplayPrefs.getExtDisplayMode(act), key -> {
            DisplayPrefs.setExtDisplayMode(act, key);
            ExternalDisplayController.getInstance().notifySettingsChanged();
            host.render();
        });

        /* Behavior */
        String curDockPos = DisplayPrefs.getExtDockPos(act);
        String[] dockLabels = {
            I18n.t(S.ext_dock_pos_bottom),
            I18n.t(S.ext_dock_pos_top),
            I18n.t(S.ext_dock_pos_left),
            I18n.t(S.ext_dock_pos_right)
        };
        int dockSel = indexOf(ExternalDisplayLogic.DOCK_POSITIONS, curDockPos);

        form.section(I18n.t(S.setsec_ext_sec_behavior), card -> card
            .toggle(I18n.t(S.setsec_ext_auto_project_title), null,
                PrefsStore.isExtAutoProjectEnabled(act), on -> PrefsStore.setExtAutoProjectEnabled(act, on))
            .toggle(I18n.t(S.setsec_ext_oled_dim_title), I18n.t(S.setsec_ext_oled_dim_sub),
                PrefsStore.isExtOledDimEnabled(act), on -> PrefsStore.setExtOledDimEnabled(act, on))
            .segmented(I18n.t(S.setsec_ext_dock_pos_title), dockLabels, dockSel, idx -> {
                String nextPos = ExternalDisplayLogic.DOCK_POSITIONS[idx];
                if (!nextPos.equals(curDockPos)) {
                    DisplayPrefs.setExtDockPos(act, nextPos);
                    ExternalDisplayController.getInstance().onDockSettingsChanged();
                    host.render();
                }
            }));

        /* Physical Keyboard */
        List<FormBuilder.RadioOption> hwKbdOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ExternalDisplayLogic.HW_KBD_DIRECT,
                I18n.t(S.setsec_ext_hw_kbd_direct_title), I18n.t(S.setsec_ext_hw_kbd_direct_sub)),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.HW_KBD_ANDROID_IME,
                I18n.t(S.setsec_ext_hw_kbd_android_title), I18n.t(S.setsec_ext_hw_kbd_android_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_hw_kbd), hwKbdOpts, DisplayPrefs.getExtHwKbdMode(act), key -> {
            DisplayPrefs.setExtHwKbdMode(act, key);
            ExternalDisplayController.getInstance().onHwKbdSettingsChanged();
            host.render();
        });

        form.card(10, card -> card
            .nav(I18n.t(S.main_set_keybindings), null,
                SettingsSectionActivity.keybindingsSummary(act),
                () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_KEYBINDINGS))));

        /* Graphics Tablet (Stylus) */
        String curTabletMode = InputPrefs.getExtTabletMode(act);
        String[] tabletModeLabels = {
            I18n.t(S.setsec_ext_tablet_mode_hybrid),
            I18n.t(S.setsec_ext_tablet_mode_pen_only),
            I18n.t(S.setsec_ext_tablet_mode_off)
        };
        int tabletModeSel = indexOf(GraphicsTabletLogic.MODES, curTabletMode);

        float curAreaScale = InputPrefs.getExtTabletAreaScale(act);
        String[] areaLabels = { "100%", "75%", "50%" };
        int areaSel = nearestIndex(GraphicsTabletLogic.AREA_SCALE_PRESETS, curAreaScale);

        String curCursorStyle = InputPrefs.getExtTabletCursorStyle(act);
        String[] cursorLabels = {
            I18n.t(S.setsec_ext_tablet_cursor_auto),
            I18n.t(S.setsec_ext_tablet_cursor_reticle)
        };
        int cursorSel = indexOf(GraphicsTabletLogic.CURSOR_STYLES, curCursorStyle);

        form.section(I18n.t(S.setsec_ext_sec_tablet), card -> card
            .segmented(I18n.t(S.setsec_ext_tablet_mode_title), I18n.t(S.setsec_ext_tablet_mode_sub),
                tabletModeLabels, tabletModeSel, idx -> {
                    String nextMode = GraphicsTabletLogic.MODES[idx];
                    if (!nextMode.equals(curTabletMode)) {
                        InputPrefs.setExtTabletMode(act, nextMode);
                        ExternalDisplayController.getInstance().notifySettingsChanged();
                        host.render();
                    }
                })
            .toggle(I18n.t(S.setsec_ext_tablet_prop_title), I18n.t(S.setsec_ext_tablet_prop_sub),
                InputPrefs.isExtTabletForceProportions(act), on -> {
                    host.deferBackgroundRendersForSwitch();
                    InputPrefs.setExtTabletForceProportions(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                })
            .segmented(I18n.t(S.setsec_ext_tablet_area_title), areaLabels, areaSel, idx -> {
                if (idx != areaSel) {
                    InputPrefs.setExtTabletAreaScale(act, GraphicsTabletLogic.AREA_SCALE_PRESETS[idx]);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    host.render();
                }
            })
            .segmented(I18n.t(S.setsec_ext_tablet_cursor_title), cursorLabels, cursorSel, idx -> {
                String nextStyle = GraphicsTabletLogic.CURSOR_STYLES[idx];
                if (!nextStyle.equals(curCursorStyle)) {
                    InputPrefs.setExtTabletCursorStyle(act, nextStyle);
                    WaylandServer.setTabletCursorMode(GraphicsTabletLogic.cursorStyleToNativeInt(nextStyle));
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    host.render();
                }
            })
            .toggle(I18n.t(S.setsec_ext_tablet_hide_dock_title), null,
                InputPrefs.isExtTabletHideDockInPenOnly(act), on -> {
                    host.deferBackgroundRendersForSwitch();
                    InputPrefs.setExtTabletHideDockInPenOnly(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                })
            .toggle(I18n.t(S.setsec_ext_tablet_left_handed_title), null,
                InputPrefs.isExtTabletLeftHanded(act), on -> {
                    host.deferBackgroundRendersForSwitch();
                    InputPrefs.setExtTabletLeftHanded(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                }));

        /* Resolution & Scaling Presets */
        List<FormBuilder.RadioOption> resOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ExternalDisplayLogic.MODE_AUTO,
                I18n.t(S.setsec_ext_res_auto_title), I18n.t(S.setsec_ext_res_auto_sub)),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.MODE_NATIVE_1X,
                I18n.t(S.setsec_ext_res_native_1x_title), null),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.MODE_NATIVE_2X,
                I18n.t(S.setsec_ext_res_native_2x_title), null),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.MODE_1080P_FIT,
                I18n.t(S.setsec_ext_res_1080p_title), null),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.MODE_720P_FIT,
                I18n.t(S.setsec_ext_res_720p_title), null)
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_res), resOpts, DisplayPrefs.getExtResolution(act), key -> {
            DisplayPrefs.setExtResolution(act, key);
            ExternalDisplayController.getInstance().onDisplaySettingsChanged();
            host.render();
        });
    }

    /* ======================== FILE DIALOGS ======================== */

    private void renderFileDialog(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_file_dialog));
        host.page().setSubtitle(null);

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE,
                I18n.t(S.setsec_file_dialog_linux_title), I18n.t(S.setsec_file_dialog_linux_sub)),
            FormBuilder.RadioOption.of(ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF,
                I18n.t(S.setsec_file_dialog_android_title), I18n.t(S.setsec_file_dialog_android_sub))
        );
        form.radioCard(6, opts, DisplayPrefs.getFileDialogMode(act), key -> {
            DisplayPrefs.setFileDialogMode(act, key);
            PortalBridge.syncFileChooserPolicy(act);
            host.render();
        });
    }

    /* ======================== PERFORMANCE HUD ======================== */

    private void renderHud(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_hud));
        host.page().setSubtitle(null);

        form.card(6, card -> card.toggle(
            I18n.t(S.setsec_hud_enable_title), I18n.t(S.setsec_hud_enable_sub),
            PrefsStore.isHudEnabled(act), on -> {
                PrefsStore.setHudEnabled(act, on);
                WaylandServer.refreshDisplaySettings();
            }));

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(HudLogic.POS_TOP_END,
                I18n.t(S.distro_hud_pos_top_end), null),
            FormBuilder.RadioOption.of(HudLogic.POS_TOP_START,
                I18n.t(S.distro_hud_pos_top_start), null)
        );
        form.radioSection(I18n.t(S.setsec_hud_sec_pos), opts, DisplayPrefs.getHudPosition(act), key -> {
            DisplayPrefs.setHudPosition(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(target)) return i;
        }
        return 0;
    }

    private static int nearestIndex(float[] arr, float target) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < arr.length; i++) {
            float d = Math.abs(target - arr[i]);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }
}
