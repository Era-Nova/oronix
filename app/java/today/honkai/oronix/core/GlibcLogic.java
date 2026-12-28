package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The glibc rule for bases: a base's graphics driver is loaded into the instance's programs, so it must not need
 * a newer glibc than any of them runs on; a closure that holds several glibcs is bounded by its oldest. Versions are {@code major.minor}, the granularity of glibc symbol versions.
 */
public final class GlibcLogic {
    private static final Pattern GLIBC_PATH =
        Pattern.compile("^/nix/store/[0-9a-z]{32}-glibc-(\\d+)\\.(\\d+)(?:\\.\\d+)?(?:-\\d+)?(?:-[a-z]+)?$");
    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.\\d+)?$");

    private GlibcLogic() {}

    /** The glibc version a store path of glibc carries, or {@code ""} for any other path. */
    public static String versionOf(String storePath) {
        Matcher m = GLIBC_PATH.matcher(storePath != null ? storePath.trim() : "");
        return m.matches() ? m.group(1) + "." + m.group(2) : "";
    }

    /** Orders two {@code major.minor} versions; both must be valid. */
    public static int compare(String a, String b) {
        int[] x = parse(a);
        int[] y = parse(b);
        return x[0] != y[0] ? Integer.compare(x[0], y[0]) : Integer.compare(x[1], y[1]);
    }

    public static boolean isValidVersion(String v) {
        return v != null && VERSION.matcher(v).matches();
    }

    private static int[] parse(String v) {
        Matcher m = VERSION.matcher(v != null ? v : "");
        if (!m.matches()) throw new IllegalArgumentException("Invalid glibc version: " + v);
        return new int[] { Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) };
    }

    /** Prints {@code <path>\t<glibc path>} for every glibc in the closure of each of {@code storePaths}. */
    public static String buildClosureGlibcCmd(List<String> storePaths) {
        StringBuilder sb = new StringBuilder("set -ef; for p in");
        for (String p : storePaths) {
            if (!NixCommonLogic.isValidStorePath(p)) throw new IllegalArgumentException("Invalid store path: " + p);
            sb.append(' ').append(GuestConfigLogic.shQuote(p));
        }
        sb.append("; do r=$(nix-store -qR \"$p\"); for l in $r; do case \"$l\" in")
            .append(" */nix/store/*-glibc-[0-9]*) printf '%s\\t%s\\n' \"$p\" \"$l\";; esac; done; done");
        return sb.toString();
    }

    /** The oldest and newest glibc in a closure. */
    public static final class Range {
        public final String oldest;
        public final String newest;

        Range(String oldest, String newest) {
            this.oldest = oldest;
            this.newest = newest;
        }
    }

    /** The glibc range in the closure of each path, from {@link #buildClosureGlibcCmd}'s output. */
    public static Map<String, Range> parseClosureGlibc(String output) {
        Map<String, Range> ranges = new LinkedHashMap<>();
        for (String line : (output != null ? output : "").split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String path = line.substring(0, tab).trim();
            String v = versionOf(line.substring(tab + 1));
            if (v.isEmpty()) continue;
            Range cur = ranges.get(path);
            ranges.put(path, cur == null ? new Range(v, v)
                : new Range(compare(v, cur.oldest) < 0 ? v : cur.oldest, compare(v, cur.newest) > 0 ? v : cur.newest));
        }
        return ranges;
    }

    /** The paths whose oldest glibc is older than {@code driverGlibc}. */
    public static List<String> olderThan(Map<String, Range> ranges, String driverGlibc) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Range> e : ranges.entrySet()) {
            if (compare(e.getValue().oldest, driverGlibc) < 0) out.add(e.getKey());
        }
        return out;
    }
}
