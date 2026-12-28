package today.honkai.oronix.distro;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.core.JsonStream;

/**
 * App compatibility rules from the packages channel's {@code compat.json}: which launch recipe applies to
 * which app names, and per-app default environment variables. Recipes the app does not know are ignored.
 */
public final class AppCompatLogic {
    public static final String FIREFOX = "firefox";
    public static final String ELECTRON = "electron";
    public static final String VSCODE = "vscode";
    public static final String ZED = "zed";
    public static final String X11 = "x11";
    public static final String WINE = "wine";
    public static final String PASEO = "paseo";

    public static final Rules EMPTY = new Rules(Collections.emptyMap(), Collections.emptyMap());

    private AppCompatLogic() {}

    public static final class Rules {
        private final Map<String, Set<String>> recipes;
        private final Map<String, Map<String, String>> env;

        Rules(Map<String, Set<String>> recipes, Map<String, Map<String, String>> env) {
            this.recipes = recipes;
            this.env = env;
        }

        /** Whether {@code recipe} lists {@code app} (already lower-cased). */
        public boolean has(String recipe, String app) {
            Set<String> apps = recipes.get(recipe);
            return apps != null && apps.contains(app);
        }

        /**
         * Default environment for an app, matched by exec name, desktop key without {@code .desktop}, then
         * the full key; later matches override earlier ones.
         */
        public Map<String, String> envFor(String execBase, String key) {
            if (env.isEmpty()) return Collections.emptyMap();
            String ex = execBase != null ? execBase.trim().toLowerCase(Locale.US) : "";
            String full = key != null ? key.trim().toLowerCase(Locale.US) : "";
            String stem = full.endsWith(".desktop") ? full.substring(0, full.length() - 8) : full;
            Map<String, String> merged = new LinkedHashMap<>();
            for (String name : new String[] { ex, stem, full }) {
                Map<String, String> vars = env.get(name);
                if (vars != null) merged.putAll(vars);
            }
            return merged;
        }
    }

    public static Rules parse(InputStream in) throws IOException {
        JsonStream js = new JsonStream(in);
        Map<String, Set<String>> recipes = new LinkedHashMap<>();
        Map<String, Map<String, String>> env = new LinkedHashMap<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("recipes".equals(key)) {
                readObject(js, name -> recipes.put(name, readNames(js)));
            } else if ("env".equals(key)) {
                readObject(js, app -> {
                    Map<String, String> vars = new LinkedHashMap<>();
                    readObject(js, var -> vars.put(var, js.readString()));
                    env.put(app, Collections.unmodifiableMap(vars));
                });
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new Rules(Collections.unmodifiableMap(recipes), Collections.unmodifiableMap(env));
    }

    private interface Member {
        void read(String name) throws IOException;
    }

    private static void readObject(JsonStream js, Member member) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String name = js.readString();
            js.expect(':');
            member.read(name);
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
    }

    private static Set<String> readNames(JsonStream js) throws IOException {
        Set<String> names = new HashSet<>();
        js.expect('[');
        while (!js.tryConsume(']')) {
            names.add(js.readString());
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
        return Collections.unmodifiableSet(names);
    }
}
