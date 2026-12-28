package today.honkai.oronix.store;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.widget.UiKit;

/** Shared package-private UI & formatting helpers for Store and Sources screens. */
final class StoreUi {
    private StoreUi() {}

    static LinearLayout vBox(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    static LinearLayout.LayoutParams lpWeight1(Context ctx, int startDp, int endDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (startDp != 0) lp.setMarginStart(UiKit.dp(ctx, startDp));
        if (endDp != 0) lp.setMarginEnd(UiKit.dp(ctx, endDp));
        return lp;
    }

    static TextView bodyText(Context ctx, UiKit.Palette p, String text, float sp, float lineSpacingDp) {
        TextView tv = UiKit.text(ctx, text, sp, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(UiKit.dp(ctx, lineSpacingDp), 1f);
        return tv;
    }

    static TextView monoBox(Context ctx, UiKit.Palette p, String text, float sp, int fg) {
        TextView tv = UiKit.text(ctx, text, sp, fg, Typeface.MONOSPACE);
        tv.setBackground(UiKit.roundRect(ctx, p.bg, 10f));
        int hp = UiKit.dp(ctx, 10), vp = UiKit.dp(ctx, 8);
        tv.setPadding(hp, vp, hp, vp);
        return tv;
    }

    static CheckBox checkBox(Context ctx, UiKit.Palette p, String text, float sp, boolean checked) {
        CheckBox cb = new CheckBox(ctx);
        cb.setText(text);
        cb.setTextColor(p.textPrimary);
        cb.setTextSize(sp);
        cb.setChecked(checked);
        return cb;
    }

    static ImageView compactIconButton(Context ctx, UiKit.Palette p, int iconRes, int tint,
                                       String desc, int padDp, View.OnClickListener onClick) {
        ImageView iv = UiKit.iconButton(ctx, p, iconRes, tint, desc);
        int sz = UiKit.dp(ctx, 34);
        int pad = UiKit.dp(ctx, padDp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setPadding(pad, pad, pad, pad);
        if (onClick != null) iv.setOnClickListener(onClick);
        return iv;
    }

    static LinearLayout actionRow(Context ctx, UiKit.Palette p, String title, String subtitle,
                                  boolean enabled, View.OnClickListener onClick) {
        LinearLayout row = UiKit.buttonRow(ctx);
        row.setBackground(UiKit.rippleRound(ctx, p.bg, p.surfacePressed, 12f));
        row.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10), UiKit.dp(ctx, 8), UiKit.dp(ctx, 10));
        row.setAlpha(enabled ? 1f : 0.55f);
        row.setClickable(true);
        row.setOnClickListener(onClick);
        LinearLayout col = vBox(ctx);
        TextView tv = UiKit.text(ctx, title, 13.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(tv);
        col.addView(tv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sv = UiKit.text(ctx, subtitle, 11.5f, p.textSecondary, UiKit.SANS);
            sv.setPadding(0, UiKit.dp(ctx, 2), 0, 0);
            col.addView(sv);
        }
        row.addView(col, lpWeight1(ctx, 0, 0));
        if (enabled) row.addView(UiKit.chevron(ctx, p), UiKit.lpWrap(ctx, 6, 0, 0, 0));
        row.setLayoutParams(UiKit.lpMatchWrap(ctx, 6, 0));
        return row;
    }

    static UiKit.StyledDialog scrollDialog(Activity act, UiKit.Palette p, String title,
                                           View body, float maxFraction) {
        ScrollView sv = UiKit.cappedScrollView(act, maxFraction);
        sv.addView(body);
        return UiKit.styledDialog(act, p, title, sv);
    }

    static void setButtonText(LinearLayout btn, String label) {
        ((TextView) btn.getChildAt(btn.getChildCount() - 1)).setText(label);
    }

    static void setButtonState(LinearLayout btn, String label, boolean enabled) {
        setButtonText(btn, label);
        btn.setEnabled(enabled);
        btn.setAlpha(enabled ? 1f : 0.45f);
    }

    static String formatRefreshToast(NixStoreRepo.RefreshResult res) {
        if (!res.revChanged) {
            return I18n.t(S.store_refresh_latest, res.source.shortRev(), res.packageCount);
        }
        if (res.previousRev.isEmpty()) {
            return I18n.t(S.store_refresh_fetched, res.source.shortRev(), res.packageCount);
        }
        return I18n.t(S.store_refresh_updated, NixStoreLogic.shortRev(res.previousRev),
            res.source.shortRev(), res.packageCount);
    }

    static String formatPackageCount(int count) {
        return count >= 0
            ? I18n.p(S.source_pkg_short_one, S.source_pkg_short_other, count, count)
            : I18n.t(S.source_index_not_fetched);
    }

    static String formatShortTime(long ms) {
        if (ms <= 0L) return "";
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    static String errorMessage(Throwable e) {
        if (e == null) return I18n.t(S.tapply_unknown_error);
        String msg = e.getMessage();
        return (msg != null && !msg.isEmpty()) ? msg : e.toString();
    }
}
