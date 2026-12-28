package today.honkai.oronix.distro;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestScriptAssets;
import today.honkai.oronix.core.MirrorLogic;

public final class DesktopEntryLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    /** The packages channel compat.json the launch-script checks run against. */
    private static final String CHANNEL_COMPAT = "{\"env\":{"
        + "\"mscore\":{\"MU_QT_QPA_PLATFORM\":\"wayland;xcb\"},\"wordcraft\":{\"WORDCRAFT_WAYLAND\":\"1\"}},\"recipes\":{"
        + "\"electron\":[\"code\",\"code-oss\",\"code-insiders\",\"codium\",\"vscodium\",\"cursor\",\"windsurf\",\"electron\",\"chromium\",\"google-chrome\",\"google-chrome-stable\",\"brave\",\"brave-browser\",\"obsidian\",\"discord\",\"slack\",\"element-desktop\",\"signal-desktop\",\"spotify\",\"vesktop\",\"paseo-desktop\"],"
        + "\"firefox\":[\"firefox\",\"firefox-esr\",\"firefox-developer-edition\",\"firefox-nightly\",\"librewolf\",\"waterfox\",\"thunderbird\",\"zen\",\"zen-bin\",\"floorp\"],"
        + "\"paseo\":[\"paseo\",\"paseo-desktop\"],"
        + "\"vscode\":[\"code\",\"code-oss\",\"code-insiders\",\"codium\",\"vscodium\",\"cursor\",\"windsurf\"],"
        + "\"wine\":[\"wine\",\"wine64\",\"oronix-wine\",\"winecfg\",\"wineboot\",\"wineconsole\",\"box64\",\"oronix-box64\",\"explorer.exe\",\"regedit\",\"msiexec\",\"winefile\",\"notepad\"],"
        + "\"x11\":[\"wps\",\"et\",\"wpp\",\"wpspdf\",\"wpsoffice\",\"wps-office-wps\",\"wps-office-et\",\"wps-office-wpp\",\"wps-office-pdf\",\"wps-office-prometheus\"],"
        + "\"zed\":[\"zed\",\"zeditor\",\"zed-editor\",\"zed-preview\",\"dev.zed.zed\",\"dev.zed.zed-preview\"]}}";

    private static AppCompatLogic.Rules channelRules() {
        try {
            return AppCompatLogic.parse(new ByteArrayInputStream(CHANNEL_COMPAT.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static void main(String[] args) {
        DesktopEntryLogic.setActiveRules(channelRules());
        /* 1. Multi-section .desktop must stop at [Desktop Action ...] and prefer zh_CN */
        String ff = "[Desktop Entry]\n"
            + "Type=Application\n"
            + "Name=Firefox\n"
            + "Name[zh_CN]=火狐浏览器\n"
            + "Exec=/usr/lib/firefox/firefox %u\n"
            + "Icon=firefox\n"
            + "StartupWMClass=firefox\n"
            + "Terminal=false\n"
            + "[Desktop Action new-window]\n"
            + "Name=New Window\n"
            + "Exec=/usr/lib/firefox/firefox --new-window %u\n";
        DesktopEntryLogic.ParsedEntry e = DesktopEntryLogic.parseDesktopEntry(ff, Locale.SIMPLIFIED_CHINESE);
        check(e != null, "firefox parsed");
        check("火狐浏览器".equals(e.name), "localized zh_CN name: " + e.name);
        check("/usr/lib/firefox/firefox".equals(e.execClean), "stripped %u: " + e.execClean);
        check("firefox".equals(e.execBase), "execBase: " + e.execBase);
        check(!e.terminal && !e.noDisplay, "flags");

        /* 2. mpv trailing -- and quoted field codes */
        String mpv = "[Desktop Entry]\nType=Application\nName=mpv\nExec=mpv --player-operation-mode=pseudo-gui -- %U\n";
        DesktopEntryLogic.ParsedEntry me = DesktopEntryLogic.parseDesktopEntry(mpv, Locale.US);
        check("mpv --player-operation-mode=pseudo-gui --".equals(me.execClean), "mpv exec: " + me.execClean);
        String mpvScript = DesktopEntryLogic.buildLaunchScript(
            me.execClean, me.execBase, "mpv", "mpv.desktop", "", true, true, true, "--fs", "FOO=a'b\n1BAD=x\n");
        check(mpvScript.contains("export GLYCIN_DISABLE_SANDBOX='i-know-the-risks'"), "glycin set");
        check(mpvScript.contains("export ELECTRON_DISABLE_SANDBOX=1"), "electron sandbox env set when compatSandbox on");
        check(mpvScript.contains("export QTWEBENGINE_DISABLE_SANDBOX=1"), "qtwebengine sandbox env set when compatSandbox on");
        check(mpvScript.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1"), "webkit sandbox env set when compatSandbox on");
        check(mpvScript.contains("export ORONIX_NO_SANDBOX=1"), "oronix no-sandbox env set when compatSandbox on");
        check(!mpvScript.contains("MOZ_DISABLE"), "mpv has no moz flags");
        check(mpvScript.contains("export FOO='a'\\''b'"), "quoted env: " + mpvScript);
        check(!mpvScript.contains("1BAD"), "invalid env key ignored");
        check(mpvScript.endsWith("exec mpv --player-operation-mode=pseudo-gui --fs --"), "arg before --: " + mpvScript);
        check(mpvScript.contains("export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\""),
            "launch script exports SDL_JOYSTICK_DISABLE_UDEV=1");
        check(mpvScript.contains("export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\""),
            "launch script exports SDL_HINT_HIDAPI_LIBUSB=0");
        check(mpvScript.contains("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\""),
            "launch script exports APPIMAGE_EXTRACT_AND_RUN=1");

        /* 3. Firefox sandbox enabled vs disabled, glycin override off */
        String ffOn = DesktopEntryLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, false, true, "", "");
        check(ffOn.contains("unset GLYCIN_DISABLE_SANDBOX"), "glycin unset override");
        check(ffOn.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice");
        check(ffOn.contains("MOZ_WEBRENDER"), "firefox enables webrender under zink");
        check(ffOn.contains("MOZ_DISABLE_CONTENT_SANDBOX=1"), "moz sandbox disabled");
        String ffOff = DesktopEntryLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, true, false, "", "");
        check(ffOff.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice even with sandbox");
        check(!ffOff.contains("export MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox not exported");
        check(ffOff.contains("unset MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox unset override");
        check(!ffOff.contains("export ELECTRON_DISABLE_SANDBOX"), "electron sandbox env not exported when off");
        check(ffOff.contains("unset ELECTRON_DISABLE_SANDBOX"), "electron sandbox env unset override");
        check(ffOff.contains("QTWEBENGINE_DISABLE_SANDBOX") && !ffOff.contains("export QTWEBENGINE_DISABLE_SANDBOX"), "qtwebengine unset override");
        check(ffOff.contains("WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS") && !ffOff.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS"), "webkit unset override");
        check(ffOff.contains("ORONIX_NO_SANDBOX") && !ffOff.contains("export ORONIX_NO_SANDBOX"), "oronix no-sandbox unset override");

        /* MuseScore MU_QT_QPA_PLATFORM and WordCraft WORDCRAFT_WAYLAND */
        String msScript = DesktopEntryLogic.buildLaunchScript("mscore", "mscore", "MuseScore4",
            "org.musescore.MuseScore.desktop", "", true, true, true, "", "");
        check(msScript.contains("MU_QT_QPA_PLATFORM=\"${MU_QT_QPA_PLATFORM:-wayland;xcb}\""),
            "exports MU_QT_QPA_PLATFORM for MuseScore");
        String wcScript = DesktopEntryLogic.buildLaunchScript("wordcraft", "wordcraft", "WordCraft",
            "wordcraft.desktop", "", true, true, true, "", "");
        check(wcScript.contains("[ -n \"${WORDCRAFT_WAYLAND+x}\" ] || export WORDCRAFT_WAYLAND='1'\n")
            && !wcScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE")
            && !wcScript.contains(GuestConfigLogic.LVP_VK_ICD),
            "exports WORDCRAFT_WAYLAND=1 for WordCraft and keeps Wayland GPU path intact");
        if (new File("/bin/sh").canExecute()) {
            String wcProbe = wcScript.replace("exec wordcraft", "printf '%s' \"${WORDCRAFT_WAYLAND-UNSET}\"");
            check("1".equals(evalEnvLaunchScript("WORDCRAFT_WAYLAND", null, wcProbe)),
                "wordcraft default sets WORDCRAFT_WAYLAND=1 when unset");
            check("0".equals(evalEnvLaunchScript("WORDCRAFT_WAYLAND", "0", wcProbe)),
                "wordcraft default preserves inherited WORDCRAFT_WAYLAND=0");
            String wcOv = DesktopEntryLogic.buildLaunchScript("wordcraft", "wordcraft", "WordCraft",
                "wordcraft.desktop", "", true, true, true, "", "WORDCRAFT_WAYLAND=0\n")
                .replace("exec wordcraft", "printf '%s' \"${WORDCRAFT_WAYLAND-UNSET}\"");
            check("0".equals(evalEnvLaunchScript("WORDCRAFT_WAYLAND", "1", wcOv)),
                "wordcraft per-app extraEnv overrides WORDCRAFT_WAYLAND");
        }

        /* 4. VS Code / Electron recipe + quoted %F + env prefix + quote-safe stripFieldCodes */
        String stripped = DesktopEntryLogic.stripFieldCodes("env FOO=1 \"/opt/code/code\" \"%F\" %%");
        check("env FOO=1 \"/opt/code/code\" %".equals(stripped), "quoted field strip: " + stripped);
        check("wine \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"".equals(
                DesktopEntryLogic.stripFieldCodes("  wine   \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"   \"%F\"  '%u'  ")),
            "stripFieldCodes preserves spaces inside quotes and strips standalone quoted field codes");
        String shWithQuotedPct = "sh -c 'echo \"%f\"   \"a  b\"'";
        check(shWithQuotedPct.equals(DesktopEntryLogic.stripFieldCodes(shWithQuotedPct)),
            "stripFieldCodes preserves quoted %f and multiple spaces inside single-quoted shell script");
        check("code".equals(DesktopEntryLogic.extractExecBase(stripped)), "env execBase");
        String vsScript = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "/root/proj", true, true, true, "", "");
        check(vsScript.contains("--ozone-platform=wayland"), "electron wayland");
        check(vsScript.contains("--wayland-text-input-version=3"), "electron text-input v3");
        check(vsScript.contains("--use-gl=angle --use-angle=vulkan"), "electron angle vulkan");
        check(vsScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"), "electron checks both VK_DRIVER_FILES and VK_ICD_FILENAMES");
        check(!vsScript.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "electron keeps EGLDevice for ANGLE");
        String vsSw = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "", true, true, true, "--disable-gpu", "");
        check(!vsSw.contains("--use-angle=vulkan"), "electron respects --disable-gpu");
        check(vsScript.contains("--no-sandbox"), "electron no-sandbox");
        check(vsScript.contains("--user-data-dir=/root/.config/Code"), "vscode user-data-dir");
        check(vsScript.contains("cd '/root/proj'"), "workdir");
        String vsExec = DesktopEntryLogic.extractExecLine(vsScript, "fallback");
        check(vsExec.startsWith("/usr/bin/code ") && vsExec.contains("--no-sandbox") && !vsExec.contains("export "),
            "extractExecLine returns command without env: " + vsExec);
        check("fallback".equals(DesktopEntryLogic.extractExecLine("echo hi", "fallback")), "extractExecLine fallback");

        /* 4a. Auto-detected Electron helpers, recipe overload, and X11/ozone escape hatch */
        check("/opt/My App/app".equals(DesktopEntryLogic.extractExecCmd("env -u FOO BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecCmd quoted path with spaces");
        check("app".equals(DesktopEntryLogic.extractExecBase("env BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecBase quoted path");
        check(DesktopEntryLogic.isElectronBinaryName("electron") && DesktopEntryLogic.isElectronBinaryName("Chromium")
            && !DesktopEntryLogic.isElectronBinaryName("winc"), "electron binary names");
        String qqWrap = "#! /nix/store/bash/bin/bash -e\n"
            + "exec -a \"$0\" \"/nix/store/h-qq/opt/QQ/qq\" ${NIXOS_OZONE_WL:+--ozone-platform=wayland} \"$@\"\n";
        check(DesktopEntryLogic.hasElectronWrapperHint(qqWrap), "qq wrapper NIXOS_OZONE_WL hint");
        check("/nix/store/h-qq/opt/QQ/qq".equals(DesktopEntryLogic.extractWrapperExecTarget(qqWrap)), "qq exec target");
        String paseoWrap = "#!/bin/sh\nexec \"/nix/store/h-electron-35/bin/electron\" /nix/store/h-paseo/app \"$@\"\n";
        check(DesktopEntryLogic.hasElectronWrapperHint(paseoWrap), "electron bin hint");
        check("/nix/store/h-electron-35/bin/electron".equals(DesktopEntryLogic.extractWrapperExecTarget(paseoWrap)), "paseo exec target");
        check(!DesktopEntryLogic.hasElectronWrapperHint("#!/bin/sh\nexec /usr/bin/electronics \"$@\"\n"), "no partial bin/electron match");
        check(!DesktopEntryLogic.hasElectronWrapperHint("#!/bin/sh\nexport MY_NIXOS_OZONE_WL_X=1\n"), "no partial env hint match");
        check("".equals(DesktopEntryLogic.extractWrapperExecTarget("#!/bin/sh\nexec \"$VAR/bin/app\"\n")), "rejects var exec target");
        check("".equals(DesktopEntryLogic.extractWrapperExecTarget("not a script\nexec /bin/electron\n")), "requires shebang");
        String qqScript = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "", "");
        check(qqScript.contains("--ozone-platform=wayland") && qqScript.contains("--no-sandbox"),
            "explicit recipe overload applies electron args");
        check(!qqScript.contains("--user-data-dir"), "non-vscode electron has no vscode user-data-dir");
        String qqHintOnly = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform-hint=auto", "");
        check(qqHintOnly.contains("--ozone-platform=wayland"), "ozone-platform-hint does not mask --ozone-platform");
        String qqX11Arg = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform=x11", "");
        check(!qqX11Arg.contains("--ozone-platform=wayland") && !qqX11Arg.contains("--use-angle=vulkan")
            && qqX11Arg.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER") && qqX11Arg.contains("--no-sandbox"),
            "electron --ozone-platform=x11 skips wayland/angle and strips zink");
        String qqX11Env = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, false, "", "ELECTRON_OZONE_PLATFORM_HINT=x11\n");
        check(!qqX11Env.contains("--ozone-platform=wayland") && !qqX11Env.contains("--no-sandbox")
            && qqX11Env.contains("unset ELECTRON_DISABLE_SANDBOX")
            && qqX11Env.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "electron x11 env skips wayland and honors compatSandbox=false");

        /* 4a2. Paseo desktop routes Chromium flags via PASEO_ELECTRON_FLAGS instead of CLI argv */
        check(DesktopEntryLogic.matchRecipe("paseo-desktop", "Paseo", "Paseo.desktop") == DesktopEntryLogic.RECIPE_ELECTRON,
            "paseo-desktop matches electron recipe");
        check(DesktopEntryLogic.matchRecipe("paseo", "", "paseo") == DesktopEntryLogic.RECIPE_NONE,
            "bare paseo CLI does not match electron recipe");
        String paseoScript = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "", "");
        String paseoExec = DesktopEntryLogic.extractExecLine(paseoScript, "");
        check("paseo-desktop --no-sandbox".equals(paseoExec),
            "paseo keeps only --no-sandbox on argv: " + paseoExec);
        check(paseoScript.contains("export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:-$ORONIX_PASEO_FLAGS}\"")
            && paseoScript.contains("--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3")
            && paseoScript.contains("--use-gl=angle --use-angle=vulkan")
            && paseoScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"),
            "paseo exports Wayland/IME/ANGLE flags via PASEO_ELECTRON_FLAGS and checks both VK env vars");
        String paseoNoSb = DesktopEntryLogic.buildLaunchScript(
            "paseo", "paseo", "Paseo", "Paseo.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, false, "", "");
        check("paseo".equals(DesktopEntryLogic.extractExecLine(paseoNoSb, "")),
            "paseo without compatSandbox appends no argv");
        String paseoX11 = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "",
            "PASEO_ELECTRON_FLAGS=--ozone-platform=x11\n");
        check(!paseoX11.contains("ORONIX_PASEO_FLAGS")
            && paseoX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "paseo x11 env skips wayland/angle and strips zink");

        /* 4b. Zed recipe: ZED_ALLOW_ROOT only when fakeRoot, --foreground without duplication */
        String zedRoot = DesktopEntryLogic.buildLaunchScript(
            "/opt/zed/bin/zed", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", true, true, true, "", "");
        check(zedRoot.contains("ZED_ALLOW_ROOT"), "zed fakeRoot env");
        check(zedRoot.contains("--foreground"), "zed foreground");
        String zedUser = DesktopEntryLogic.buildLaunchScript(
            "/opt/zed/bin/zed --foreground", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", false, true, true, "", "");
        check(!zedUser.contains("ZED_ALLOW_ROOT"), "zed no root env when !fakeRoot");
        check(zedUser.indexOf("--foreground") == zedUser.lastIndexOf("--foreground"), "zed no dup foreground");
        check(zedUser.contains("QT_QPA_PLATFORM=\"${QT_QPA_PLATFORM:-wayland;xcb}\""), "qt wayland;xcb fallback");
        check(!zedUser.contains("unset MESA_LOADER_DRIVER_OVERRIDE"), "wayland app keeps zink");

        /* 4c. Pure X11 recipe (WPS) and explicit X11 extraEnv unset Zink, append Lavapipe ICD fallback, and keep LD_PRELOAD */
        check(DesktopEntryLogic.matchRecipe("wps", "wpsoffice", "wps-office-prometheus.desktop") == DesktopEntryLogic.RECIPE_X11, "wps recipe");
        check(DesktopEntryLogic.matchRecipe("et", "et", "wps-office-et.desktop") == DesktopEntryLogic.RECIPE_X11, "et recipe");
        String wpsScript = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/wps", "wps", "wpsoffice", "wps-office-prometheus.desktop", "", true, true, true, "", "");
        check(wpsScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "wps unsets zink");
        check(wpsScript.contains(GuestConfigLogic.LVP_VK_ICD), "wps X11 recipe appends Lavapipe Vulkan fallback");
        check(!wpsScript.contains("LD_PRELOAD") && !wpsScript.contains(GuestConfigLogic.ZINK_SHIM_GUEST),
            "wps keeps LD_PRELOAD intact for KGSL VK_KHR_display filter");
        String x11Override = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/ristretto", "ristretto", "Ristretto", "org.xfce.ristretto.desktop",
            "", true, true, true, "", "GDK_BACKEND=x11\nMESA_LOADER_DRIVER_OVERRIDE=llvmpipe\n");
        check(x11Override.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "forced x11 unsets zink");
        check(x11Override.contains(GuestConfigLogic.LVP_VK_ICD), "forced x11 appends Lavapipe Vulkan fallback");
        check(!x11Override.contains("LD_PRELOAD") && !x11Override.contains(GuestConfigLogic.ZINK_SHIM_GUEST),
            "forced x11 keeps LD_PRELOAD intact");
        check(x11Override.indexOf("unset MESA_LOADER_DRIVER_OVERRIDE") < x11Override.indexOf("export MESA_LOADER_DRIVER_OVERRIDE='llvmpipe'"),
            "extraEnv overrides zink unset");
        if (new File("/bin/sh").canExecute()) {
            try {
                testX11LavapipeFallbackInShell();
            } catch (Exception ex) {
                throw new AssertionError("X11 lavapipe shell tests failed: " + ex.getMessage(), ex);
            }
        }

        /* 5. Per-app recipe override */
        check("none".equals(DesktopEntryLogic.normalizeRecipeOverride("none"))
            && "electron".equals(DesktopEntryLogic.normalizeRecipeOverride("electron"))
            && "firefox".equals(DesktopEntryLogic.normalizeRecipeOverride("firefox"))
            && "zed".equals(DesktopEntryLogic.normalizeRecipeOverride("zed"))
            && "x11".equals(DesktopEntryLogic.normalizeRecipeOverride("x11"))
            && "wine".equals(DesktopEntryLogic.normalizeRecipeOverride("wine"))
            && DesktopEntryLogic.normalizeRecipeOverride("bogus").isEmpty()
            && DesktopEntryLogic.normalizeRecipeOverride(null).isEmpty(), "normalizeRecipeOverride");
        check(DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "") == DesktopEntryLogic.RECIPE_ELECTRON
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "none") == DesktopEntryLogic.RECIPE_NONE
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "electron") == DesktopEntryLogic.RECIPE_ELECTRON
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "firefox") == DesktopEntryLogic.RECIPE_FIREFOX
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "zed") == DesktopEntryLogic.RECIPE_ZED
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "x11") == DesktopEntryLogic.RECIPE_X11
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "wine") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_WINE, "none") == DesktopEntryLogic.RECIPE_NONE,
            "resolveRecipe overrides");
        String disabledPaseo = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop",
            DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "none"), "", false, true, true, "", "");
        check("paseo-desktop".equals(DesktopEntryLogic.extractExecLine(disabledPaseo, ""))
            && !disabledPaseo.contains("PASEO_ELECTRON_FLAGS"), "disabled recipe strips paseo flags");
        String forcedX11 = DesktopEntryLogic.buildLaunchScript(
            "code", "code", "Code", "code.desktop",
            DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "x11"), "", false, true, true, "", "GDK_BACKEND=wayland\n");
        check(forcedX11.contains("export GDK_BACKEND='x11'")
            && forcedX11.contains("export QT_QPA_PLATFORM='xcb'")
            && forcedX11.contains("export ELECTRON_OZONE_PLATFORM_HINT='x11'")
            && forcedX11.contains("export MOZ_ENABLE_WAYLAND='0'")
            && forcedX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER")
            && forcedX11.indexOf("export GDK_BACKEND='x11'") < forcedX11.indexOf("export GDK_BACKEND='wayland'"),
            "forced X11 exports toolkit vars before extraEnv and strips zink");

        /* 6. RECIPE_WINE matching and launch script hygiene */
        for (String w : new String[]{
                "wine", "wine64", "oronix-wine", "winecfg", "wineboot", "wineconsole",
                "box64", "oronix-box64",
                "explorer.exe", "regedit", "msiexec", "winefile", "notepad", "game.exe" }) {
            check(DesktopEntryLogic.matchRecipe(w, "", "") == DesktopEntryLogic.RECIPE_WINE, "wine recipe execBase: " + w);
            check(DesktopEntryLogic.matchRecipe(w.toUpperCase(Locale.US), "", "") == DesktopEntryLogic.RECIPE_WINE,
                "wine recipe uppercase execBase: " + w);
            check(DesktopEntryLogic.matchRecipe("", w, "") == DesktopEntryLogic.RECIPE_WINE, "wine recipe wmClass: " + w);
        }
        check(DesktopEntryLogic.matchRecipe(".exe", "", "") == DesktopEntryLogic.RECIPE_NONE,
            "bare .exe does not match RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "", "wine-extension-txt.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "wine- prefix desktop key matches RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "", "builtin:wine-run") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "", "builtin:wine-dxvk") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("oronix-wine", "", "builtin:wine-cfg") == DesktopEntryLogic.RECIPE_WINE,
            "builtin:wine- keys match RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "code", "wine-vscode.desktop") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "discord", "builtin:wine-run") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "wps", "wine-Programs-WPS-WPS.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "wine-/builtin:wine- prefix wins before wmClass Electron/X11 fallback");
        check(DesktopEntryLogic.matchRecipe("oronix-wine", "code", "app.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "execBase oronix-wine wins over Electron wmClass");
        check(DesktopEntryLogic.matchRecipe("wineglass", "", "swine.desktop") == DesktopEntryLogic.RECIPE_NONE
            && DesktopEntryLogic.matchRecipe("sh", "", "my-wine-tool.desktop") == DesktopEntryLogic.RECIPE_NONE,
            "non-wine names do not falsely match RECIPE_WINE");

        String wineScript = DesktopEntryLogic.buildLaunchScript(
            "oronix-wine winecfg", "oronix-wine", "", "builtin:wine-cfg", "", false, true, true, "", "BOX64_LOG=1\n");
        check(wineScript.contains("unset DISPLAY\n"), "wine recipe unsets DISPLAY for winewayland.drv");
        check(wineScript.contains("export WAYLAND_DISPLAY=\"${WAYLAND_DISPLAY:-wayland-0}\"\n"),
            "wine recipe sets WAYLAND_DISPLAY default");
        check(wineScript.contains("export MALLOC_MMAP_THRESHOLD_=\"${MALLOC_MMAP_THRESHOLD_:-0}\"\n"),
            "wine recipe avoids Android SELinux execheap");
        check(wineScript.contains("export BOX64_LOG=\"${BOX64_LOG:-0}\"\n")
            && wineScript.contains("export BOX64_NOBANNER=\"${BOX64_NOBANNER:-1}\"\n"),
            "wine recipe sets quiet Box64 defaults");
        check(!wineScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE")
            && !wineScript.contains("unset LD_PRELOAD")
            && !wineScript.contains("--ozone-platform"),
            "wine recipe preserves Zink/LD_PRELOAD and injects no Electron/X11 flags");
        check(wineScript.indexOf("export BOX64_LOG=\"${BOX64_LOG:-0}\"") < wineScript.indexOf("export BOX64_LOG='1'"),
            "wine recipe allows extraEnv to override default BOX64_LOG");
        check(wineScript.endsWith("exec oronix-wine winecfg"), "wine recipe preserves exact exec line");

        /* 7. APPIMAGE_EXTRACT_AND_RUN default and override ordering (inherited env & per-app extraEnv) */
        String appImgDefault = DesktopEntryLogic.buildLaunchScript(
            "/bin/sh -c 'printf %s \"$APPIMAGE_EXTRACT_AND_RUN\"'", "sh", "", "appimage.desktop",
            "", false, false, false, "", "");
        String appImgOverride = DesktopEntryLogic.buildLaunchScript(
            "/bin/sh -c 'printf %s \"$APPIMAGE_EXTRACT_AND_RUN\"'", "sh", "", "appimage.desktop",
            "", false, false, false, "", "APPIMAGE_EXTRACT_AND_RUN=0\n");
        check(appImgDefault.contains("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"\n"),
            "launch script exports APPIMAGE_EXTRACT_AND_RUN default even when compat toggles are off");
        check(appImgOverride.indexOf("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"")
                < appImgOverride.indexOf("export APPIMAGE_EXTRACT_AND_RUN='0'"),
            "extraEnv APPIMAGE_EXTRACT_AND_RUN=0 is emitted after default export");
        if (new File("/bin/sh").canExecute()) {
            check("1".equals(evalLaunchScript(null, appImgDefault)),
                "unset APPIMAGE_EXTRACT_AND_RUN evaluates to 1 in /bin/sh");
            check("0".equals(evalLaunchScript("0", appImgDefault)),
                "inherited APPIMAGE_EXTRACT_AND_RUN=0 preserved by default export in /bin/sh");
            check("0".equals(evalLaunchScript("1", appImgOverride)),
                "per-app extraEnv APPIMAGE_EXTRACT_AND_RUN=0 overrides inherited value in /bin/sh");
        }

        /* 8. Opt-in experimental vGBM (virtual DRM/GBM) guard, extraEnv ordering, flag hygiene, and Paseo */
        for (int r : new int[] {
            DesktopEntryLogic.RECIPE_NONE, DesktopEntryLogic.RECIPE_FIREFOX,
            DesktopEntryLogic.RECIPE_ZED, DesktopEntryLogic.RECIPE_X11, DesktopEntryLogic.RECIPE_WINE
        }) {
            String nonElec = DesktopEntryLogic.buildLaunchScript(
                "/usr/bin/app", "app", "App", "app.desktop", r, "", false, true, true, "", "", true);
            check(!nonElec.contains("libvgbm.so") && !nonElec.contains("--render-node-override"),
                "non-Electron recipe " + r + " never emits vGBM even when experimentalVgbm=true");
        }

        /* Suppressed flags on Electron */
        for (String badArgs : new String[] {
            "--use-angle=swiftshader", "--use-angle gl", "--use-gl=disabled", "--use-gl=egl",
            "--use-gl=angle", "--disable-gpu", "--render-node-override=/dev/dri/renderD129",
            "--render-node-override /dev/dri/renderD129", "--ozone-platform=x11"
        }) {
            String sup = DesktopEntryLogic.buildLaunchScript(
                "/usr/bin/chromium", "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, badArgs, "", true);
            check(!sup.contains("libvgbm.so") && !sup.contains("--render-node-override=" + GuestConfigLogic.VGBM_RENDER_NODE),
                "Electron suppresses vGBM for extraArgs=" + badArgs);
        }

        /* Explicit --use-gl=angle --use-angle=vulkan still allows vGBM */
        String explicitVk = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/chromium", "chromium", "Chromium", "chromium.desktop",
            DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true,
            "--use-gl=angle --use-angle=vulkan", "", true);
        check(explicitVk.contains(GuestConfigLogic.VGBM_SHIM_GUEST)
            && explicitVk.contains("--render-node-override=" + GuestConfigLogic.VGBM_RENDER_NODE)
            && !explicitVk.contains("ORONIX_GPU_ARGS"),
            "explicit --use-gl=angle --use-angle=vulkan still enables vGBM without duplicating GPU args");

        /* --disable-gpu-sandbox must not be confused with --disable-gpu */
        String disGpuSb = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/chromium", "chromium", "Chromium", "chromium.desktop",
            DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true,
            "--disable-gpu-sandbox", "", true);
        check(disGpuSb.contains("ORONIX_GPU_ARGS") && disGpuSb.contains("ORONIX_VGBM_ARGS"),
            "--disable-gpu-sandbox does not suppress ANGLE Vulkan or vGBM");

        /* Real /bin/sh end-to-end verification of vGBM guards, extraEnv ordering, dedup, atomicity, and Paseo */
        if (new File("/bin/sh").canExecute()) {
            try {
                testVgbmLaunchScriptsInShell();
            } catch (Exception ex) {
                throw new AssertionError("vGBM shell tests failed: " + ex.getMessage(), ex);
            }
        }

        /* 9. Narrow idempotent migration of legacy built-in vkcube-wayland custom apps */
        String migStarter = DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:starter-vkcube", "vkcube-wayland");
        check("vkcube --wsi wayland".equals(migStarter), "migrates builtin:starter-vkcube vkcube-wayland");
        check("vkcube --wsi wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:starter-vkcube", migStarter)),
            "migration is idempotent for builtin:starter-vkcube");
        check("vkcube --wsi wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:gpu-vkcube", "  vkcube-wayland  ")),
            "migrates trimmed builtin:gpu-vkcube vkcube-wayland");
        check("vkcube --wsi wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:gpu-vkcube", "vkcube --wsi wayland")),
            "migration is idempotent for builtin:gpu-vkcube");
        check("vkcube --wsi wayland".equals(DesktopEntryLogic.stripFieldCodes(migStarter))
            && "vkcube".equals(DesktopEntryLogic.extractExecBase(migStarter)),
            "migrated vkcube exec parses cleanly as execBase=vkcube");
        check("vkcube-wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("custom:user-vkcube", "vkcube-wayland")),
            "user custom app with vkcube-wayland untouched");
        check("vkcube-wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:other", "vkcube-wayland")),
            "unrelated builtin key untouched");
        check("vkcube-wayland".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec(null, "vkcube-wayland")),
            "null key untouched");
        check("vkcube-wayland --validate".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:starter-vkcube", "vkcube-wayland --validate")),
            "user-edited builtin vkcube command untouched");
        check("vkcube".equals(
                DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:gpu-vkcube", "vkcube")),
            "edited builtin:gpu-vkcube untouched");
        check(DesktopEntryLogic.migrateLegacyPresetCustomAppExec("builtin:starter-vkcube", null) == null,
            "null exec returns null");

        /* 10. X-Oronix-Desktop-WM=true desktop app entries */
        String niriDesktop = "[Desktop Entry]\n"
            + "Type=Application\n"
            + "Name=Niri Desktop\n"
            + "Name[zh_CN]=Niri 桌面\n"
            + "Exec=oronix-wm-niri\n"
            + "Icon=oronix-wm-niri\n"
            + "Terminal=false\n"
            + "X-Oronix-Desktop-WM=true\n";
        DesktopEntryLogic.ParsedEntry niriEn = DesktopEntryLogic.parseDesktopEntry(niriDesktop, Locale.US);
        DesktopEntryLogic.ParsedEntry niriZh = DesktopEntryLogic.parseDesktopEntry(niriDesktop, Locale.SIMPLIFIED_CHINESE);
        check(niriEn != null && niriEn.desktopWm && !niriEn.terminal && "Niri Desktop".equals(niriEn.name)
                && "oronix-wm-niri".equals(niriEn.execClean) && "oronix-wm-niri".equals(niriEn.icon),
            "X-Oronix-Desktop-WM=true parsed (en)");
        check(niriZh != null && niriZh.desktopWm && "Niri 桌面".equals(niriZh.name),
            "X-Oronix-Desktop-WM=true localized zh_CN name");
        check(!e.desktopWm, "normal GUI desktop entry has desktopWm=false");

        String manualDesktop = "[Desktop Entry]\nType=Application\nName=Manual WM\nExec=manual\nX-Oronix-Desktop-WM=TRUE\n";
        DesktopEntryLogic.ParsedEntry manualPe = DesktopEntryLogic.parseDesktopEntry(manualDesktop, Locale.US);
        check(manualPe != null && manualPe.desktopWm && "manual".equals(manualPe.execClean),
            "manual desktop WM entry parses case-insensitive TRUE");

        String termWmDesktop = "[Desktop Entry]\nType=Application\nName=Bad\nExec=sh\nTerminal=true\nX-Oronix-Desktop-WM=true\n";
        DesktopEntryLogic.ParsedEntry termWmPe = DesktopEntryLogic.parseDesktopEntry(termWmDesktop, Locale.US);
        check(termWmPe != null && termWmPe.terminal && !termWmPe.desktopWm,
            "Terminal=true takes precedence over X-Oronix-Desktop-WM=true");

        /* 11. Packaged DesktopEntryLogic templates align with GuestConfigLogic constants */
        String tplX11 = GuestScriptAssets.load("tpl/x11-lvp-fallback.sh");
        check(tplX11.contains(GuestConfigLogic.LVP_VK_ICD)
                && !tplX11.contains("LD_PRELOAD")
                && !tplX11.contains(GuestConfigLogic.ZINK_SHIM_GUEST),
            "tpl/x11-lvp-fallback.sh references GuestConfigLogic.LVP_VK_ICD and never touches LD_PRELOAD");
        for (String tplName : new String[]{ "tpl/electron-vgbm.sh", "tpl/electron-paseo-vgbm.sh" }) {
            String tpl = GuestScriptAssets.load(tplName);
            check(tpl.contains("/run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER)
                    && tpl.contains("/run/user/0/" + GuestConfigLogic.WL_DMABUF_HEAP_MARKER)
                    && tpl.contains(GuestConfigLogic.VGBM_SHIM_GUEST)
                    && tpl.contains(GuestConfigLogic.VGBM_RENDER_NODE),
                tplName + " aligns with GuestConfigLogic vGBM constants");
        }

        /* 12. Idempotent set -eu-safe PATH fallback in launch scripts (root & non-root) */
        String pathSnippet = DesktopEntryLogic.buildPathFallbackSnippet();
        check(pathSnippet.contains("${HOME:-/root}")
                && pathSnippet.contains("/.nix-profile/bin")
                && pathSnippet.contains("/.local/state/oronix/runtime/bin")
                && pathSnippet.contains("/nix/var/nix/profiles/default/bin"),
            "buildPathFallbackSnippet uses ${HOME:-/root} and includes all 3 critical Nix bin dirs");
        String plainScript = DesktopEntryLogic.buildLaunchScript(
            "demo", "demo", "Demo", "demo.desktop", "", false, true, true, "", "PATH=/custom/override\n");
        check(plainScript.startsWith(pathSnippet),
            "buildLaunchScript emits PATH fallback at the top of generated script");
        check(plainScript.indexOf(pathSnippet) < plainScript.indexOf("export XDG_SESSION_TYPE="),
            "PATH fallback runs before generic Wayland/X11 env exports");
        check(plainScript.indexOf(pathSnippet) < plainScript.indexOf("export PATH='/custom/override'\n"),
            "per-app extraEnv PATH override runs after PATH fallback");
        check("demo".equals(DesktopEntryLogic.extractExecLine(plainScript, "fallback")),
            "extractExecLine stays clean with PATH fallback prepended");
        if (new File("/bin/sh").canExecute()) {
            try {
                testPathFallbackInShell();
            } catch (Exception ex) {
                throw new AssertionError("PATH fallback shell tests failed: " + ex.getMessage(), ex);
            }
        }

        /* 13. Symlink repair decision, target sanitization, and guest env health formatting */
        String expectedProf = MirrorLogic.nixInstanceProfilePath("demo");
        check(DesktopEntryLogic.needsSymlinkRepair(false, false, null, expectedProf),
            "needsSymlinkRepair triggers when missing");
        check(DesktopEntryLogic.needsSymlinkRepair(true, false, null, expectedProf),
            "needsSymlinkRepair triggers when not a symlink");
        check(DesktopEntryLogic.needsSymlinkRepair(true, true, null, expectedProf),
            "needsSymlinkRepair triggers when readlink returns null");
        check(DesktopEntryLogic.needsSymlinkRepair(true, true, MirrorLogic.LEGACY_NIX_PROFILE, expectedProf),
            "needsSymlinkRepair triggers for legacy profile target");
        check(DesktopEntryLogic.needsSymlinkRepair(true, true, "/nix/var/nix/profiles/default", expectedProf),
            "needsSymlinkRepair triggers for unexpected default profile target");
        check(DesktopEntryLogic.needsSymlinkRepair(true, true, "/home/alice/.local/state/nix/profiles/profile", expectedProf),
            "needsSymlinkRepair triggers for XDG nix profile hijack");
        check(DesktopEntryLogic.needsSymlinkRepair(true, true, MirrorLogic.nixInstanceProfilePath("other"), expectedProf),
            "needsSymlinkRepair triggers for another instance profile target");
        check(!DesktopEntryLogic.needsSymlinkRepair(true, true, expectedProf, expectedProf),
            "needsSymlinkRepair is false for exact expected target");
        check(!DesktopEntryLogic.needsSymlinkRepair(false, false, null, ""),
            "needsSymlinkRepair is false when expected target is empty");

        check("/nix/var/nix/profiles/per-user/root/profile".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/nix/var/nix/profiles/per-user/root/profile")),
            "sanitizeGuestLinkTarget preserves safe legacy guest profile path");
        check("/nix/var/nix/profiles/oronix/<id>/profile".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/nix/var/nix/profiles/oronix/my-secret-box/profile")),
            "sanitizeGuestLinkTarget redacts instance ID under profiles root");
        check("/nix/var/nix/gcroots/oronix/<id>/runtime".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/nix/var/nix/gcroots/oronix/my-secret-box/runtime")),
            "sanitizeGuestLinkTarget redacts instance ID under gcroots root");
        check("/home/<redacted>/.local/state/nix/profiles/profile".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/home/alice/.local/state/nix/profiles/profile")),
            "sanitizeGuestLinkTarget redacts guest username");
        check("<host-path>".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/data/user/0/today.honkai.oronix/files/nix/profile")),
            "sanitizeGuestLinkTarget strips /data/user/0 host path");
        check("<host-path>".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/storage/emulated/0/Download/link")),
            "sanitizeGuestLinkTarget strips /storage/emulated host path");
        check("<host-path>".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/sdcard/foo")),
            "sanitizeGuestLinkTarget strips /sdcard host path");
        check("<redacted>".equals(
                DesktopEntryLogic.sanitizeGuestLinkTarget("/tmp/ghp_1234567890abcdef123456")),
            "sanitizeGuestLinkTarget redacts literal GitHub token");
        String delimSanitized = DesktopEntryLogic.sanitizeGuestLinkTarget("/tmp/a(b),c\nd");
        check(!delimSanitized.contains("(") && !delimSanitized.contains(")")
                && !delimSanitized.contains(",") && !delimSanitized.contains("\n"),
            "sanitizeGuestLinkTarget removes parens, commas, and newlines: " + delimSanitized);
        String longSanitized = DesktopEntryLogic.sanitizeGuestLinkTarget(
            "/nix/store/" + "a".repeat(120) + "-demo");
        check(longSanitized.length() == 80 && longSanitized.endsWith("..."),
            "sanitizeGuestLinkTarget caps length at 80 chars: " + longSanitized);

        check("ok".equals(DesktopEntryLogic.classifySymlinkState(true, true, expectedProf, expectedProf, true)),
            "classifySymlinkState ok");
        check("missing".equals(DesktopEntryLogic.classifySymlinkState(false, false, null, expectedProf, true)),
            "classifySymlinkState missing");
        check("not-symlink".equals(DesktopEntryLogic.classifySymlinkState(true, false, null, expectedProf, true)),
            "classifySymlinkState not-symlink");
        check("mismatch(<unreadable>)".equals(DesktopEntryLogic.classifySymlinkState(true, true, null, expectedProf, true)),
            "classifySymlinkState unreadable symlink target");
        check("mismatch(/nix/var/nix/profiles/per-user/root/profile)".equals(
                DesktopEntryLogic.classifySymlinkState(true, true, MirrorLogic.LEGACY_NIX_PROFILE, expectedProf, true)),
            "classifySymlinkState mismatch includes sanitized target");
        check("mismatch(<host-path>)".equals(
                DesktopEntryLogic.classifySymlinkState(true, true, "/data/user/0/today.honkai.oronix/x", expectedProf, true)),
            "classifySymlinkState mismatch redacts host path");
        check("mismatch".equals(DesktopEntryLogic.classifySymlinkState(true, true, "/nix/store/old", "/nix/var/nix/gcroots/oronix/a/runtime", false)),
            "classifySymlinkState compact mismatch for runtime link");

        check("ok(0644)".equals(DesktopEntryLogic.classifyProfileScriptState(true, true, false, 0644, 1024L, 0755)),
            "classifyProfileScriptState ok(0644)");
        check("missing".equals(DesktopEntryLogic.classifyProfileScriptState(false, false, false, 0, 0L, 0755)),
            "classifyProfileScriptState missing");
        check("unreadable(0600)".equals(DesktopEntryLogic.classifyProfileScriptState(true, true, false, 0600, 1024L, 0755)),
            "classifyProfileScriptState unreadable(0600)");
        check("unreadable(0000)".equals(DesktopEntryLogic.classifyProfileScriptState(true, true, false, 0000, 1024L, 0755)),
            "classifyProfileScriptState unreadable(0000)");
        check("unreadable(dir=0700)".equals(DesktopEntryLogic.classifyProfileScriptState(true, true, false, 0644, 1024L, 0700)),
            "classifyProfileScriptState unreadable parent dir 0700");
        check("unreadable(dir=0000)".equals(DesktopEntryLogic.classifyProfileScriptState(false, false, false, -1, 0L, 0000)),
            "classifyProfileScriptState unreadable parent dir on EACCES");
        check("empty(0644)".equals(DesktopEntryLogic.classifyProfileScriptState(true, true, false, 0644, 0L, 0755)),
            "classifyProfileScriptState empty(0644)");
        check("symlink".equals(DesktopEntryLogic.classifyProfileScriptState(true, false, true, 0777, 10L, 0755)),
            "classifyProfileScriptState symlink");
        check("not-file".equals(DesktopEntryLogic.classifyProfileScriptState(true, false, false, 0755, 4096L, 0755)),
            "classifyProfileScriptState not-file");

        check("nixProfile=ok, zzNix=ok(0644), runtime=ok".equals(
                DesktopEntryLogic.formatGuestEnvHealth("ok", null, "ok(0644)", "ok", null)),
            "formatGuestEnvHealth healthy fake-root");
        check("nixProfile=ok, zzNix=ok(0644), runtime=ok".equals(
                DesktopEntryLogic.formatGuestEnvHealth("ok", "ok", "ok(0644)", "ok", "ok")),
            "formatGuestEnvHealth healthy non-root stays concise");
        check("nixProfile=ok, homeNixProfile=missing, zzNix=ok(0644), runtime=ok, homeRuntime=mismatch".equals(
                DesktopEntryLogic.formatGuestEnvHealth("ok", "missing", "ok(0644)", "ok", "mismatch")),
            "formatGuestEnvHealth surfaces non-root home link problems without username");
        check("nixProfile=mismatch(/nix/var/nix/profiles/per-user/root/profile), zzNix=unreadable(0600), runtime=missing".equals(
                DesktopEntryLogic.formatGuestEnvHealth(
                    "mismatch(/nix/var/nix/profiles/per-user/root/profile)", null, "unreadable(0600)", "missing", null)),
            "formatGuestEnvHealth degraded summary");

        /* 14. GuestFsSync split-sync, symlink repair, and health-probe source contract */
        try {
            File gfsFile = new File("app/java/today/honkai/oronix/distro/GuestFsSync.java");
            String gfsSrc = new String(Files.readAllBytes(gfsFile.toPath()), StandardCharsets.UTF_8);
            check(gfsSrc.contains("public static void syncLoginProfileScript(Context ctx, Instance inst)")
                    && gfsSrc.contains("public static String summarizeGuestEnvHealth(Instance inst)")
                    && gfsSrc.contains("DesktopEntryLogic.needsSymlinkRepair(")
                    && gfsSrc.contains("AppLogStore.CAT_EVENT")
                    && gfsSrc.contains("\"fs-sync\""),
                "GuestFsSync exposes split login profile sync, symlink repair, fs-sync logging, and health summary");
        } catch (Exception ex) {
            throw new AssertionError("GuestFsSync source check failed: " + ex.getMessage(), ex);
        }

        System.out.println("DesktopEntryLogicTest: " + passed + " checks passed");
    }

    private static void testVgbmLaunchScriptsInShell() throws Exception {
        File tmp = java.nio.file.Files.createTempDirectory("oronix-desktop-vgbm-").toFile();
        try {
            File fakeDev = new File(tmp, "dev");
            File fakeDri = new File(fakeDev, "dri");
            File fakeHeap = new File(fakeDev, "dma_heap");
            fakeDri.mkdirs();
            fakeHeap.mkdirs();
            String vgbmPath = tmp.getAbsolutePath() + "/libvgbm.so";
            String zinkPath = tmp.getAbsolutePath() + "/libzinkkopper.so";
            java.nio.file.Files.write(new File(tmp, GuestConfigLogic.WL_DMABUF_MARKER).toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(new File(tmp, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(new File(fakeDev, "kgsl-3d0").toPath(), new byte[0]);
            java.nio.file.Files.write(new File(fakeHeap, "system").toPath(), new byte[0]);
            java.nio.file.Files.write(new File(vgbmPath).toPath(), new byte[] { 0x7f, 'E', 'L', 'F' });

            File probeBin = new File(tmp, "probe.sh");
            java.nio.file.Files.write(probeBin.toPath(),
                ("#!/bin/sh\nprintf 'LD=%s|PASEO=%s|ARGS=' \"${LD_PRELOAD:-}\" \"${PASEO_ELECTRON_FLAGS:-}\"\n"
                    + "for a in \"$@\"; do printf '[%s]' \"$a\"; done\n").getBytes(StandardCharsets.UTF_8));
            probeBin.setExecutable(true);
            String probeCmd = probeBin.getAbsolutePath();
            String icd = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";

            /* 1. Default experimentalVgbm=false stays inert even when all markers exist */
            String defOff = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "", false);
            String rOff = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, defOff, zinkPath, icd);
            check(rOff.startsWith("LD=" + zinkPath + "|") && !rOff.contains("libvgbm.so") && !rOff.contains("--render-node-override"),
                "experimentalVgbm=false keeps vGBM inert by default: " + rOff);

            /* 2. Per-app extraEnv ORONIX_ENABLE_VGBM=1 enables both even when experimentalVgbm=false */
            String perAppOn = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "ORONIX_ENABLE_VGBM=1\n", false);
            String rPerAppOn = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, perAppOn, zinkPath, icd);
            check(rPerAppOn.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rPerAppOn.contains("[--render-node-override=/dev/dri/renderD191]")
                && rPerAppOn.contains("[--use-gl=angle][--use-angle=vulkan]"),
                "per-app ORONIX_ENABLE_VGBM=1 enables vGBM when global toggle off: " + rPerAppOn);

            /* 3. experimentalVgbm=true activates atomically and dedups LD_PRELOAD */
            String globOn = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "", true);
            String rGlobOn = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, zinkPath, icd);
            check(rGlobOn.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rGlobOn.contains("[--render-node-override=/dev/dri/renderD191]"),
                "experimentalVgbm=true activates LD_PRELOAD + --render-node-override: " + rGlobOn);
            String rDedup = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, vgbmPath + ":" + zinkPath, icd);
            check(rDedup.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|"),
                "experimentalVgbm=true dedups libvgbm.so in LD_PRELOAD: " + rDedup);

            /* 4. Per-app extraEnv ORONIX_DISABLE_VGBM=1 suppresses BOTH even when experimentalVgbm=true */
            String perAppOff = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "ORONIX_DISABLE_VGBM=1\n", true);
            String rPerAppOff = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, perAppOff, zinkPath, icd);
            check(rPerAppOff.startsWith("LD=" + zinkPath + "|") && !rPerAppOff.contains("libvgbm.so")
                && !rPerAppOff.contains("--render-node-override"),
                "per-app ORONIX_DISABLE_VGBM=1 suppresses both LD_PRELOAD and render-node-override: " + rPerAppOff);

            /* 4b. experimentalVgbm=true stays active even if ORONIX_ENABLE_VGBM=0 (only ORONIX_DISABLE_VGBM=1 disables it) */
            String perAppEnableZero = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "ORONIX_ENABLE_VGBM=0\n", true);
            String rEnableZero = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, perAppEnableZero, zinkPath, icd);
            check(rEnableZero.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rEnableZero.contains("[--render-node-override=/dev/dri/renderD191]"),
                "experimentalVgbm=true ignores ORONIX_ENABLE_VGBM=0 unless ORONIX_DISABLE_VGBM=1: " + rEnableZero);

            /* 5. Per-app extraEnv VK_DRIVER_FILES works even when inherited VK_DRIVER_FILES is unset */
            String perAppVk = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "VK_DRIVER_FILES=" + icd + "\n", true);
            String rPerAppVk = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, perAppVk, zinkPath, null);
            check(rPerAppVk.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rPerAppVk.contains("[--use-gl=angle][--use-angle=vulkan]")
                && rPerAppVk.contains("[--render-node-override=/dev/dri/renderD191]"),
                "per-app VK_DRIVER_FILES enables both ANGLE Vulkan and vGBM: " + rPerAppVk);

            /* 6. Explicit --use-gl=angle --use-angle=vulkan still activates vGBM in /bin/sh */
            String explVk = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "chromium", "Chromium", "chromium.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true,
                "--use-gl=angle --use-angle=vulkan", "", true);
            String rExplVk = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, explVk, zinkPath, icd);
            check(rExplVk.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rExplVk.contains("[--render-node-override=/dev/dri/renderD191]"),
                "explicit --use-gl=angle --use-angle=vulkan activates vGBM in /bin/sh: " + rExplVk);

            /* 7. Paseo updates PASEO_ELECTRON_FLAGS and LD_PRELOAD cleanly and respects ORONIX_DISABLE_VGBM=1 */
            String paseoOn = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "paseo-desktop", "Paseo", "Paseo.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "", true);
            String rPaseoOn = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, paseoOn, zinkPath, icd);
            check(rPaseoOn.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rPaseoOn.contains("PASEO=--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3 --use-gl=angle --use-angle=vulkan --render-node-override=/dev/dri/renderD191|ARGS=[--no-sandbox]"),
                "paseo vGBM sets LD_PRELOAD + PASEO_ELECTRON_FLAGS and keeps argv clean: " + rPaseoOn);

            String paseoDis = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "paseo-desktop", "Paseo", "Paseo.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "", "ORONIX_DISABLE_VGBM=1\n", true);
            String rPaseoDis = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, paseoDis, zinkPath, icd);
            check(rPaseoDis.startsWith("LD=" + zinkPath + "|") && !rPaseoDis.contains("libvgbm.so")
                && !rPaseoDis.contains("--render-node-override"),
                "paseo respects ORONIX_DISABLE_VGBM=1: " + rPaseoDis);

            String paseoCustomVk = DesktopEntryLogic.buildLaunchScript(
                probeCmd, "paseo-desktop", "Paseo", "Paseo.desktop",
                DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, true, "",
                "PASEO_ELECTRON_FLAGS=--ozone-platform=wayland --use-gl=angle --use-angle=vulkan\n", true);
            String rPaseoCustomVk = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, paseoCustomVk, zinkPath, icd);
            check(rPaseoCustomVk.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rPaseoCustomVk.contains("PASEO=--ozone-platform=wayland --use-gl=angle --use-angle=vulkan --render-node-override=/dev/dri/renderD191|"),
                "paseo with custom Vulkan PASEO_ELECTRON_FLAGS appends render-node-override: " + rPaseoCustomVk);

            /* 8. Missing wl-dmabuf-heap marker suppresses BOTH LD_PRELOAD and --render-node-override atomically */
            new File(tmp, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).delete();
            String rNoHeap = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, zinkPath, icd);
            check(rNoHeap.startsWith("LD=" + zinkPath + "|") && !rNoHeap.contains("libvgbm.so")
                && !rNoHeap.contains("--render-node-override"),
                "missing wl-dmabuf-heap marker keeps vGBM atomically inert: " + rNoHeap);

            /* 8b. Software Lavapipe / swrast ICDs never enable ANGLE-Vulkan or vGBM for Chromium or Paseo */
            java.nio.file.Files.write(new File(tmp, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).toPath(),
                "1\n".getBytes(StandardCharsets.UTF_8));
            String rLvpChrom = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, zinkPath, GuestConfigLogic.LVP_VK_ICD);
            check(rLvpChrom.startsWith("LD=" + zinkPath + "|")
                && !rLvpChrom.contains("libvgbm.so")
                && !rLvpChrom.contains("--use-gl=angle")
                && !rLvpChrom.contains("--use-angle=vulkan")
                && !rLvpChrom.contains("--render-node-override"),
                "Chromium stays off ANGLE-Vulkan and vGBM when VK_DRIVER_FILES is software Lavapipe: " + rLvpChrom);

            String rSwColonChrom = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, zinkPath,
                GuestConfigLogic.LVP_VK_ICD + ":/usr/share/vulkan/icd.d/swrast_icd.json");
            check(rSwColonChrom.startsWith("LD=" + zinkPath + "|")
                && !rSwColonChrom.contains("--use-angle=vulkan")
                && !rSwColonChrom.contains("--render-node-override"),
                "Chromium stays off ANGLE-Vulkan and vGBM for colon-separated software ICDs: " + rSwColonChrom);

            String rLvpPaseo = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, paseoOn, zinkPath, GuestConfigLogic.LVP_VK_ICD);
            check(rLvpPaseo.startsWith("LD=" + zinkPath + "|")
                && !rLvpPaseo.contains("libvgbm.so")
                && !rLvpPaseo.contains("--use-angle=vulkan")
                && !rLvpPaseo.contains("--render-node-override"),
                "Paseo stays off ANGLE-Vulkan and vGBM when VK_DRIVER_FILES is software Lavapipe: " + rLvpPaseo);

            String rMixedChrom = runSandboxedLaunch(tmp, fakeDev, fakeDri, fakeHeap, globOn, zinkPath,
                GuestConfigLogic.LVP_VK_ICD + ":" + icd);
            check(rMixedChrom.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                && rMixedChrom.contains("[--use-gl=angle][--use-angle=vulkan]")
                && rMixedChrom.contains("[--render-node-override=/dev/dri/renderD191]"),
                "Chromium enables ANGLE-Vulkan and vGBM when hardware ICD accompanies Lavapipe: " + rMixedChrom);
        } finally {
            deleteRec(tmp);
        }

        /* 9. !KEY / unset KEY in AppOverride.extraEnv & compat env precedence over generics, under user extraEnv */
        String unsetScript = DesktopEntryLogic.buildLaunchScript(
            "demo", "demo", "", "demo.desktop", DesktopEntryLogic.RECIPE_NONE,
            "", true, true, true, "", "GDK_BACKEND=x11\n!GDK_BACKEND\nunset QT_QPA_PLATFORM\nFOO=bar\n!1BAD\n");
        check(unsetScript.contains("export GDK_BACKEND='x11'\n")
            && unsetScript.contains("unset GDK_BACKEND\n")
            && unsetScript.contains("unset QT_QPA_PLATFORM\n")
            && unsetScript.contains("export FOO='bar'\n")
            && !unsetScript.contains("1BAD")
            && !unsetScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "!KEY and unset KEY emit unset and clear earlier forced-X11 line in extraEnv");

        try {
            AppCompatLogic.Rules customRules = AppCompatLogic.parse(new ByteArrayInputStream((
                "{\"recipes\":{},\"env\":{"
                + "\"demoapp\":{\"DEMO_DEFAULT\":\"from-recipe\",\"QT_QPA_PLATFORM\":\"xcb\"}}}")
                .getBytes(StandardCharsets.UTF_8)));
            DesktopEntryLogic.setActiveRules(customRules);

            String defScript = DesktopEntryLogic.buildLaunchScript(
                "demoapp", "demoapp", "", "demoapp.desktop", DesktopEntryLogic.RECIPE_NONE,
                "", false, true, true, "", "");
            check(defScript.contains("[ -n \"${DEMO_DEFAULT+x}\" ] || export DEMO_DEFAULT='from-recipe'\n")
                && defScript.contains("[ -n \"${QT_QPA_PLATFORM+x}\" ] || export QT_QPA_PLATFORM='xcb'\n")
                && defScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
                "compat env injects safe defaults and triggers X11 Zink strip when QT_QPA_PLATFORM=xcb");

            String ovScript = DesktopEntryLogic.buildLaunchScript(
                "demoapp", "demoapp", "", "demoapp.desktop", DesktopEntryLogic.RECIPE_NONE,
                "", false, true, true, "", "DEMO_DEFAULT=user-win\n!QT_QPA_PLATFORM\n");
            int idxDef = ovScript.indexOf("DEMO_DEFAULT='from-recipe'");
            int idxUsr = ovScript.indexOf("export DEMO_DEFAULT='user-win'");
            check(idxDef >= 0 && idxUsr > idxDef
                && ovScript.contains("unset QT_QPA_PLATFORM\n")
                && !ovScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
                "user extraEnv runs AFTER compat env and !QT_QPA_PLATFORM clears its X11 trigger");

            if (new File("/bin/sh").canExecute()) {
                String probe = ovScript.replace("exec demoapp",
                    "printf 'D=%s|Q=%s' \"${DEMO_DEFAULT-UNSET}\" \"${QT_QPA_PLATFORM-UNSET}\"");
                ProcessBuilder pbOv = new ProcessBuilder("/bin/sh", "-c", probe);
                pbOv.environment().remove("DEMO_DEFAULT");
                pbOv.environment().remove("QT_QPA_PLATFORM");
                Process pOv = pbOv.start();
                String outOv = new String(pOv.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                check(pOv.waitFor() == 0 && "D=user-win|Q=UNSET".equals(outOv),
                    "user extraEnv export and !KEY override compat env at runtime: " + outOv);
            }
        } finally {
            DesktopEntryLogic.setActiveRules(channelRules());
        }
    }

    private static String runSandboxedLaunch(File tmpRt, File fakeDev, File fakeDri, File fakeHeap,
                                             String rawScript, String initPreload, String vkIcd) throws Exception {
        String rewritten = rawScript
            .replace("/run/user/0", tmpRt.getAbsolutePath())
            .replace("/dev/dri/renderD128", new File(fakeDri, "renderD128").getAbsolutePath())
            .replace("/dev/kgsl-3d0", new File(fakeDev, "kgsl-3d0").getAbsolutePath())
            .replace("/dev/mali0", new File(fakeDev, "mali0").getAbsolutePath())
            .replace("/dev/dma_heap/system", new File(fakeHeap, "system").getAbsolutePath());
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", rewritten);
        if (initPreload == null) pb.environment().remove("LD_PRELOAD");
        else pb.environment().put("LD_PRELOAD", initPreload);
        if (vkIcd == null) pb.environment().remove("VK_DRIVER_FILES");
        else pb.environment().put("VK_DRIVER_FILES", vkIcd);
        pb.environment().remove("VK_ICD_FILENAMES");
        pb.environment().remove("ORONIX_ENABLE_VGBM");
        pb.environment().remove("ORONIX_DISABLE_VGBM");
        pb.environment().remove("PASEO_ELECTRON_FLAGS");
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        int rc = p.waitFor();
        check(rc == 0, "sandboxed launch sh exit " + rc);
        return new String(out, StandardCharsets.UTF_8);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private static void testX11LavapipeFallbackInShell() throws Exception {
        File tmp = java.nio.file.Files.createTempDirectory("oronix-x11-lvp-").toFile();
        try {
            File fakeLvp = new File(tmp, "lvp_icd.aarch64.json");
            String lvpPath = fakeLvp.getAbsolutePath();
            String hwIcd = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";

            String x11Raw = DesktopEntryLogic.buildLaunchScript(
                "demo", "demo", "Demo", "demo.desktop", DesktopEntryLogic.RECIPE_X11,
                "", false, true, true, "", "");
            String x11Probe = x11Raw.replace(GuestConfigLogic.LVP_VK_ICD, lvpPath)
                .replace("exec demo", "printf 'DF=%s|IF=%s' \"${VK_DRIVER_FILES-UNSET}\" \"${VK_ICD_FILENAMES-UNSET}\"");

            /* Missing lvp_icd.aarch64.json -> safe no-op */
            check(("DF=" + hwIcd + "|IF=" + hwIcd).equals(evalVkLaunchScript(hwIcd, hwIcd, x11Probe)),
                "X11 lavapipe fallback stays no-op when lvp_icd file is missing");

            /* Present lvp_icd.aarch64.json -> appended when VK vars are set */
            java.nio.file.Files.write(fakeLvp.toPath(), "{}\n".getBytes(StandardCharsets.UTF_8));
            check(("DF=" + hwIcd + ":" + lvpPath + "|IF=" + hwIcd + ":" + lvpPath).equals(
                    evalVkLaunchScript(hwIcd, hwIcd, x11Probe)),
                "X11 lavapipe fallback appends lvp_icd to both VK_DRIVER_FILES and VK_ICD_FILENAMES");

            /* Already contains lvp_icd -> not duplicated */
            check(("DF=" + hwIcd + ":" + lvpPath + "|IF=" + lvpPath).equals(
                    evalVkLaunchScript(hwIcd + ":" + lvpPath, lvpPath, x11Probe)),
                "X11 lavapipe fallback deduplicates existing lvp_icd");

            /* Unset VK vars -> stay unset */
            check("DF=UNSET|IF=UNSET".equals(evalVkLaunchScript(null, null, x11Probe)),
                "X11 lavapipe fallback leaves unset VK vars unset");

            /* Per-app extraEnv overrides X11 lavapipe fallback */
            String x11Override = DesktopEntryLogic.buildLaunchScript(
                "demo", "demo", "Demo", "demo.desktop", DesktopEntryLogic.RECIPE_X11,
                "", false, true, true, "", "VK_DRIVER_FILES=/custom/only.json\n!VK_ICD_FILENAMES\n")
                .replace(GuestConfigLogic.LVP_VK_ICD, lvpPath)
                .replace("exec demo", "printf 'DF=%s|IF=%s' \"${VK_DRIVER_FILES-UNSET}\" \"${VK_ICD_FILENAMES-UNSET}\"");
            check("DF=/custom/only.json|IF=UNSET".equals(evalVkLaunchScript(hwIcd, hwIcd, x11Override)),
                "per-app extraEnv overrides X11 lavapipe fallback");

            /* Wayland app keeps VK_DRIVER_FILES untouched */
            String wlProbe = DesktopEntryLogic.buildLaunchScript(
                "demo", "demo", "Demo", "demo.desktop", DesktopEntryLogic.RECIPE_NONE,
                "", false, true, true, "", "")
                .replace(GuestConfigLogic.LVP_VK_ICD, lvpPath)
                .replace("exec demo", "printf 'DF=%s|IF=%s' \"${VK_DRIVER_FILES-UNSET}\" \"${VK_ICD_FILENAMES-UNSET}\"");
            check(("DF=" + hwIcd + "|IF=" + hwIcd).equals(evalVkLaunchScript(hwIcd, hwIcd, wlProbe)),
                "Wayland app does not append lvp_icd to VK_DRIVER_FILES");
        } finally {
            deleteRec(tmp);
        }
    }

    private static String evalVkLaunchScript(String vkDriverFiles, String vkIcdFilenames, String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
        if (vkDriverFiles == null) pb.environment().remove("VK_DRIVER_FILES");
        else pb.environment().put("VK_DRIVER_FILES", vkDriverFiles);
        if (vkIcdFilenames == null) pb.environment().remove("VK_ICD_FILENAMES");
        else pb.environment().put("VK_ICD_FILENAMES", vkIcdFilenames);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        int rc = p.waitFor();
        check(rc == 0, "vk sh exit " + rc);
        return new String(out, StandardCharsets.UTF_8);
    }

    private static String evalEnvLaunchScript(String key, String initialVal, String script) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
            if (initialVal == null) pb.environment().remove(key);
            else pb.environment().put(key, initialVal);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "env sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("env sh eval failed: " + e.getMessage(), e);
        }
    }

    private static String evalLaunchScript(String initialAppImageEnv, String script) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
            if (initialAppImageEnv == null) pb.environment().remove("APPIMAGE_EXTRACT_AND_RUN");
            else pb.environment().put("APPIMAGE_EXTRACT_AND_RUN", initialAppImageEnv);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("sh eval failed: " + e.getMessage(), e);
        }
    }

    private static void testPathFallbackInShell() throws Exception {
        String launchRoot = DesktopEntryLogic.buildLaunchScript(
            "demo", "demo", "Demo", "demo.desktop", "", true, true, true, "", "");
        String launchUser = DesktopEntryLogic.buildLaunchScript(
            "demo", "demo", "Demo", "demo.desktop", "", false, true, true, "", "");
        String probeRoot = launchRoot.replace("exec demo", "printf '%s' \"$PATH\"");
        String probeUser = launchUser.replace("exec demo", "printf '%s' \"$PATH\"");

        /* 1. Unset HOME & unset PATH under set -eu */
        String rUnset = evalPathStrict(null, null, probeRoot);
        check("/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rUnset),
            "unset HOME+PATH under set -eu populates root fallback with profile before runtime: " + rUnset);

        /* 2. Empty HOME & empty PATH under set -eu */
        String rEmpty = evalPathStrict("", "", probeRoot);
        check("/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rEmpty),
            "empty HOME+PATH under set -eu populates root fallback: " + rEmpty);

        /* 3. Root HOME with bare Alpine PATH (zz-oronix-nix.sh missing/skipped) */
        String rRootBare = evalPathStrict("/root", "/usr/bin:/bin", probeRoot);
        check("/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rRootBare),
            "root bare PATH gets profile before runtime before default: " + rRootBare);

        /* 4. Non-root HOME with bare PATH uses $HOME (never hardcoded /root) */
        String rUserBare = evalPathStrict("/home/alice", "/usr/bin:/bin", probeUser);
        check("/home/alice/.nix-profile/bin:/home/alice/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rUserBare),
            "non-root bare PATH uses $HOME without hardcoding /root: " + rUserBare);

        /* 5. Already populated zz-oronix-nix.sh PATH stays verbatim with zero duplicates */
        String zzPath = "/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:/root/.local/state/oronix/runtime/bin:/usr/bin:/bin";
        String rZz = evalPathStrict("/root", zzPath, probeRoot);
        check(zzPath.equals(rZz),
            "already-populated zz-oronix-nix.sh PATH is unchanged with no duplicates: " + rZz);

        /* 6. Idempotent on second execution for both root and non-root */
        String doubleSnippet = DesktopEntryLogic.buildPathFallbackSnippet()
            + DesktopEntryLogic.buildPathFallbackSnippet()
            + "printf '%s' \"$PATH\"";
        check(rRootBare.equals(evalPathStrict("/root", "/usr/bin:/bin", doubleSnippet)),
            "double execution for root is idempotent");
        check(rUserBare.equals(evalPathStrict("/home/alice", "/usr/bin:/bin", doubleSnippet)),
            "double execution for non-root is idempotent");

        /* 7. Partial PATH: profile present, runtime & default missing -> keeps profile before runtime & no dupes */
        String rProfOnly = evalPathStrict("/root", "/custom:/root/.nix-profile/bin:/usr/bin:/bin", probeRoot);
        check("/custom:/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rProfOnly),
            "partial PATH with profile keeps /custom first and profile before runtime: " + rProfOnly);

        /* 8. Partial PATH: profile alone with no trailing entries -> no trailing colon */
        String rProfAlone = evalPathStrict("/home/bob", "/home/bob/.nix-profile/bin", probeUser);
        check("/home/bob/.nix-profile/bin:/home/bob/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin".equals(rProfAlone),
            "partial PATH with sole profile adds runtime/default cleanly without trailing colon: " + rProfAlone);

        /* 9. Partial PATH: runtime present, profile & default missing -> prepends profile before runtime */
        String rRtOnly = evalPathStrict("/root", "/root/.local/state/oronix/runtime/bin:/usr/bin:/bin", probeRoot);
        check("/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:/root/.local/state/oronix/runtime/bin:/usr/bin:/bin".equals(rRtOnly),
            "partial PATH with runtime prepends profile before runtime without duplicating runtime: " + rRtOnly);

        /* 10. HOME with spaces stays quoted and set -eu safe */
        String rSpace = evalPathStrict("/tmp/my home", "/usr/bin:/bin", probeUser);
        check("/tmp/my home/.nix-profile/bin:/tmp/my home/.local/state/oronix/runtime/bin:/nix/var/nix/profiles/default/bin:/usr/bin:/bin".equals(rSpace),
            "HOME containing spaces works safely under set -eu: " + rSpace);

        /* 11. Temporary shell variables are cleaned up */
        String leakProbe = DesktopEntryLogic.buildPathFallbackSnippet()
            + "printf '%s|%s|%s|%s|%s|%s|%s' "
            + "\"${_oronix_home-U}\" \"${_oronix_prof-U}\" \"${_oronix_add-U}\" "
            + "\"${_oronix_pd-U}\" \"${_oronix_p-U}\" \"${_oronix_pre-U}\" \"${_oronix_post-U}\"";
        check("U|U|U|U|U|U|U".equals(evalPathStrict("/root", "/usr/bin:/bin", leakProbe)),
            "PATH fallback unsets all temporary variables (missing-profile branch)");
        check("U|U|U|U|U|U|U".equals(evalPathStrict("/root", "/root/.nix-profile/bin:/usr/bin:/bin", leakProbe)),
            "PATH fallback unsets all temporary variables (present-profile branch)");
    }

    private static String evalPathStrict(String home, String initPath, String script) throws Exception {
        StringBuilder full = new StringBuilder();
        if (home == null) full.append("unset HOME\n");
        if (initPath == null) full.append("unset PATH\n");
        full.append(script);
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-eu", "-c", full.toString());
        if (home == null) pb.environment().remove("HOME");
        else pb.environment().put("HOME", home);
        if (initPath == null) pb.environment().remove("PATH");
        else pb.environment().put("PATH", initPath);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        byte[] err = p.getErrorStream().readAllBytes();
        int rc = p.waitFor();
        check(rc == 0, "strict /bin/sh -eu exit " + rc + " stderr=" + new String(err, StandardCharsets.UTF_8));
        return new String(out, StandardCharsets.UTF_8);
    }
}
