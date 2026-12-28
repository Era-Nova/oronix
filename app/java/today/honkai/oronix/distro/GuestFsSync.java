package today.honkai.oronix.distro;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.GuestScriptAssets;
import today.honkai.oronix.core.GuestScriptSync;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.gpu.GuestGpuStore;

/**
 * Stateless guest rootfs projection and {@code /etc} configuration synchronization.
 */
public final class GuestFsSync {
    private static final String LOG_TAG = "Oronix.Distro";
    private static final String LOG_SOURCE = "fs-sync";

    private static final String[][] STATE_GC_LINKS = {
        { "runtime", "runtime" },
        { "config", "config" },
        { "opengl-driver", "opengl-driver" },
        { "fonts.conf", "fonts-conf" }
    };

    private static final String[] DBUS_CONF_CANDIDATES = {
        "/root/.nix-profile/share/dbus-1/session.conf",
        InstanceProvisioner.RUNTIME_STATE + "/share/dbus-1/session.conf",
        "/nix/var/nix/profiles/default/share/dbus-1/session.conf"
    };

    private static final String[] ALSA_PLUGIN_DIR_CANDIDATES = {
        InstanceProvisioner.RUNTIME_STATE + "/lib/alsa-lib",
        "/root/.nix-profile/lib/alsa-lib",
        "/nix/var/nix/profiles/default/lib/alsa-lib"
    };

    private static final String[] ZONEINFO_DIR_CANDIDATES = {
        InstanceProvisioner.RUNTIME_STATE + "/share/zoneinfo",
        "/root/.nix-profile/share/zoneinfo",
        "/nix/var/nix/profiles/default/share/zoneinfo",
        "/usr/share/zoneinfo"
    };

    private static final String DEFAULT_FONTS_CONF_XML =
        MirrorLogic.buildDefaultFontsConf(InstanceProvisioner.RUNTIME_STATE);

    private static final String[] GLIBC_PROBE_BINS = {
        InstanceProvisioner.RUNTIME_STATE + "/bin/bash",
        InstanceProvisioner.RUNTIME_STATE + "/bin/dbus-daemon",
        "/root/.nix-profile/bin/bash",
        "/nix/var/nix/profiles/default/bin/bash"
    };

    private GuestFsSync() {}

    /** Pins per-instance profile and runtime GC roots directly inside shared /nix so cross-instance GC cannot drop them. */
    static void syncInstanceNixLinks(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !SharedNixStore.usesSharedNix(rootfs)) return;
        File shared = SharedNixStore.sharedNixDir(ctx);
        String safeId = SharedNixStore.safeNixId(inst.id);
        String instId = inst.id != null ? inst.id : "";
        /* Resolve effective guest GPU mode and usable zero-Nix pack presence BEFORE acquiring NIX_LOCK.
         * Keep legacy Nix fallback intact if the instance base is missing Option A WSI sentinel libs. */
        String gpuMode = GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
        boolean hasGuestGpuPack = false;
        try {
            gpuMode = inst.effectiveGuestGpuMode(ctx);
            hasGuestGpuPack = GuestGpuStore.readCurrentPack(ctx) != null
                && GuestGpuStore.checkInstanceWsiLibs(ctx, inst).ready;
        } catch (Throwable t) {
            logFsSyncWarn(instId, "Failed to resolve guest GPU state before Nix link sync", t);
        }
        List<String> warnings = new ArrayList<>();
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
            File profDirHost = new File(shared, "var/nix/profiles/oronix/" + safeId);
            File gcDirHost = new File(shared, "var/nix/gcroots/oronix/" + safeId);
            if (!profDirHost.isDirectory() && !profDirHost.mkdirs() && !profDirHost.isDirectory()) {
                warnings.add("Failed to mkdir shared Nix profile dir");
            }
            if (!gcDirHost.isDirectory() && !gcDirHost.mkdirs() && !gcDirHost.isDirectory()) {
                warnings.add("Failed to mkdir shared Nix gcroots dir");
            }

            File globalDefaultGlLink = new File(shared,
                "var/nix/gcroots/oronix/" + NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME);
            String globalDefaultTarget = PosixFs.readlinkOrNull(globalDefaultGlLink);
            String globalSub = NixCommonLogic.isValidStorePath(globalDefaultTarget)
                ? MirrorLogic.mapGuestNixSubpath(globalDefaultTarget) : null;
            boolean hasGlobalDefault = globalSub != null && !globalSub.isEmpty()
                && new File(shared, globalSub).exists();

            boolean prunedLegacyAuto = false;
            String profGuest = MirrorLogic.nixInstanceProfilePath(safeId);
            File rootProf = new File(rootfs, "root/.nix-profile");
            String curProf = PosixFs.readlinkOrNull(rootProf);
            if (MirrorLogic.LEGACY_NIX_PROFILE.equals(curProf)
                    && !PosixFs.existsLstat(new File(profDirHost, "profile"))) {
                File oldDir = new File(shared, "var/nix/profiles/per-user/root");
                File[] entries = oldDir.listFiles();
                if (entries != null) {
                    for (File e : entries) {
                        String n = e.getName();
                        if ("profile".equals(n) || n.startsWith("profile-")) {
                            e.renameTo(new File(profDirHost, n));
                        }
                    }
                    prunedLegacyAuto = true;
                }
            }
            if (needsProfileLink(rootProf, curProf, profGuest)) {
                repairManagedSymlink(rootProf, profGuest, "/root/.nix-profile", warnings);
            }
            String user = inst.effectiveUsername();
            File userStateDir = null;
            if (!user.isEmpty()) {
                File homeBase = new File(rootfs, "home");
                File userHome = new File(homeBase, user);
                if (!PosixFs.isSymlink(homeBase) && !PosixFs.isSymlink(userHome) && userHome.isDirectory()) {
                    File userProf = new File(userHome, ".nix-profile");
                    if (needsProfileLink(userProf, PosixFs.readlinkOrNull(userProf), profGuest)) {
                        repairManagedSymlink(userProf, profGuest, "$HOME/.nix-profile", warnings);
                    }
                    userStateDir = new File(userHome, ".local/state/oronix");
                }
            }

            File stateDir = new File(rootfs, "root/.local/state/oronix");
            for (String[] pair : STATE_GC_LINKS) {
                File stateLink = new File(stateDir, pair[0]);
                File gcLink = new File(gcDirHost, pair[1]);
                String gcGuest = MirrorLogic.nixInstanceGcRootPath(safeId, pair[1]);
                String cur = PosixFs.readlinkOrNull(stateLink);
                boolean hasGc = PosixFs.existsLstat(gcLink);
                if ("opengl-driver".equals(pair[0])
                        && !hasGuestGpuPack
                        && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(gpuMode)
                        && hasGlobalDefault) {
                    /* Read-only legacy fallback when no /run/oronix/gpu pack is installed yet:
                     * keep per-instance gcLink intact (pins stock Mesa); point state link at legacy global default. */
                    if (cur != null && cur.startsWith("/nix/store/")) {
                        if (!hasGc && repairManagedSymlink(gcLink, cur,
                                "/nix/var/nix/gcroots/oronix/<id>/" + pair[1], warnings)) {
                            hasGc = true;
                        }
                        prunedLegacyAuto = true;
                    }
                    if (needsProfileLink(stateLink, cur, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH)) {
                        repairManagedSymlink(stateLink, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH,
                            "/root/.local/state/oronix/" + pair[0], warnings);
                    }
                } else {
                    if (cur != null && cur.startsWith("/nix/store/")) {
                        if (!hasGc && repairManagedSymlink(gcLink, cur,
                                "/nix/var/nix/gcroots/oronix/<id>/" + pair[1], warnings)) {
                            hasGc = true;
                        }
                        if (hasGc) {
                            repairManagedSymlink(stateLink, gcGuest,
                                "/root/.local/state/oronix/" + pair[0], warnings);
                        }
                        prunedLegacyAuto = true;
                    } else if (hasGc && needsProfileLink(stateLink, cur, gcGuest)) {
                        repairManagedSymlink(stateLink, gcGuest,
                            "/root/.local/state/oronix/" + pair[0], warnings);
                    } else if (!hasGc && (gcGuest.equals(cur)
                            || ("opengl-driver".equals(pair[0])
                                && NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(cur)))) {
                        PosixFs.removeIfFileOrSymlink(stateLink);
                    }
                }
                if (userStateDir != null
                        && ("runtime".equals(pair[0]) || "config".equals(pair[0]) || "fonts.conf".equals(pair[0]))) {
                    File userStateLink = new File(userStateDir, pair[0]);
                    String userCur = PosixFs.readlinkOrNull(userStateLink);
                    if (hasGc) {
                        if (needsProfileLink(userStateLink, userCur, gcGuest)) {
                            repairManagedSymlink(userStateLink, gcGuest,
                                "$HOME/.local/state/oronix/" + pair[0], warnings);
                        }
                    } else if (gcGuest.equals(userCur)) {
                        PosixFs.removeIfFileOrSymlink(userStateLink);
                    }
                }
            }
            if (prunedLegacyAuto) pruneLegacyAutoGcRoots(shared);
            } catch (Throwable t) {
                warnings.add("Unexpected error syncing Nix links: " + describeErrorSafe(t));
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
        for (String w : warnings) {
            logFsSyncWarn(instId, w, null);
        }
    }

    private static boolean needsProfileLink(File link, String cur, String target) {
        if (link == null) return false;
        boolean exists = false;
        boolean isSymlink = false;
        try {
            int mode = Os.lstat(link.getPath()).st_mode;
            exists = true;
            isSymlink = OsConstants.S_ISLNK(mode);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return true;
        } catch (Throwable ignored) {
            return true;
        }
        return DesktopEntryLogic.needsSymlinkRepair(exists, isSymlink, cur, target);
    }

    private static boolean repairManagedSymlink(File link, String target, String guestLabel, List<String> warnings) {
        if (link == null || target == null || target.isEmpty()) return false;
        File parent = link.getParentFile();
        if (parent != null) {
            if (PosixFs.isSymlink(parent)) {
                warnings.add("Refused to repair symlink " + guestLabel + ": parent is symlink");
                return false;
            }
            if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                warnings.add("Failed to mkdir parent for " + guestLabel);
                return false;
            }
        }
        try {
            StructStat st = Os.lstat(link.getPath());
            if (OsConstants.S_ISDIR(st.st_mode)) {
                try {
                    Os.remove(link.getPath());
                } catch (Throwable dt) {
                    warnings.add("Failed to replace directory at " + guestLabel + ": " + describeErrorSafe(dt));
                    return false;
                }
            } else if (!OsConstants.S_ISLNK(st.st_mode) && !OsConstants.S_ISREG(st.st_mode)) {
                warnings.add("Refused to replace special file at " + guestLabel);
                return false;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) {
                warnings.add("Failed to lstat " + guestLabel + ": " + describeErrorSafe(e));
                return false;
            }
        } catch (Throwable t) {
            warnings.add("Failed to inspect " + guestLabel + ": " + describeErrorSafe(t));
            return false;
        }
        File tmp = new File(parent, "." + link.getName() + ".oronix."
            + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        boolean created = false;
        try {
            Os.symlink(target, tmp.getPath());
            created = true;
            Os.rename(tmp.getPath(), link.getPath());
            created = false;
            return true;
        } catch (Throwable t) {
            if (created) PosixFs.removeIfFileOrSymlink(tmp);
            warnings.add("Failed to repair symlink " + guestLabel + ": " + describeErrorSafe(t));
            return false;
        }
    }

    private static void logFsSyncWarn(String instId, String message, Throwable err) {
        if (message == null || message.isEmpty()) return;
        String line = err != null ? (message + ": " + describeErrorSafe(err)) : message;
        try {
            Log.w(LOG_TAG, LOG_SOURCE + ": " + line);
        } catch (Throwable ignored) {}
        AppLogStore.append(instId != null ? instId : "", AppLogStore.CAT_EVENT, LOG_SOURCE, line);
    }

    private static String describeErrorSafe(Throwable t) {
        if (t == null) return "unknown";
        ErrnoException ee = null;
        if (t instanceof ErrnoException) {
            ee = (ErrnoException) t;
        } else if (t.getCause() instanceof ErrnoException) {
            ee = (ErrnoException) t.getCause();
        }
        if (ee != null) {
            String name = OsConstants.errnoName(ee.errno);
            return (name != null && !name.isEmpty())
                ? (name + "(" + ee.errno + ")")
                : ("errno=" + ee.errno);
        }
        return t.getClass().getSimpleName();
    }

    private static void pruneLegacyAutoGcRoots(File shared) {
        File autoDir = new File(shared, "var/nix/gcroots/auto");
        File[] entries = autoDir.listFiles();
        if (entries == null) return;
        for (File e : entries) {
            String t = PosixFs.readlinkOrNull(e);
            if (t != null && (t.startsWith("/root/.local/state/oronix/")
                    || t.startsWith("/nix/var/nix/profiles/per-user/root/"))) {
                e.delete();
            }
        }
    }

    public static void syncRuntimeConfig(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        SharedNixStore.ensureSharedNix(ctx);
        syncGuestUser(rootfs, inst.effectiveUsername(), inst.shell, true);
        syncInstanceNixLinks(ctx, inst);
        syncResolvConf(ctx, rootfs);
        syncOpenGlDriverLink(rootfs);
        syncGlibcLoaderLink(rootfs);
        syncCoreLinks(ctx, rootfs);
        syncGlibcToolsLinks(rootfs);
        syncGuestBaseFiles(rootfs);
        syncNixMirrorConf(ctx, inst);
        syncGuestGithubToken(ctx, inst);
        syncLoginProfileScript(ctx, inst);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestLocale(inst.effectiveLang(ctx), rootfs);
        syncGuestTimezone(ctx, rootfs);
        Instance.EffectiveVkIcd vk = inst.resolveEffectiveVkIcd(ctx);
        syncGuestGpu(vk.path, vk.custom, inst.effectiveZink(ctx), vk.guestEnv, inst, rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), inst.effectiveCompatSandbox(ctx), rootfs);
        syncInstanceEnv(inst.extraEnv, rootfs);
        GuestScriptSync.ensureGuestScriptsSynced(ctx, rootfs);
        for (String spec : inst.effectiveBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
        if (inst.sharedSsh) {
            InstanceProvisioner.sharedSshBindSpec(ctx, inst);
        }
    }

    private static final class NoFollowProbe {
        final boolean exists;
        final boolean isSymlink;
        final boolean isRegularFile;
        final int modeBits;
        final long sizeBytes;
        final int parentDirModeBits;
        final String linkTarget;

        NoFollowProbe(boolean exists, boolean isSymlink, boolean isRegularFile,
                      int modeBits, long sizeBytes, int parentDirModeBits, String linkTarget) {
            this.exists = exists;
            this.isSymlink = isSymlink;
            this.isRegularFile = isRegularFile;
            this.modeBits = modeBits;
            this.sizeBytes = sizeBytes;
            this.parentDirModeBits = parentDirModeBits;
            this.linkTarget = linkTarget;
        }
    }

    private static final NoFollowProbe PROBE_MISSING =
        new NoFollowProbe(false, false, false, 0, 0L, -1, null);

    private static NoFollowProbe probeNoFollowRelative(File rootfs, String... segments) {
        if (rootfs == null || segments == null || segments.length == 0) return PROBE_MISSING;
        try {
            StructStat rootSt = Os.lstat(rootfs.getPath());
            if (!OsConstants.S_ISDIR(rootSt.st_mode)) return PROBE_MISSING;
        } catch (Throwable ignored) {
            return PROBE_MISSING;
        }
        File cur = rootfs;
        int parentMode = -1;
        for (int i = 0; i < segments.length - 1; i++) {
            cur = new File(cur, segments[i]);
            try {
                StructStat st = Os.lstat(cur.getPath());
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                    return PROBE_MISSING;
                }
                parentMode = st.st_mode & 0777;
            } catch (Throwable ignored) {
                return PROBE_MISSING;
            }
        }
        File leaf = new File(cur, segments[segments.length - 1]);
        try {
            StructStat st = Os.lstat(leaf.getPath());
            boolean isSymlink = OsConstants.S_ISLNK(st.st_mode);
            boolean isReg = OsConstants.S_ISREG(st.st_mode);
            String target = isSymlink ? PosixFs.readlinkOrNull(leaf) : null;
            return new NoFollowProbe(true, isSymlink, isReg, st.st_mode & 0777, st.st_size, parentMode, target);
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return PROBE_MISSING;
            return new NoFollowProbe(false, false, false, -1, 0L, parentMode, null);
        } catch (Throwable ignored) {
            return new NoFollowProbe(false, false, false, -1, 0L, parentMode, null);
        }
    }

    /**
     * Off-UI-thread, symlink-safe redacted summary of guest login/Nix environment health for diagnostics
     * (checks {@code .nix-profile}, {@code /etc/profile.d/zz-oronix-nix.sh}, and {@code runtime} links;
     * emits zero raw host paths or usernames).
     */
    public static String summarizeGuestEnvHealth(Instance inst) {
        if (inst == null || inst.rootfsPath == null || inst.rootfsPath.isEmpty()) return "no-rootfs";
        try {
            File rootfs = inst.rootfsDir();
            StructStat rootSt;
            try {
                rootSt = Os.lstat(rootfs.getPath());
            } catch (Throwable ignored) {
                return "no-rootfs";
            }
            if (OsConstants.S_ISLNK(rootSt.st_mode) || !OsConstants.S_ISDIR(rootSt.st_mode)) {
                return "no-rootfs";
            }
            boolean sharedNix = SharedNixStore.usesSharedNix(rootfs);
            String safeId = SharedNixStore.safeNixId(inst.id);
            String expectedProf = sharedNix
                ? MirrorLogic.nixInstanceProfilePath(safeId)
                : MirrorLogic.LEGACY_NIX_PROFILE;
            String expectedRt = sharedNix
                ? MirrorLogic.nixInstanceGcRootPath(safeId, "runtime")
                : "";

            NoFollowProbe rootProfProbe = probeNoFollowRelative(rootfs, "root", ".nix-profile");
            String rootProfState = DesktopEntryLogic.classifySymlinkState(
                rootProfProbe.exists, rootProfProbe.isSymlink, rootProfProbe.linkTarget, expectedProf, true);

            NoFollowProbe zzProbe = probeNoFollowRelative(rootfs, "etc", "profile.d", "zz-oronix-nix.sh");
            String zzState = DesktopEntryLogic.classifyProfileScriptState(
                zzProbe.exists, zzProbe.isRegularFile, zzProbe.isSymlink,
                zzProbe.modeBits, zzProbe.sizeBytes, zzProbe.parentDirModeBits);

            NoFollowProbe rootRtProbe = probeNoFollowRelative(rootfs, "root", ".local", "state", "oronix", "runtime");
            String rootRtExpected = (!expectedRt.isEmpty())
                ? expectedRt
                : (rootRtProbe.isSymlink && NixCommonLogic.isValidStorePath(rootRtProbe.linkTarget)
                    ? rootRtProbe.linkTarget : "/nix/store/");
            String rootRtState = DesktopEntryLogic.classifySymlinkState(
                rootRtProbe.exists, rootRtProbe.isSymlink, rootRtProbe.linkTarget, rootRtExpected, false);

            String homeProfState = null;
            String homeRtState = null;
            String user = inst.effectiveUsername();
            if (!user.isEmpty()) {
                NoFollowProbe homeProfProbe = probeNoFollowRelative(rootfs, "home", user, ".nix-profile");
                homeProfState = DesktopEntryLogic.classifySymlinkState(
                    homeProfProbe.exists, homeProfProbe.isSymlink, homeProfProbe.linkTarget, expectedProf, true);
                NoFollowProbe homeRtProbe = probeNoFollowRelative(
                    rootfs, "home", user, ".local", "state", "oronix", "runtime");
                String homeRtExpected = (!expectedRt.isEmpty())
                    ? expectedRt
                    : (homeRtProbe.isSymlink && NixCommonLogic.isValidStorePath(homeRtProbe.linkTarget)
                        ? homeRtProbe.linkTarget : "/nix/store/");
                homeRtState = DesktopEntryLogic.classifySymlinkState(
                    homeRtProbe.exists, homeRtProbe.isSymlink, homeRtProbe.linkTarget, homeRtExpected, false);
            }

            return DesktopEntryLogic.formatGuestEnvHealth(
                rootProfState, homeProfState, zzState, rootRtState, homeRtState);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    public static void syncAllInstalled(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            syncRuntimeConfig(ctx, inst);
        }
    }

    /** Points the FHS glibc loader at runtime's nix-ld (plus /run/current-system fallback), or glibc ld.so before flake rebuild. */
    static void syncGlibcLoaderLink(File rootfs) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return;
        String linkGuest = "/lib/ld-linux-aarch64.so.1";
        File link = new File(rootfs, linkGuest.substring(1));
        File nixLdBin = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.NIX_LD_BIN);
        File nixLdSo = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.NIX_LD_DIR + "/lib/ld.so");
        if (nixLdBin != null && nixLdBin.isFile() && nixLdSo != null && nixLdSo.isFile()) {
            if (!InstanceProvisioner.NIX_LD_BIN.equals(PosixFs.readlinkOrNull(link))) PosixFs.replaceSymlink(link, InstanceProvisioner.NIX_LD_BIN);
            File fallback = new File(rootfs, InstanceProvisioner.NIX_LD_LINK.substring(1));
            if (!InstanceProvisioner.NIX_LD_DIR.equals(PosixFs.readlinkOrNull(fallback))) PosixFs.replaceSymlink(fallback, InstanceProvisioner.NIX_LD_DIR);
            return;
        }
        String base = linkGuest.substring(linkGuest.lastIndexOf('/') + 1);
        byte[] buf = new byte[8192];
        for (String cand : GLIBC_PROBE_BINS) {
            File bin = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (bin == null || !bin.isFile()) continue;
            int n = 0;
            try (InputStream in = new FileInputStream(bin)) {
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            } catch (Throwable ignored) {
                continue;
            }
            String interp = MirrorLogic.readElf64Interp(buf, n);
            if (!interp.startsWith("/nix/store/") || !interp.endsWith("/" + base)) continue;
            File target = GuestPathResolver.resolveGuestPath(rootfs, interp);
            if (target == null || !target.isFile()) continue;
            if (interp.equals(PosixFs.readlinkOrNull(link))) return;
            PosixFs.replaceSymlink(link, interp);
            return;
        }
    }

    /** Points /usr/bin/ldd and /bin/sh at the instance runtime, falling back to core, then the seed. */
    static void syncGlibcToolsLinks(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        syncRuntimeToolLink(rootfs, "/usr/bin/ldd", InstanceProvisioner.RUNTIME_STATE + "/bin/ldd",
            CoreEnvLogic.coreGuestPath("bin/ldd"));
        syncRuntimeToolLink(rootfs, "/bin/sh", InstanceProvisioner.RUNTIME_STATE + "/bin/bash",
            firstExisting(rootfs, CoreEnvLogic.coreGuestPath("bin/bash"), CoreEnvLogic.seedGuestPath("bin/sh")));
    }

    /**
     * Links every command of core (or of the seed while core is absent) into /usr/bin, plus /bin/bash and
     * the CA bundle, and drops links left over from commands the environment no longer has. Regular files
     * are left alone.
     */
    static void syncCoreLinks(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        String root;
        File hostBin;
        if (SharedNixStore.isCoreInstalled(ctx)) {
            root = CoreEnvLogic.CORE_GUEST_PATH;
            String sub = MirrorLogic.mapGuestNixSubpath(SharedNixStore.readSharedGcRoot(ctx, CoreEnvLogic.GCROOT_NAME));
            hostBin = new File(SharedNixStore.sharedNixDir(ctx), sub + "/bin");
        } else if (SharedNixStore.seedDir(ctx).isDirectory()) {
            root = CoreEnvLogic.SEED_GUEST_PATH;
            hostBin = new File(SharedNixStore.seedDir(ctx), "bin");
        } else {
            return;
        }
        for (Map.Entry<String, String> e : CoreEnvLogic.extraLinks().entrySet()) {
            linkIfChanged(new File(rootfs, e.getKey().substring(1)), root + "/" + e.getValue());
        }
        String[] names = hostBin.list();
        if (names == null) return;
        Set<String> linked = new HashSet<>();
        File usrBin = new File(rootfs, "usr/bin");
        for (String name : names) {
            if (!CoreEnvLogic.isUsrBinLinkName(name)) continue;
            linked.add(name);
            linkIfChanged(new File(usrBin, name), root + "/bin/" + name);
        }
        String[] present = usrBin.list();
        if (present == null) return;
        for (String name : present) {
            File link = new File(usrBin, name);
            if (!linked.contains(name) && CoreEnvLogic.isManagedLinkTarget(PosixFs.readlinkOrNull(link))) {
                PosixFs.removeIfFileOrSymlink(link);
            }
        }
    }

    private static void linkIfChanged(File link, String target) {
        if (!target.equals(PosixFs.readlinkOrNull(link))) PosixFs.replaceSymlink(link, target);
    }

    /** First guest path that resolves to a file, or the first one when none does. */
    private static String firstExisting(File rootfs, String... guestPaths) {
        for (String g : guestPaths) {
            File f = GuestPathResolver.resolveGuestPath(rootfs, g);
            if (f != null && f.isFile()) return g;
        }
        return guestPaths[0];
    }

    private static void syncRuntimeToolLink(File rootfs, String guestLinkPath,
                                            String runtimeTarget, String fallbackTarget) {
        File link = new File(rootfs, guestLinkPath.substring(1));
        boolean linkExists = false;
        String currentTarget = null;
        try {
            int mode = Os.lstat(link.getPath()).st_mode;
            linkExists = true;
            if (OsConstants.S_ISLNK(mode)) {
                currentTarget = PosixFs.readlinkOrNull(link);
            } else if (!OsConstants.S_ISREG(mode)) {
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        } catch (Throwable t) {
            return;
        }
        File rtFile = GuestPathResolver.resolveGuestPath(rootfs, runtimeTarget);
        boolean hasRuntimeTool = rtFile != null && rtFile.isFile();
        boolean currentBroken = false;
        if (!hasRuntimeTool && currentTarget != null) {
            File curResolved = GuestPathResolver.resolveGuestPath(rootfs, guestLinkPath);
            currentBroken = curResolved == null || !curResolved.isFile();
        }
        boolean hasFallback = false;
        if (!hasRuntimeTool && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            File fbFile = GuestPathResolver.resolveGuestPath(rootfs, fallbackTarget);
            hasFallback = fbFile != null && fbFile.isFile();
        }
        String action = MirrorLogic.chooseRuntimeToolLink(
            hasRuntimeTool, runtimeTarget, InstanceProvisioner.RUNTIME_STATE + "/",
            linkExists, currentTarget, currentBroken,
            hasFallback, fallbackTarget);
        if (action == null) return;
        if (action.isEmpty()) {
            PosixFs.removeIfFileOrSymlink(link);
        } else {
            PosixFs.replaceFileWithSymlinkAtomic(link, action);
        }
    }

    private static void syncOpenGlDriverLink(File rootfs) {
        try {
            File link = new File(rootfs, InstanceProvisioner.OPENGL_DRIVER_LINK.substring(1));
            File target = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.OPENGL_DRIVER_STATE);
            if (target == null || !target.exists()) {
                if (InstanceProvisioner.OPENGL_DRIVER_STATE.equals(PosixFs.readlinkOrNull(link))) {
                    PosixFs.removeIfFileOrSymlink(link);
                }
                return;
            }
            try {
                Os.lstat(link.getPath());
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            Os.symlink(InstanceProvisioner.OPENGL_DRIVER_STATE, link.getPath());
        } catch (Throwable ignored) {}
    }

    /**
     * Validates or creates the single non-root user entry mapped to the host Android UID/GID
     * (no password; returns {@code false} if {@code username} is invalid or collides in passwd/group).
     */
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        if (username == null || username.isEmpty()) return true;
        String clean = GuestConfigLogic.sanitizeUsername(username);
        if (clean.isEmpty()) return false;
        try {
            File etc = new File(rootfs, "etc");
            File passwdFile = new File(etc, "passwd");
            File groupFile = new File(etc, "group");
            String curPasswd = passwdFile.isFile()
                ? new String(Files.readAllBytes(passwdFile.toPath()), StandardCharsets.UTF_8) : "";
            String curGroup = groupFile.isFile()
                ? new String(Files.readAllBytes(groupFile.toPath()), StandardCharsets.UTF_8) : "";
            int uid = Os.getuid();
            int gid = Os.getgid();
            String safeShell = (shell != null && shell.startsWith("/") && shell.indexOf(':') < 0
                && shell.indexOf('\n') < 0 && shell.indexOf('\r') < 0) ? shell : "/bin/sh";
            String newPasswd = GuestConfigLogic.upsertIdEntry(curPasswd, clean, uid,
                clean + ":x:" + uid + ":" + gid + "::/home/" + clean + ":" + safeShell);
            String newGroup = GuestConfigLogic.upsertIdEntry(curGroup, clean, gid,
                clean + ":x:" + gid + ":");
            if (newPasswd == null || newGroup == null) return false;
            if (!write) return true;
            etc.mkdirs();
            PosixFs.writeTextIfChanged(passwdFile, newPasswd);
            PosixFs.writeTextIfChanged(groupFile, newGroup);
            try {
                Os.chmod(passwdFile.getPath(), 0644);
                Os.chmod(groupFile.getPath(), 0644);
            } catch (Throwable ignored) {}
            /* Keep /root traversable so non-root users can read /root/.local/state/oronix. */
            File rootDir = new File(rootfs, "root");
            if (rootDir.isDirectory()) {
                try { Os.chmod(rootDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            File homeBase = new File(rootfs, "home");
            File home = new File(homeBase, clean);
            home.mkdirs();
            try {
                Os.chmod(homeBase.getPath(), 0755);
                Os.chmod(home.getPath(), 0755);
            } catch (Throwable ignored) {}
            File bashrc = new File(home, ".bashrc");
            if (!bashrc.exists()) {
                PosixFs.writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[\\u@nix \\w]$ '\n");
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void syncGuestBaseFiles(File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                PosixFs.writeTextIfChanged(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            File fontsDir = new File(etc, "fonts");
            if (!PosixFs.isSymlink(fontsDir)) {
                fontsDir.mkdirs();
                PosixFs.writeTextIfChanged(new File(fontsDir, "oronix-fonts.conf"), DEFAULT_FONTS_CONF_XML);
            }
            syncGuestOsRelease(rootfs, etc);
            syncApplicationsMenu(rootfs, etc);
            syncDbusSessionConf(rootfs, etc);
            syncAlsaConf(rootfs, etc);
        } catch (Throwable ignored) {}
    }

    private static void syncGuestOsRelease(File rootfs, File etc) {
        try {
            File osRelease = new File(etc, "os-release");
            byte[] want = MirrorLogic.GUEST_OS_RELEASE.getBytes(StandardCharsets.UTF_8);
            boolean existsReg = false;
            boolean skipWrite = false;
            int existingMode = -1;
            long existingSize = -1L;
            try {
                StructStat st = Os.lstat(osRelease.getPath());
                if (OsConstants.S_ISREG(st.st_mode)) {
                    existsReg = true;
                    existingMode = st.st_mode & 0777;
                    existingSize = st.st_size;
                } else if (!OsConstants.S_ISLNK(st.st_mode)) {
                    skipWrite = true;
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) skipWrite = true;
            }
            if (!skipWrite) {
                boolean unchanged = false;
                if (existsReg && existingSize == want.length) {
                    byte[] cur = Files.readAllBytes(osRelease.toPath());
                    unchanged = java.util.Arrays.equals(cur, want);
                }
                if (unchanged) {
                    if (existingMode != 0644) {
                        try { Os.chmod(osRelease.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                } else {
                    File tmp = new File(etc, ".os-release.oronix."
                        + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
                    boolean created = false;
                    try {
                        try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                            created = true;
                            out.write(want);
                        }
                        try { Os.chmod(tmp.getPath(), 0644); } catch (Throwable ignored) {}
                        Os.rename(tmp.getPath(), osRelease.getPath());
                    } catch (Throwable ignored) {
                        if (created) PosixFs.removeIfFileOrSymlink(tmp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        File usr = new File(rootfs, "usr");
        File usrLib = new File(usr, "lib");
        if (!PosixFs.isSymlink(usr) && !PosixFs.isSymlink(usrLib)) {
            PosixFs.removeIfFileOrSymlink(new File(usrLib, "os-release"));
        }
    }

    private static void syncApplicationsMenu(File rootfs, File etc) {
        try {
            File xdgDir = new File(etc, "xdg");
            if (PosixFs.isSymlink(xdgDir) || (xdgDir.exists() && !xdgDir.isDirectory())) return;
            File menusDir = new File(xdgDir, "menus");
            if (PosixFs.isSymlink(menusDir) || (menusDir.exists() && !menusDir.isDirectory())) return;
            File menuFile = new File(menusDir, "applications.menu");
            String existing = null;
            if (PosixFs.existsLstat(menuFile)) {
                if (PosixFs.isSymlink(menuFile) || !menuFile.isFile() || menuFile.length() > 65536) return;
                existing = new String(Files.readAllBytes(menuFile.toPath()), StandardCharsets.UTF_8);
            }
            /* Once managed $GC/config ships xdg/menus/applications.menu, drop our legacy managed /etc copy. */
            File managedCfgMenu = GuestPathResolver.resolveGuestPath(
                rootfs, InstanceProvisioner.CONFIG_STATE + "/xdg/menus/applications.menu");
            if (managedCfgMenu != null && managedCfgMenu.isFile()) {
                if (existing != null && existing.contains(GuestConfigLogic.MANAGED_MENU_MARKER)) {
                    PosixFs.removeIfFileOrSymlink(menuFile);
                    invalidateKsycocaCaches(rootfs);
                }
                return;
            }
            if (!GuestConfigLogic.shouldWriteManagedFile(
                    existing, GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML, GuestConfigLogic.MANAGED_MENU_MARKER)) {
                return;
            }
            if (!xdgDir.exists()) {
                xdgDir.mkdirs();
                try { Os.chmod(xdgDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            if (!menusDir.exists()) {
                menusDir.mkdirs();
                try { Os.chmod(menusDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            PosixFs.writeTextIfChanged(menuFile, GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML);
            try { Os.chmod(menuFile.getPath(), 0644); } catch (Throwable ignored) {}
            /* KSycocaPrivate::needsRebuild() does not notice newly added menus, so drop stale caches. */
            invalidateKsycocaCaches(rootfs);
        } catch (Throwable ignored) {}
    }

    private static void invalidateKsycocaCaches(File rootfs) {
        File rootDir = new File(rootfs, "root");
        if (!PosixFs.isSymlink(rootDir) && rootDir.isDirectory()) {
            deleteKsycocaInCacheDir(new File(rootDir, ".cache"));
        }
        File homeDir = new File(rootfs, "home");
        if (PosixFs.isSymlink(homeDir) || !homeDir.isDirectory()) return;
        File[] users = homeDir.listFiles();
        if (users == null) return;
        for (File userDir : users) {
            if (userDir == null || PosixFs.isSymlink(userDir) || !userDir.isDirectory()) continue;
            deleteKsycocaInCacheDir(new File(userDir, ".cache"));
        }
    }

    private static void deleteKsycocaInCacheDir(File cacheDir) {
        try {
            if (cacheDir == null || PosixFs.isSymlink(cacheDir) || !cacheDir.isDirectory()) return;
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File f : entries) {
                try {
                    if (f != null && f.getName().startsWith("ksycoca6_") && !PosixFs.isSymlink(f) && f.isFile()) {
                        f.delete();
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void syncAlsaConf(File rootfs, File etc) throws IOException {
        String pcmLib = null;
        String ctlLib = null;
        for (String dir : ALSA_PLUGIN_DIR_CANDIDATES) {
            String pcmCand = dir + "/libasound_module_pcm_pulse.so";
            File f = GuestPathResolver.resolveGuestPath(rootfs, pcmCand);
            if (f != null && f.isFile()) {
                pcmLib = pcmCand;
                String ctlCand = dir + "/libasound_module_ctl_pulse.so";
                File cf = GuestPathResolver.resolveGuestPath(rootfs, ctlCand);
                if (cf != null && cf.isFile()) ctlLib = ctlCand;
                break;
            }
        }
        if (pcmLib == null) return;
        String conf = MirrorLogic.buildAlsaConf(pcmLib, ctlLib);
        if (conf.isEmpty()) return;
        File dst = new File(etc, "asound.conf");
        if (PosixFs.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        PosixFs.writeTextIfChanged(dst, conf);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncDbusSessionConf(File rootfs, File etc) throws IOException {
        File src = null;
        for (String cand : DBUS_CONF_CANDIDATES) {
            File f = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) { src = f; break; }
        }
        if (src == null) return;
        String raw = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        String stripped = MirrorLogic.stripDbusSelfInclude(raw);
        if (stripped.isEmpty()) return;
        File dbusDir = new File(etc, "dbus-1");
        if (PosixFs.isSymlink(dbusDir)) {
            try { Os.remove(dbusDir.getPath()); } catch (Throwable ignored) {}
        }
        dbusDir.mkdirs();
        File dst = new File(dbusDir, "session.conf");
        if (PosixFs.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        PosixFs.writeTextIfChanged(dst, stripped);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, boolean disableAppSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-compat.sh");
            String body = GuestConfigLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
            if (!body.isEmpty()) PosixFs.writeTextIfChanged(pf, body);
            else pf.delete();
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            PosixFs.writeTextIfChanged(new File(profDir, "oronix-portal.sh"), GuestConfigLogic.buildPortalProfile());
            /* Only appends /run/oronix/usb-tools to PATH when companion USB tools are bind-mounted. */
            PosixFs.writeTextIfChanged(new File(profDir, "oronix-usb-tools.sh"), GuestConfigLogic.buildUsbToolsProfile());
            /* Only appends /run/oronix/api-tools to PATH when companion API tools are bind-mounted. */
            PosixFs.writeTextIfChanged(new File(profDir, "oronix-api-tools.sh"), GuestConfigLogic.buildApiToolsProfile());
        } catch (Throwable ignored) {}
    }

    private static void syncInstanceEnv(String extraEnv, File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) return;
            File oronixDir = new File(etc, "oronix");
            if (PosixFs.isSymlink(oronixDir) || (oronixDir.exists() && !oronixDir.isDirectory())) return;
            File dst = new File(oronixDir, "instance-env.sh");
            String script = GuestConfigLogic.renderInstanceEnvScript(extraEnv);
            if (script.isEmpty()) {
                if (PosixFs.existsLstat(dst) && !dst.isDirectory()) {
                    PosixFs.removeIfFileOrSymlink(dst);
                }
                return;
            }
            if (!etc.exists()) {
                etc.mkdirs();
                try { Os.chmod(etc.getPath(), 0755); } catch (Throwable ignored) {}
            }
            if (!oronixDir.exists()) {
                oronixDir.mkdirs();
                try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            byte[] want = script.getBytes(StandardCharsets.UTF_8);
            try {
                StructStat st = Os.lstat(dst.getPath());
                if (OsConstants.S_ISREG(st.st_mode) && st.st_size == want.length) {
                    byte[] cur = Files.readAllBytes(dst.toPath());
                    if (java.util.Arrays.equals(cur, want)) {
                        if ((st.st_mode & 0777) != 0644) {
                            try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
                        }
                        return;
                    }
                } else if (!OsConstants.S_ISREG(st.st_mode) && !OsConstants.S_ISLNK(st.st_mode)) {
                    return;
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            File tmp = new File(oronixDir, ".instance-env.sh.oronix."
                + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
            boolean created = false;
            try {
                try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    created = true;
                    out.write(want);
                }
                try { Os.chmod(tmp.getPath(), 0644); } catch (Throwable ignored) {}
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (Throwable ignored) {
                if (created) PosixFs.removeIfFileOrSymlink(tmp);
            }
        } catch (Throwable ignored) {}
    }

    static void syncPackageMirrors(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        syncNixMirrorConf(ctx, inst);
        syncGuestGithubToken(ctx, inst);
        syncLoginProfileScript(ctx, inst);
    }

    private static void syncNixMirrorConf(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        String instId = inst.id != null ? inst.id : "";
        try {
            if (DistroPrefs.isManualMirror(ctx, inst)) return;
            MirrorLogic.MirrorSpec m = DistroPrefs.effectiveMirror(ctx, inst);
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) {
                logFsSyncWarn(instId, "Skipped /etc/nix/nix.conf: /etc is not a directory", null);
                return;
            }
            File nixDir = new File(etc, "nix");
            if (PosixFs.isSymlink(nixDir) || (nixDir.exists() && !nixDir.isDirectory())) {
                logFsSyncWarn(instId, "Skipped /etc/nix/nix.conf: /etc/nix is not a directory", null);
                return;
            }
            if (!nixDir.exists() && !nixDir.mkdirs() && !nixDir.isDirectory()) {
                logFsSyncWarn(instId, "Failed to create /etc/nix directory", null);
                return;
            }
            PosixFs.writePrivateTextIfChanged(new File(nixDir, "nix.conf"),
                MirrorLogic.buildNixConf(m, PrefsStore.getExtraCaches(ctx)), 0644);
        } catch (Throwable t) {
            logFsSyncWarn(instId, "Failed to sync /etc/nix/nix.conf", t);
        }
    }

    /**
     * Ensures {@code /etc/profile.d/zz-oronix-nix.sh} (mode {@code 0644}) and {@code /root/.bashrc}
     * are present independently of {@code nix.conf} and token sync.
     */
    public static void syncLoginProfileScript(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        String instId = inst.id != null ? inst.id : "";
        try {
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) {
                logFsSyncWarn(instId, "Skipped /etc/profile.d/zz-oronix-nix.sh: /etc is not a directory", null);
            } else if (!etc.exists() && !etc.mkdirs() && !etc.isDirectory()) {
                logFsSyncWarn(instId, "Failed to create /etc directory", null);
            } else {
                try {
                    StructStat est = Os.lstat(etc.getPath());
                    if ((est.st_mode & 0555) != 0555) {
                        Os.chmod(etc.getPath(), 0755);
                    }
                } catch (Throwable et) {
                    logFsSyncWarn(instId, "Failed to chmod 0755 /etc", et);
                }
                File profDir = new File(etc, "profile.d");
                if (PosixFs.isSymlink(profDir) || (profDir.exists() && !profDir.isDirectory())) {
                    logFsSyncWarn(instId, "Skipped /etc/profile.d/zz-oronix-nix.sh: /etc/profile.d is not a directory", null);
                } else if (!profDir.exists() && !profDir.mkdirs() && !profDir.isDirectory()) {
                    logFsSyncWarn(instId, "Failed to create /etc/profile.d directory", null);
                } else {
                    try {
                        StructStat pst = Os.lstat(profDir.getPath());
                        if ((pst.st_mode & 0777) != 0755) {
                            Os.chmod(profDir.getPath(), 0755);
                        }
                    } catch (Throwable pt) {
                        logFsSyncWarn(instId, "Failed to chmod 0755 /etc/profile.d", pt);
                    }
                    String body;
                    try {
                        body = GuestScriptAssets.load("tpl/zz-oronix-nix.sh");
                    } catch (IllegalStateException notInit) {
                        if (ctx == null) throw notInit;
                        GuestScriptSync.init(ctx);
                        body = GuestScriptAssets.load("tpl/zz-oronix-nix.sh");
                    }
                    File zzFile = new File(profDir, "zz-oronix-nix.sh");
                    try {
                        StructStat zst = Os.lstat(zzFile.getPath());
                        if (OsConstants.S_ISREG(zst.st_mode) && (zst.st_mode & 0400) == 0) {
                            Os.chmod(zzFile.getPath(), 0644);
                        }
                    } catch (ErrnoException e) {
                        if (e.errno != OsConstants.ENOENT) throw e;
                    }
                    PosixFs.writePrivateTextIfChanged(zzFile, body, 0644);
                }
            }
        } catch (Throwable t) {
            logFsSyncWarn(instId, "Failed to sync /etc/profile.d/zz-oronix-nix.sh", t);
        }

        try {
            File rootDir = new File(rootfs, "root");
            if (!PosixFs.isSymlink(rootDir)) {
                if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory()) {
                    logFsSyncWarn(instId, "Failed to create /root directory for .bashrc", null);
                } else if (rootDir.isDirectory()) {
                    File bashrc = new File(rootDir, ".bashrc");
                    if (!PosixFs.existsLstat(bashrc)) {
                        PosixFs.writePrivateTextIfChanged(bashrc,
                            "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n", 0644);
                    }
                }
            }
        } catch (Throwable t) {
            logFsSyncWarn(instId, "Failed to ensure /root/.bashrc", t);
        }
    }

    private static void syncGuestGithubToken(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        String instId = inst.id != null ? inst.id : "";
        try {
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) {
                logFsSyncWarn(instId, "Skipped /etc/nix/oronix-access-tokens.conf: /etc is not a directory", null);
                return;
            }
            File nixDir = new File(etc, "nix");
            if (PosixFs.isSymlink(nixDir) || (nixDir.exists() && !nixDir.isDirectory())) {
                logFsSyncWarn(instId, "Skipped /etc/nix/oronix-access-tokens.conf: /etc/nix is not a directory", null);
                return;
            }
            File tokFile = new File(nixDir, "oronix-access-tokens.conf");
            String body = MirrorLogic.buildNixAccessTokensConf(PrefsStore.getGithubToken(ctx));
            if (body.isEmpty()) {
                PosixFs.removeIfFileOrSymlink(tokFile);
            } else {
                if (!etc.exists() && !etc.mkdirs() && !etc.isDirectory()) {
                    logFsSyncWarn(instId, "Failed to create /etc directory for access-tokens", null);
                    return;
                }
                if (!nixDir.exists() && !nixDir.mkdirs() && !nixDir.isDirectory()) {
                    logFsSyncWarn(instId, "Failed to create /etc/nix directory for access-tokens", null);
                    return;
                }
                PosixFs.writePrivateTextIfChanged(tokFile, body, 0600);
            }
        } catch (Throwable t) {
            logFsSyncWarn(instId, "Failed to sync /etc/nix/oronix-access-tokens.conf", t);
        }
    }

    private static void syncGuestProxy(String p, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "oronix-proxy.sh");
        try {
            if (p == null || p.isEmpty()) {
                pf.delete();
            } else {
                String url = GuestConfigLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                PosixFs.writeTextIfChanged(pf,
                    "export http_proxy=" + url + "\n"
                    + "export https_proxy=" + url + "\n"
                    + "export HTTP_PROXY=" + url + "\n"
                    + "export HTTPS_PROXY=" + url + "\n"
                    + "export NO_PROXY='127.0.0.1,localhost'\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestLocale(String lang, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-locale.sh");
            String body = GuestConfigLogic.buildLocaleProfile(lang);
            if (body.isEmpty()) {
                body = GuestConfigLogic.buildDefaultLocaleProfile(InstanceProvisioner.RUNTIME_STATE);
            }
            PosixFs.writeTextIfChanged(pf, body);
            try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** Aligns guest /usr/share/zoneinfo, /etc/localtime, /etc/timezone, and TZ with Android's current timezone. */
    public static void syncGuestTimezone(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        try {
            if (ctx != null) SharedNixStore.sharedNixDir(ctx);
            TimeZone tz = TimeZone.getDefault();
            String tzId = GuestConfigLogic.sanitizeTimezone(tz.getID());
            String zoneinfoGuest = null;
            for (String cand : ZONEINFO_DIR_CANDIDATES) {
                File d = GuestPathResolver.resolveGuestPath(rootfs, cand);
                if (d != null && d.isDirectory()) {
                    zoneinfoGuest = cand;
                    break;
                }
            }
            File etc = new File(rootfs, "etc");
            File profDir = new File(etc, "profile.d");
            profDir.mkdirs();
            File localtime = new File(etc, "localtime");
            File timezoneFile = new File(etc, "timezone");
            File profFile = new File(profDir, "oronix-tz.sh");

            String effectiveZoneDir = zoneinfoGuest;
            boolean hasZoneFile = false;
            if (zoneinfoGuest != null) {
                if (!"/usr/share/zoneinfo".equals(zoneinfoGuest)) {
                    File usrZone = new File(rootfs, "usr/share/zoneinfo");
                    if (!PosixFs.existsLstat(usrZone) || PosixFs.isSymlink(usrZone)) {
                        if (!zoneinfoGuest.equals(PosixFs.readlinkOrNull(usrZone))) {
                            PosixFs.replaceSymlink(usrZone, zoneinfoGuest);
                        }
                        effectiveZoneDir = "/usr/share/zoneinfo";
                    }
                }
                if (!tzId.isEmpty()) {
                    File zf = GuestPathResolver.resolveGuestPath(rootfs, zoneinfoGuest + "/" + tzId);
                    hasZoneFile = zf != null && zf.isFile();
                }
            }

            if (hasZoneFile) {
                String ltTarget = effectiveZoneDir + "/" + tzId;
                if (!ltTarget.equals(PosixFs.readlinkOrNull(localtime))) {
                    PosixFs.replaceSymlink(localtime, ltTarget);
                }
                PosixFs.writeTextIfChanged(timezoneFile, tzId + "\n");
                try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                String body = GuestConfigLogic.buildTimezoneProfile(tzId, effectiveZoneDir);
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            } else {
                if (PosixFs.isSymlink(localtime)) {
                    try { Os.remove(localtime.getPath()); } catch (Throwable ignored) {}
                }
                if (!tzId.isEmpty()) {
                    PosixFs.writeTextIfChanged(timezoneFile, tzId + "\n");
                    try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
                String posix = GuestConfigLogic.posixTzForOffsetMs(tz.getOffset(System.currentTimeMillis()));
                String body = GuestConfigLogic.buildTimezoneProfile(posix, "");
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String rawIcd, boolean customIcd, boolean zink,
                                     Map<String, String> extraSafeGpuEnv, Instance inst, File rootfs) {
        String normIcd = GuestConfigLogic.normalizeVkIcdSpec(rawIcd);
        String icd = normIcd != null ? normIcd : "";
        /* Sections 3, 4, and 5 cannot check /run/user/0/wl-dmabuf dynamically, so ONLY populate
         * them for explicit user customIcd; for ALL managed GPU configs pass "" so stale symlinks
         * and managed sshd/environment blocks are actively removed (eliminates Mate 30 wl-dmabuf leak). */
        String ungatedIcd = customIcd ? icd : "";

        /* 1. Login profile (/etc/profile.d/oronix-gpu.sh) — only layer exporting LD_PRELOAD / Zink / quirk env. */
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-gpu.sh");
            if (icd.isEmpty()) {
                PosixFs.removeIfFileOrSymlink(pf);
            } else {
                boolean hasEglVendor = false;
                boolean hasDriDir = false;
                if (zink) {
                    File eglVendor = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.EGL_MESA_VENDOR);
                    hasEglVendor = eglVendor != null && eglVendor.isFile();
                    File driDir = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DRI_DRIVERS_DIR);
                    hasDriDir = driDir != null && driDir.isDirectory();
                }
                String body = GuestConfigLogic.buildGpuProfile(
                    icd, zink, hasEglVendor, hasDriDir, customIcd, extraSafeGpuEnv);
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(pf, body);
                    try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
                } else {
                    PosixFs.removeIfFileOrSymlink(pf);
                }
            }
        } catch (Throwable ignored) {}

        /* 2. Host-side spawn hint (<rootfs>/etc/oronix/vk-icd + optional vk-icd-custom marker)
         * read by ptybridge before fork(). Managed ICDs are gated on <rtDir>/wl-dmabuf; custom
         * user vkIcd overrides remain active even without wl-dmabuf. */
        try {
            File oronixDir = new File(rootfs, "etc/oronix");
            if (!PosixFs.isSymlink(oronixDir) && (!oronixDir.exists() || oronixDir.isDirectory())) {
                File vkIcdFile = new File(oronixDir, "vk-icd");
                File vkIcdCustomFile = new File(oronixDir, "vk-icd-custom");
                if (icd.isEmpty()) {
                    PosixFs.removeIfFileOrSymlink(vkIcdFile);
                    PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                } else {
                    if (!oronixDir.exists()) {
                        oronixDir.mkdirs();
                        try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    if (PosixFs.isSymlink(vkIcdFile)) PosixFs.removeIfFileOrSymlink(vkIcdFile);
                    PosixFs.writeTextIfChanged(vkIcdFile, icd + "\n");
                    try { Os.chmod(vkIcdFile.getPath(), 0644); } catch (Throwable ignored) {}
                    if (customIcd) {
                        if (PosixFs.isSymlink(vkIcdCustomFile)) PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                        PosixFs.writeTextIfChanged(vkIcdCustomFile, "1\n");
                        try { Os.chmod(vkIcdCustomFile.getPath(), 0644); } catch (Throwable ignored) {}
                    } else {
                        PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 3. System Vulkan ICD symlinks (<rootfs>/etc/vulkan/icd.d/00-oronix-<idx>.json): customIcd only. */
        try {
            File vkDir = new File(rootfs, "etc/vulkan");
            File icdDir = new File(vkDir, "icd.d");
            if (!PosixFs.isSymlink(vkDir) && (!vkDir.exists() || vkDir.isDirectory())
                    && !PosixFs.isSymlink(icdDir) && (!icdDir.exists() || icdDir.isDirectory())) {
                Set<String> keep = new HashSet<>();
                if (!ungatedIcd.isEmpty()) {
                    if (!vkDir.exists()) {
                        vkDir.mkdirs();
                        try { Os.chmod(vkDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    if (!icdDir.exists()) {
                        icdDir.mkdirs();
                        try { Os.chmod(icdDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    String[] parts = ungatedIcd.split(":");
                    int idx = 0;
                    for (String part : parts) {
                        if (part.isEmpty() || !part.startsWith("/")) continue;
                        String name = "00-oronix-" + idx + ".json";
                        idx++;
                        keep.add(name);
                        File link = new File(icdDir, name);
                        if (!PosixFs.existsLstat(link)) {
                            PosixFs.replaceSymlink(link, part);
                        } else if (PosixFs.isSymlink(link) && !part.equals(PosixFs.readlinkOrNull(link))) {
                            PosixFs.replaceSymlink(link, part);
                        }
                    }
                }
                if (icdDir.isDirectory() && !PosixFs.isSymlink(icdDir)) {
                    File[] entries = icdDir.listFiles();
                    if (entries != null) {
                        for (File e : entries) {
                            String n = e.getName();
                            if (n.startsWith("00-oronix-") && n.endsWith(".json")
                                    && !keep.contains(n) && PosixFs.isSymlink(e)) {
                                try { Os.remove(e.getPath()); } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 4. OpenSSH drop-in (<rootfs>/etc/ssh/sshd_config.d/90-oronix.conf), zero LD_PRELOAD/Zink; ICD customIcd only. */
        try {
            File sshDir = new File(rootfs, "etc/ssh");
            File sshdDropIn = new File(sshDir, "sshd_config.d");
            if (!PosixFs.isSymlink(sshDir) && (!sshDir.exists() || sshDir.isDirectory())
                    && !PosixFs.isSymlink(sshdDropIn) && (!sshdDropIn.exists() || sshdDropIn.isDirectory())) {
                File confFile = new File(sshdDropIn, "90-oronix.conf");
                String existing = null;
                boolean canCheck = true;
                if (PosixFs.existsLstat(confFile)) {
                    if (PosixFs.isSymlink(confFile) || !confFile.isFile() || confFile.length() > 65536) {
                        canCheck = false;
                    } else {
                        existing = new String(Files.readAllBytes(confFile.toPath()), StandardCharsets.UTF_8);
                    }
                }
                if (canCheck) {
                    String home = inst != null ? inst.effectiveHome() : "/root";
                    String desired = GuestConfigLogic.buildSshdGpuConf(ungatedIcd, home);
                    if (GuestConfigLogic.shouldWriteManagedFile(existing, desired, GuestConfigLogic.MANAGED_SH_MARKER)) {
                        if (!sshDir.exists()) {
                            sshDir.mkdirs();
                            try { Os.chmod(sshDir.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        if (!sshdDropIn.exists()) {
                            sshdDropIn.mkdirs();
                            try { Os.chmod(sshdDropIn.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        PosixFs.writeTextIfChanged(confFile, desired);
                        try { Os.chmod(confFile.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 5. Managed block inside <rootfs>/etc/environment, zero LD_PRELOAD/Zink; ICD customIcd only. */
        try {
            File etc = new File(rootfs, "etc");
            File envFile = new File(etc, "environment");
            if (!PosixFs.isSymlink(envFile)) {
                boolean exists = PosixFs.existsLstat(envFile);
                if (!exists || (envFile.isFile() && envFile.length() <= 65536)) {
                    String existing = exists
                        ? new String(Files.readAllBytes(envFile.toPath()), StandardCharsets.UTF_8) : "";
                    String updated = GuestConfigLogic.updateManagedEnvBlock(existing, ungatedIcd);
                    if ((exists && !updated.equals(existing)) || (!exists && !updated.isEmpty())) {
                        etc.mkdirs();
                        PosixFs.writeTextIfChanged(envFile, updated);
                        try { Os.chmod(envFile.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncResolvConf(Context ctx, File rootfs) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                LinkProperties lp = net != null ? cm.getLinkProperties(net) : null;
                if (lp != null) {
                    for (InetAddress addr : lp.getDnsServers()) {
                        if (addr instanceof Inet4Address) {
                            sb.append("nameserver ").append(addr.getHostAddress()).append('\n');
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (sb.length() == 0) sb.append("nameserver 223.5.5.5\nnameserver 8.8.8.8\n");
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File rc = new File(etc, "resolv.conf");
            if (PosixFs.isSymlink(rc)) {
                try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            }
            PosixFs.writeTextIfChanged(rc, sb.toString());
        } catch (Throwable ignored) {}
    }
}
