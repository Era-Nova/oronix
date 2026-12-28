package today.honkai.oronix.template;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.NixStoreLogic;

/** Itemizes what a third-party template would change, for the review before it is applied. */
public final class TemplateRiskLogic {
    private TemplateRiskLogic() {}

    public static final class CustomAppRisk {
        public final String key;
        public final String name;
        public final String exec;
        public final boolean terminal;
        public final String workDir;

        public CustomAppRisk(String key, String name, String exec, boolean terminal, String workDir) {
            this.key = key != null ? key : "";
            this.name = name != null ? name : "";
            this.exec = exec != null ? exec : "";
            this.terminal = terminal;
            this.workDir = workDir != null ? workDir : "";
        }
    }

    public static final class PresetRiskSummary {
        public final List<CustomAppRisk> customApps;
        public final List<String> extraEnvLines;
        public final List<String> extraArgsEntries;
        public final List<String> unfreePackages;
        public final List<String> customSourcePackages;
        public final List<String> strippedDangerousEnvKeys;

        public PresetRiskSummary(List<CustomAppRisk> customApps,
                                 List<String> extraEnvLines,
                                 List<String> extraArgsEntries,
                                 List<String> unfreePackages,
                                 List<String> customSourcePackages,
                                 List<String> strippedDangerousEnvKeys) {
            this.customApps = Collections.unmodifiableList(new ArrayList<>(customApps));
            this.extraEnvLines = Collections.unmodifiableList(new ArrayList<>(extraEnvLines));
            this.extraArgsEntries = Collections.unmodifiableList(new ArrayList<>(extraArgsEntries));
            this.unfreePackages = Collections.unmodifiableList(new ArrayList<>(unfreePackages));
            this.customSourcePackages = Collections.unmodifiableList(new ArrayList<>(customSourcePackages));
            this.strippedDangerousEnvKeys = Collections.unmodifiableList(new ArrayList<>(strippedDangerousEnvKeys));
        }

        public boolean hasCustomApps() { return !customApps.isEmpty(); }
        public boolean hasExtraEnvOrArgs() { return !extraEnvLines.isEmpty() || !extraArgsEntries.isEmpty(); }
        public boolean hasUnfreePackages() { return !unfreePackages.isEmpty(); }
        public boolean hasCustomSourcePackages() { return !customSourcePackages.isEmpty(); }
        public boolean hasStrippedDangerousEnvKeys() { return !strippedDangerousEnvKeys.isEmpty(); }

        public boolean hasSensitiveItems() {
            return hasCustomApps()
                || hasExtraEnvOrArgs()
                || hasUnfreePackages()
                || hasCustomSourcePackages()
                || hasStrippedDangerousEnvKeys();
        }
    }

    /** Extracts dangerous environment variable keys from raw {@code extraEnv} text into {@code out}. */
    static void collectDangerousEnvKeys(String rawExtraEnv, List<String> out) {
        if (rawExtraEnv == null || rawExtraEnv.trim().isEmpty() || out == null) return;
        for (String raw : rawExtraEnv.split("\\r?\\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String k;
            if (s.startsWith("!")) {
                k = s.substring(1).trim();
            } else if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                k = s.substring(5).trim();
            } else {
                int eq = s.indexOf('=');
                if (eq <= 0) continue;
                k = s.substring(0, eq).trim();
            }
            if (GuestConfigLogic.isValidEnvKey(k) && GuestConfigLogic.isDangerousEnvKey(k) && !out.contains(k)) {
                out.add(k);
            }
        }
    }

    /**
     * Inspects a preset spec and itemizes all sensitive third-party items (custom app launchers,
     * filtered safe extraEnv lines, stripped dangerous env keys, per-app extraArgs, unfree packages,
     * and non-builtin custom Nix source packages).
     */
    public static PresetRiskSummary inspectRisks(TemplateLogic.TemplateSpec spec) {
        if (spec == null) {
            return new PresetRiskSummary(
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        List<CustomAppRisk> customApps = new ArrayList<>();
        for (TemplateLogic.TemplateCustomApp ca : spec.customApps) {
            if (ca != null && ca.isValid()) {
                customApps.add(new CustomAppRisk(ca.key, ca.name, ca.exec, ca.terminal, ca.workDir));
            }
        }

        List<String> extraEnvLines = new ArrayList<>();
        LinkedHashSet<String> strippedSet = new LinkedHashSet<>(spec.strippedDangerousEnvKeys);
        List<String> tmpDanger = new ArrayList<>();

        if (spec.extraEnv != null && !spec.extraEnv.trim().isEmpty()) {
            collectDangerousEnvKeys(spec.extraEnv, tmpDanger);
            strippedSet.addAll(tmpDanger);
            String safeInstEnv = GuestConfigLogic.filterSafeExtraEnv(spec.extraEnv);
            if (!safeInstEnv.isEmpty()) {
                for (String line : safeInstEnv.split("\\r?\\n")) {
                    String t = line.trim();
                    if (!t.isEmpty()) extraEnvLines.add(t);
                }
            }
        }

        List<String> extraArgsEntries = new ArrayList<>();
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : spec.appOverrides.entrySet()) {
            String appKey = e.getKey();
            TemplateLogic.TemplateAppOverride ov = e.getValue();
            if (appKey == null || appKey.isEmpty() || ov == null) continue;
            if (ov.extraEnv != null && !ov.extraEnv.trim().isEmpty()) {
                tmpDanger.clear();
                collectDangerousEnvKeys(ov.extraEnv, tmpDanger);
                strippedSet.addAll(tmpDanger);
                String safeAppEnv = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
                if (!safeAppEnv.isEmpty()) {
                    for (String line : safeAppEnv.split("\\r?\\n")) {
                        String t = line.trim();
                        if (!t.isEmpty()) extraEnvLines.add(appKey + ": " + t);
                    }
                }
            }
            if (ov.extraArgs != null && !ov.extraArgs.trim().isEmpty()) {
                extraArgsEntries.add(appKey + ": " + ov.extraArgs.trim());
            }
        }

        List<String> unfreePackages = new ArrayList<>();
        List<String> customSourcePackages = new ArrayList<>();
        for (TemplateLogic.TemplatePkg pkg : spec.packages) {
            if (pkg == null || !pkg.isValid()) continue;
            String ref = pkg.sourceId + "#" + pkg.attr;
            if (pkg.allowUnfree) unfreePackages.add(ref);
            if (!NixStoreLogic.isBuiltinSourceId(pkg.sourceId)) customSourcePackages.add(ref);
        }

        return new PresetRiskSummary(
            customApps, extraEnvLines, extraArgsEntries,
            unfreePackages, customSourcePackages, new ArrayList<>(strippedSet));
    }
}
