package today.honkai.oronix.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The packages channel's {@code store.json}: curated items keyed by attribute name, their categories,
 * and the store path (plus {@code .drv} for unfree items) each one installs.
 */
public final class StoreCatalogLogic {
    public static final String CATEGORY_ALL = "all";

    private StoreCatalogLogic() {}

    public static final class LocalizedText {
        public final String en;
        public final String zh;

        public LocalizedText(String en, String zh) {
            this.en = en != null ? en : "";
            this.zh = zh != null ? zh : "";
        }

        public String resolve(boolean preferChinese) {
            if (preferChinese && !zh.isEmpty()) return zh;
            return !en.isEmpty() ? en : zh;
        }
    }

    public static final class Category {
        public final String id;
        public final LocalizedText name;

        Category(String id, LocalizedText name) {
            this.id = id;
            this.name = name;
        }

        public String displayName(boolean preferChinese) {
            String s = name.resolve(preferChinese);
            return !s.isEmpty() ? s : id;
        }
    }

    public static final class Item {
        public final String attr;
        public final LocalizedText name;
        public final LocalizedText description;
        public final List<String> categories;
        public final List<String> tags;
        public final String version;
        public final boolean unfree;
        public final String out;
        /** The derivation to build on the device; set for unfree items, which no binary cache serves. */
        public final String drv;

        Item(String attr, LocalizedText name, LocalizedText description, List<String> categories,
             List<String> tags, String version, boolean unfree, String out, String drv) {
            this.attr = attr;
            this.name = name;
            this.description = description;
            this.categories = Collections.unmodifiableList(categories);
            this.tags = Collections.unmodifiableList(tags);
            this.version = version;
            this.unfree = unfree;
            this.out = out;
            this.drv = drv;
        }

        public String displayName(boolean preferChinese) {
            String s = name.resolve(preferChinese);
            return !s.isEmpty() ? s : attr;
        }

        public String displayDescription(boolean preferChinese) {
            return description.resolve(preferChinese);
        }

        public boolean inCategory(String categoryId) {
            return categoryId == null || categoryId.isEmpty() || CATEGORY_ALL.equals(categoryId)
                || categories.contains(categoryId);
        }
    }

    public static final class Catalog {
        public static final Catalog EMPTY = new Catalog(Collections.emptyList(), Collections.emptyMap());

        public final List<Category> categories;
        public final List<Item> items;
        private final Map<String, Item> byAttr;

        Catalog(List<Category> categories, Map<String, Item> byAttr) {
            this.categories = Collections.unmodifiableList(categories);
            this.byAttr = Collections.unmodifiableMap(byAttr);
            this.items = Collections.unmodifiableList(new ArrayList<>(byAttr.values()));
        }

        public boolean isEmpty() {
            return items.isEmpty();
        }

        /** The item named {@code attr}, or {@code null}. */
        public Item item(String attr) {
            return byAttr.get(attr);
        }
    }

    public static Catalog parse(InputStream in) throws IOException {
        JsonStream js = new JsonStream(in);
        List<Category> categories = new ArrayList<>();
        Map<String, Item> items = new LinkedHashMap<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("categories".equals(k)) {
                readCategories(js, categories);
            } else if ("items".equals(k)) {
                readItems(js, items);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return new Catalog(categories, items);
    }

    private static void readCategories(JsonStream js, List<Category> out) throws IOException {
        js.expect('[');
        while (!js.tryConsume(']')) {
            String id = "";
            LocalizedText name = new LocalizedText("", "");
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("id".equals(k)) id = js.readString();
                else if ("name".equals(k)) name = readLocalizedText(js);
                else js.skipValue(0);
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            out.add(new Category(id, name));
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readItems(JsonStream js, Map<String, Item> out) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String attr = js.readString();
            js.expect(':');
            out.put(attr, readItem(js, attr));
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static Item readItem(JsonStream js, String attr) throws IOException {
        LocalizedText name = new LocalizedText("", "");
        LocalizedText description = new LocalizedText("", "");
        List<String> categories = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        String version = "";
        boolean unfree = false;
        String out = "";
        String drv = "";
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k)) name = readLocalizedText(js);
            else if ("description".equals(k)) description = readLocalizedText(js);
            else if ("categories".equals(k)) readStrings(js, categories);
            else if ("tags".equals(k)) readStrings(js, tags);
            else if ("version".equals(k)) version = js.readString();
            else if ("unfree".equals(k)) unfree = js.readBooleanOrSkip();
            else if ("out".equals(k)) out = js.readString();
            else if ("drv".equals(k)) drv = js.readString();
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (!NixCommonLogic.isValidStorePath(out)) throw new IOException("Invalid store path for " + attr);
        if (!drv.isEmpty() && !NixCommonLogic.isValidStorePath(drv)) {
            throw new IOException("Invalid derivation for " + attr);
        }
        return new Item(attr, name, description, categories, tags, version, unfree, out, drv);
    }

    private static LocalizedText readLocalizedText(JsonStream js) throws IOException {
        String en = "";
        String zh = "";
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("en".equals(k)) en = js.readString();
            else if ("zh-CN".equals(k)) zh = js.readString();
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return new LocalizedText(en, zh);
    }

    private static void readStrings(JsonStream js, List<String> out) throws IOException {
        js.expect('[');
        while (!js.tryConsume(']')) {
            out.add(js.readString());
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    /** Categories that hold at least one item, in catalog order. */
    public static List<Category> visibleCategories(Catalog catalog) {
        Set<String> present = new HashSet<>();
        for (Item it : catalog.items) present.addAll(it.categories);
        List<Category> out = new ArrayList<>();
        for (Category c : catalog.categories) {
            if (present.contains(c.id)) out.add(c);
        }
        return out;
    }

    /**
     * Items in {@code categoryId} ("all" for every item) matching every token of {@code rawQuery}, ranked:
     * exact attribute, then prefix or exact tag, then names and tags, then descriptions.
     */
    public static List<Item> filter(Catalog catalog, String categoryId, String rawQuery) {
        String q = rawQuery != null ? rawQuery.trim().toLowerCase(Locale.ROOT) : "";
        List<List<Item>> tiers = new ArrayList<>();
        for (int i = 0; i < 4; i++) tiers.add(new ArrayList<>());
        String[] tokens = q.isEmpty() ? new String[0] : q.split("\\s+");
        for (Item it : catalog.items) {
            if (!it.inCategory(categoryId)) continue;
            int tier = q.isEmpty() ? 0 : matchTier(it, q, tokens);
            if (tier >= 0) tiers.get(tier).add(it);
        }
        List<Item> out = new ArrayList<>();
        for (List<Item> bucket : tiers) out.addAll(bucket);
        return out;
    }

    private static int matchTier(Item it, String q, String[] tokens) {
        String attr = it.attr.toLowerCase(Locale.ROOT);
        String nameEn = it.name.en.toLowerCase(Locale.ROOT);
        String nameZh = it.name.zh.toLowerCase(Locale.ROOT);
        if (attr.equals(q)) return 0;
        boolean exactTag = false;
        StringBuilder tagHay = new StringBuilder();
        for (String tag : it.tags) {
            String lt = tag.toLowerCase(Locale.ROOT);
            if (lt.equals(q)) exactTag = true;
            tagHay.append(' ').append(lt);
        }
        if (exactTag || attr.startsWith(q) || nameEn.startsWith(q) || nameZh.startsWith(q)) return 1;
        String primary = attr + ' ' + nameEn + ' ' + nameZh + tagHay;
        if (containsAll(primary, tokens)) return 2;
        String all = primary + ' ' + it.description.en.toLowerCase(Locale.ROOT)
            + ' ' + it.description.zh.toLowerCase(Locale.ROOT);
        return containsAll(all, tokens) ? 3 : -1;
    }

    private static boolean containsAll(String hay, String[] tokens) {
        for (String tok : tokens) {
            if (!hay.contains(tok)) return false;
        }
        return true;
    }
}
