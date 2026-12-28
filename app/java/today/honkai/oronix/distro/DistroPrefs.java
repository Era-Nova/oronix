package today.honkai.oronix.distro;

import android.content.Context;
import android.os.Environment;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;

/** Resolves global and per-instance bind and mirror preferences. */
public final class DistroPrefs {
    private DistroPrefs() {}

    public static boolean usesExternalStorageBinds(Context ctx, Instance instOrNull) {
        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (instOrNull != null) {
            return GuestConfigLogic.usesExternalStorageBind(instOrNull.effectiveBinds(ctx), extRoot);
        }
        String[] defaults = PrefsStore.parseBinds(PrefsStore.getBindsRaw(ctx));
        if (GuestConfigLogic.usesExternalStorageBind(defaults, extRoot)) return true;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (GuestConfigLogic.usesExternalStorageBind(inst.effectiveBinds(ctx), extRoot)) return true;
        }
        return false;
    }

    public static int countManualMirrorInstances(Context ctx) {
        int n = 0;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) n++;
        }
        return n;
    }

    public static MirrorLogic.MirrorSpec effectiveMirror(Context ctx, Instance inst) {
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()
                && !MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) {
            return MirrorLogic.find(PrefsStore.getCustomMirrors(ctx), inst.mirrorId);
        }
        return PrefsStore.activeMirror(ctx);
    }

    public static boolean isManualMirror(Context ctx, Instance inst) {
        if (inst != null && MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) return true;
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()) return false;
        return !PrefsStore.isSyncMirrorsEnabled(ctx);
    }

    /** Keep the full substituter list for manual mirrors and flakes with extra caches. */
    public static String primarySubstituterIfFastPath(Context ctx, Instance inst, boolean isFlake) {
        if (isManualMirror(ctx, inst)) return "";
        if (isFlake && PrefsStore.hasEnabledExtraCache(ctx)) return "";
        return MirrorLogic.nixPrimarySubstituter(effectiveMirror(ctx, inst));
    }
}
