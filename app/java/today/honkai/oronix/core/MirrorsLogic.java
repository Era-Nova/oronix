package today.honkai.oronix.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The packages channel's {@code mirrors.json}: Nix binary cache mirrors, GitHub download accelerators and the
 * default mirror per app language. The APK carries the copy built at release for the time before the channel
 * is fetched.
 */
public final class MirrorsLogic {
    private MirrorsLogic() {}

    public static final String MIRRORS_JSON = "mirrors.json";
    public static final String ASSET_PATH = "mirrors/" + MIRRORS_JSON;
    public static final String ANY_LANGUAGE = "*";

    public static final class Mirrors {
        /** Mirror id → mirror, in file order. */
        public final Map<String, MirrorLogic.MirrorSpec> nix;
        /** GitHub download accelerator prefixes, in the order clients try them. */
        public final List<String> github;
        /** Language subtag (or {@link #ANY_LANGUAGE}) → mirror id. */
        public final Map<String, String> defaults;

        Mirrors(Map<String, MirrorLogic.MirrorSpec> nix, List<String> github, Map<String, String> defaults) {
            this.nix = Collections.unmodifiableMap(nix);
            this.github = Collections.unmodifiableList(github);
            this.defaults = Collections.unmodifiableMap(defaults);
        }

        /** The mirror a fresh install starts on for {@code langTag}, such as {@code zh-CN}. */
        public String defaultMirrorId(String langTag) {
            String tag = langTag != null ? langTag.trim().replace('_', '-').toLowerCase(Locale.ROOT) : "";
            String id = defaults.get(tag);
            int dash = tag.indexOf('-');
            if (id == null && dash > 0) id = defaults.get(tag.substring(0, dash));
            return id != null ? id : defaults.get(ANY_LANGUAGE);
        }
    }

    private static volatile Mirrors active;

    public static void setActive(Mirrors mirrors) {
        active = mirrors;
    }

    /**
     * The mirrors in effect. The app sets them at start; off Android they come from the APK asset in the working
     * directory.
     */
    public static Mirrors active() {
        Mirrors cur = active;
        if (cur != null) return cur;
        synchronized (MirrorsLogic.class) {
            if (active == null) {
                try (InputStream in = new FileInputStream(new File("app/assets", ASSET_PATH))) {
                    active = parse(in);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return active;
        }
    }

    public static Mirrors parse(InputStream in) throws IOException {
        JsonStream js = new JsonStream(in);
        Map<String, MirrorLogic.MirrorSpec> nix = new LinkedHashMap<>();
        List<String> github = new ArrayList<>();
        Map<String, String> defaults = new LinkedHashMap<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("nix".equals(k)) {
                js.expect('{');
                while (!js.tryConsume('}')) {
                    String id = js.readString();
                    js.expect(':');
                    nix.put(id, readMirror(js, id));
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
            } else if ("github".equals(k)) {
                js.expect('[');
                while (!js.tryConsume(']')) {
                    github.add(httpsUrl(js.readString(), "github"));
                    if (!js.tryConsume(',')) { js.expect(']'); break; }
                }
            } else if ("defaults".equals(k)) {
                js.expect('{');
                while (!js.tryConsume('}')) {
                    String lang = js.readString();
                    js.expect(':');
                    defaults.put(lang, js.readString());
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        for (MirrorLogic.MirrorSpec m : nix.values()) {
            if (!m.backup.isEmpty() && !nix.containsKey(m.backup)) {
                throw new IOException("Mirror " + m.id + " backup: no mirror " + m.backup);
            }
        }
        if (!defaults.containsKey(ANY_LANGUAGE)) throw new IOException("mirrors.json lacks a default for " + ANY_LANGUAGE);
        for (Map.Entry<String, String> e : defaults.entrySet()) {
            if (!nix.containsKey(e.getValue())) {
                throw new IOException("Default mirror for " + e.getKey() + ": no mirror " + e.getValue());
            }
        }
        return new Mirrors(nix, github, defaults);
    }

    private static MirrorLogic.MirrorSpec readMirror(JsonStream js, String id) throws IOException {
        String name = "", store = "", channels = "", region = "", backup = "";
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            switch (k) {
                case "name": name = js.readString(); break;
                case "store": store = httpsUrl(js.readString(), id + " store"); break;
                case "channels": channels = httpsUrl(js.readString(), id + " channels"); break;
                case "region": region = js.readString(); break;
                case "backup": backup = js.readString(); break;
                default: js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (store.isEmpty() || channels.isEmpty()) throw new IOException("Mirror " + id + " lacks store or channels");
        return new MirrorLogic.MirrorSpec(id, name, store, channels, region, backup);
    }

    private static String httpsUrl(String raw, String what) throws IOException {
        String url = MirrorLogic.normalizeUrl(raw);
        if (!url.startsWith("https://")) throw new IOException("Mirror " + what + " is not an https URL: " + raw);
        return url;
    }
}
