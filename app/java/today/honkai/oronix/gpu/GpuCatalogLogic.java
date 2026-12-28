package today.honkai.oronix.gpu;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;

/**
 * The packages channel's {@code gpu.json}: GPU drivers in probe order, each listing the GPUs it supports and its
 * versions as store paths. The app parses the device's GPU into a {@link GpuId}, matches it against the drivers'
 * match tables, and offers the first matching driver as the default on each side; the user may choose any other.
 */
public final class GpuCatalogLogic {
    private GpuCatalogLogic() {}

    /** File name of the driver list in the packages channel root. */
    public static final String GPU_JSON = "gpu.json";

    /** The two places a driver loads: the Android compositor (host) and Linux programs in instances (guest). */
    public enum Side {
        HOST("host"),
        GUEST("guest");

        public final String key;

        Side(String key) {
            this.key = key;
        }
    }

    /* ======================== GPU ID ======================== */

    private static final Pattern ADRENO = Pattern.compile("adreno[^0-9]*([0-9]+)");
    private static final Pattern MALI =
        Pattern.compile("(?:mali|immortalis)[^a-z0-9]*(g[0-9]+(?:[\\s-]*(?:ultra|premium|pro))?)");

    /** The device's GPU as drivers match it: {@code adreno 740}, {@code mali g76}, and the device vendor. */
    public static final class GpuId {
        public static final String ADRENO_GPU = "adreno";
        public static final String MALI_GPU = "mali";

        /** {@link #ADRENO_GPU}, {@link #MALI_GPU}, or {@code ""} for a GPU no driver can name. */
        public final String gpu;
        /** The Adreno number ({@code "740"}) or Mali model ({@code "g76"}, {@code "g1-ultra"}). */
        public final String model;
        /** Lower-case {@code Build.MANUFACTURER}. */
        public final String vendor;
        /** The {@code GL_RENDERER} string the id was parsed from. */
        public final String renderer;

        GpuId(String gpu, String model, String vendor, String renderer) {
            this.gpu = gpu;
            this.model = model;
            this.vendor = vendor;
            this.renderer = renderer;
        }

        /** Parses {@code GL_RENDERER} ({@code "Adreno (TM) 740"}, {@code "Mali-G715-Immortalis MC11"}). */
        public static GpuId parse(String renderer, String manufacturer) {
            String r = nn(renderer).trim();
            String vendor = nn(manufacturer).trim().toLowerCase(Locale.US);
            String lower = r.toLowerCase(Locale.US);
            Matcher a = ADRENO.matcher(lower);
            if (a.find()) return new GpuId(ADRENO_GPU, String.valueOf(Integer.parseInt(a.group(1))), vendor, r);
            Matcher m = MALI.matcher(lower);
            if (m.find()) return new GpuId(MALI_GPU, m.group(1).replaceAll("[\\s-]+", "-"), vendor, r);
            return new GpuId("", "", vendor, r);
        }

        public boolean named() {
            return !gpu.isEmpty();
        }

        /** {@code "Adreno 740"}, {@code "Mali-G76"}, or the renderer string for a GPU no driver can name. */
        public String display() {
            if (ADRENO_GPU.equals(gpu)) return "Adreno " + model;
            if (MALI_GPU.equals(gpu)) return "Mali-" + model.toUpperCase(Locale.US);
            return renderer;
        }

        int adrenoNumber() {
            return ADRENO_GPU.equals(gpu) ? Integer.parseInt(model) : -1;
        }
    }

    /* ======================== MODELS ======================== */

    /** One entry of a driver's match table; it holds when every field it gives holds. */
    public static final class Match {
        public final String gpu;
        public final List<String> models;
        public final int from;
        public final int to;
        public final List<String> vendors;
        /** Variables the guest gets with this driver on a GPU this entry matches. */
        public final Map<String, String> env;
        /** {@code false}: on these GPUs the driver's host build is not offered as the default. */
        public final boolean defaultHost;

        Match(String gpu, List<String> models, int from, int to, List<String> vendors, Map<String, String> env,
              boolean defaultHost) {
            this.gpu = gpu;
            this.models = models;
            this.from = from;
            this.to = to;
            this.vendors = vendors;
            this.env = env;
            this.defaultHost = defaultHost;
        }

        public boolean matches(GpuId id) {
            if (!gpu.equals(id.gpu)) return false;
            if (!models.isEmpty() && !models.contains(id.model)) return false;
            if (from >= 0 && id.adrenoNumber() < from) return false;
            if (to >= 0 && (id.adrenoNumber() < 0 || id.adrenoNumber() > to)) return false;
            return vendors.isEmpty() || vendors.contains(id.vendor);
        }
    }

    /** A driver version: its host and/or guest build as store paths. */
    public static final class Version {
        public final String driverId;
        public final String version;
        public final String date;
        public final String vulkanApiVersion;
        public final String hostOut;
        public final int hostMinApi;
        public final String guestOut;

        Version(String driverId, String version, String date, String vulkanApiVersion, String hostOut,
                int hostMinApi, String guestOut) {
            this.driverId = driverId;
            this.version = version;
            this.date = date;
            this.vulkanApiVersion = vulkanApiVersion;
            this.hostOut = hostOut;
            this.hostMinApi = hostMinApi;
            this.guestOut = guestOut;
        }

        public String out(Side side) {
            return side == Side.HOST ? hostOut : guestOut;
        }

        /** Whether it has a {@code side} build that runs on Android {@code sdkInt}. */
        public boolean suits(Side side, int sdkInt) {
            if (out(side).isEmpty()) return false;
            return side != Side.HOST || sdkInt <= 0 || hostMinApi <= sdkInt;
        }
    }

    public static final class Driver {
        public final String id;
        /** {@code turnip} or {@code panvk}: decides the library and ICD file names ({@link TurnipLogic}). */
        public final String kind;
        public final String name;
        public final String descriptionEn;
        public final String descriptionZh;
        public final List<Match> match;
        /** Newest first. */
        public final List<Version> versions;

        Driver(String id, String kind, String name, String descriptionEn, String descriptionZh, List<Match> match,
               List<Version> versions) {
            this.id = id;
            this.kind = kind;
            this.name = name;
            this.descriptionEn = descriptionEn;
            this.descriptionZh = descriptionZh;
            this.match = match;
            this.versions = versions;
        }

        public String description(boolean isChinese) {
            return isChinese && !descriptionZh.isEmpty() ? descriptionZh : descriptionEn;
        }

        /** The first entry of the match table that holds for {@code id}, or {@code null}. */
        public Match matchFor(GpuId id) {
            if (id == null) return null;
            for (Match m : match) {
                if (m.matches(id)) return m;
            }
            return null;
        }

        public boolean provides(Side side) {
            for (Version v : versions) {
                if (!v.out(side).isEmpty()) return true;
            }
            return false;
        }

        /** The newest version with a {@code side} build that runs on Android {@code sdkInt}, or {@code null}. */
        public Version newest(Side side, int sdkInt) {
            for (Version v : versions) {
                if (v.suits(side, sdkInt)) return v;
            }
            return null;
        }

        public Version version(String version) {
            for (Version v : versions) {
                if (v.version.equals(version)) return v;
            }
            return null;
        }
    }

    /** A driver chosen for a side, the match entry it was chosen by, and the version to install. */
    public static final class Choice {
        public final Driver driver;
        public final Match match;
        public final Version version;

        Choice(Driver driver, Match match, Version version) {
            this.driver = driver;
            this.match = match;
            this.version = version;
        }
    }

    public static final class GpuCatalog {
        /** In probe order. */
        public final List<Driver> drivers;

        public GpuCatalog(List<Driver> drivers) {
            this.drivers = drivers;
        }

        public Driver driver(String id) {
            for (Driver d : drivers) {
                if (d.id.equals(id)) return d;
            }
            return null;
        }

        /** The drivers whose match table holds for {@code id}, in probe order. */
        public List<Driver> matching(GpuId id) {
            List<Driver> out = new ArrayList<>();
            for (Driver d : drivers) {
                if (d.matchFor(id) != null) out.add(d);
            }
            return out;
        }

        /**
         * The default driver for {@code side}: the first matching driver with a {@code side} build for Android
         * {@code sdkInt}, skipping on the host side entries that set {@code defaultHost} to false.
         */
        public Choice defaultFor(GpuId id, Side side, int sdkInt) {
            for (Driver d : drivers) {
                Match m = d.matchFor(id);
                if (m == null || (side == Side.HOST && !m.defaultHost)) continue;
                Version v = d.newest(side, sdkInt);
                if (v != null) return new Choice(d, m, v);
            }
            return null;
        }

        /** The lowest Android API a default host build would need, or 0 when none is listed. */
        public int lowestDefaultHostMinApi(GpuId id) {
            int lowest = 0;
            for (Driver d : drivers) {
                Match m = d.matchFor(id);
                if (m == null || !m.defaultHost) continue;
                for (Version v : d.versions) {
                    if (v.hostOut.isEmpty() || v.hostMinApi <= 0) continue;
                    if (lowest == 0 || v.hostMinApi < lowest) lowest = v.hostMinApi;
                }
            }
            return lowest;
        }

        /**
         * The installed driver behind store path {@code out}. A channel build is named
         * {@code oronix-gpu-<side>-<driver id>-<version>}, so it is known by driver id and version even after the
         * channel moved to another store path or dropped that version.
         */
        public Installed identify(String out, Side side, boolean local) {
            if (out == null || out.isEmpty()) return Installed.NONE;
            if (local) return new Installed(out, "", "", null, true);
            String base = out.substring(out.lastIndexOf('/') + 1);
            int dash = base.indexOf('-');
            String name = dash >= 0 ? base.substring(dash + 1) : base;
            String prefix = "oronix-gpu-" + side.key + "-";
            Driver found = null;
            if (name.startsWith(prefix)) {
                String rest = name.substring(prefix.length());
                for (Driver d : drivers) {
                    if (rest.startsWith(d.id + "-") && (found == null || d.id.length() > found.id.length())) found = d;
                }
            }
            if (found == null) return new Installed(out, "", "", null, false);
            String version = name.substring(prefix.length() + found.id.length() + 1);
            return new Installed(out, found.id, version, found.version(version), false);
        }
    }

    /**
     * An installed driver: its store path, the driver id and version it was built as ({@code ""} for a local import
     * or a build of a driver the channel no longer lists), and that version as the channel lists it now.
     */
    public static final class Installed {
        public static final Installed NONE = new Installed("", "", "", null, false);

        public final String out;
        public final String driverId;
        public final String version;
        /** The channel's entry for {@link #version}, or {@code null} when it no longer lists it. */
        public final Version listed;
        public final boolean local;

        Installed(String out, String driverId, String version, Version listed, boolean local) {
            this.out = out;
            this.driverId = driverId;
            this.version = version;
            this.listed = listed;
            this.local = local;
        }

        public boolean installed() {
            return !out.isEmpty();
        }

        public boolean isLocal() {
            return installed() && local;
        }

        /** The store path the channel now lists for this version on {@code side}, when it differs from {@link #out}. */
        public String movedTo(Side side) {
            if (listed == null) return "";
            String now = listed.out(side);
            return now.isEmpty() || now.equals(out) ? "" : now;
        }
    }

    /* ======================== UPDATES & ENVIRONMENT ======================== */

    /**
     * The version to offer in place of {@code installed}: the newest {@code side} build of its driver when that is
     * another version, including when the installed version is no longer listed. {@code null} when it is newest.
     */
    public static Version update(GpuCatalog catalog, Installed installed, Side side, int sdkInt) {
        if (catalog == null || installed.driverId.isEmpty()) return null;
        Driver d = catalog.driver(installed.driverId);
        Version newest = d != null ? d.newest(side, sdkInt) : null;
        return newest != null && !newest.version.equals(installed.version) ? newest : null;
    }

    /**
     * The guest environment of driver {@code driverId} (or, for a local import, the first matching driver of
     * {@code kind}) on GPU {@code id}: the {@code env} of its first match entry that holds.
     */
    public static Map<String, String> guestEnv(GpuCatalog catalog, String driverId, String kind, GpuId id) {
        if (catalog == null || id == null) return Collections.emptyMap();
        for (Driver d : catalog.drivers) {
            boolean candidate = driverId.isEmpty() ? d.kind.equals(kind) : d.id.equals(driverId);
            if (!candidate) continue;
            Match m = d.matchFor(id);
            if (m != null) return m.env;
            if (!driverId.isEmpty()) break;
        }
        return Collections.emptyMap();
    }

    /** The driver's name, or its id when the channel no longer lists it. */
    public static String driverName(GpuCatalog catalog, String driverId) {
        Driver d = catalog != null ? catalog.driver(driverId) : null;
        return d != null ? d.name : nn(driverId);
    }

    /* ======================== ONE-TAP SETUP ======================== */

    public enum OneTapActionType {
        /** No driver in the channel matches the device's GPU. */
        NO_MATCHING_DRIVER,
        HOST_DISABLED,
        NO_CATALOG,
        /** Only host builds needing a newer Android match. */
        INCOMPATIBLE_API,
        UP_TO_DATE,
        INSTALL,
        UPDATE
    }

    public static final class OneTapGpuInput {
        public final GpuId id;
        public final String hostGpuMode;
        public final int deviceSdkInt;
        public final boolean hostCrashedOnLoad;
        public final Installed installedHost;
        public final Installed installedGlobalGuest;
        public final boolean hasAnyGuestConsumer;

        public OneTapGpuInput(GpuId id, String hostGpuMode, int deviceSdkInt, boolean hostCrashedOnLoad,
                              Installed installedHost, Installed installedGlobalGuest, boolean hasAnyGuestConsumer) {
            this.id = id;
            this.hostGpuMode = hostGpuMode;
            this.deviceSdkInt = deviceSdkInt;
            this.hostCrashedOnLoad = hostCrashedOnLoad;
            this.installedHost = installedHost;
            this.installedGlobalGuest = installedGlobalGuest;
            this.hasAnyGuestConsumer = hasAnyGuestConsumer;
        }
    }

    public static final class OneTapGpuPlan {
        public final OneTapActionType actionType;
        /** The default host driver to install, or {@code null} when the host uses System Vulkan or keeps an import. */
        public final Choice host;
        public final Choice guest;
        public final boolean needsHostAction;
        /** The host action replaces another version of the same driver. */
        public final boolean hostIsUpdate;
        public final boolean needsGuestAction;
        public final boolean guestIsUpdate;
        /** The host runs on Android System Vulkan: chosen by the host mode, or no default host driver matches. */
        public final boolean hostUsesSystem;
        public final int requiredHostMinApi;
        /** A locally imported global guest driver stays in place. */
        public final boolean guestKeptLocal;

        OneTapGpuPlan(OneTapActionType actionType, Choice host, Choice guest, boolean needsHostAction,
                      boolean hostIsUpdate, boolean needsGuestAction, boolean guestIsUpdate, boolean hostUsesSystem,
                      int requiredHostMinApi, boolean guestKeptLocal) {
            this.actionType = actionType;
            this.host = host;
            this.guest = guest;
            this.needsHostAction = needsHostAction;
            this.hostIsUpdate = hostIsUpdate;
            this.needsGuestAction = needsGuestAction;
            this.guestIsUpdate = guestIsUpdate;
            this.hostUsesSystem = hostUsesSystem;
            this.requiredHostMinApi = requiredHostMinApi;
            this.guestKeptLocal = guestKeptLocal;
        }
    }

    private static OneTapGpuPlan plan(OneTapActionType type) {
        return new OneTapGpuPlan(type, null, null, false, false, false, false, false, 0, false);
    }

    /**
     * Plans one-tap setup: install the default host driver unless the host mode picks System Vulkan, and the
     * default guest driver as the global guest driver when an instance follows it. A local import stays.
     */
    public static OneTapGpuPlan planOneTapGpu(GpuCatalog catalog, OneTapGpuInput input) {
        String mode = GuestConfigLogic.normalizeHostGpuMode(input.hostGpuMode);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return plan(OneTapActionType.HOST_DISABLED);
        if (catalog == null) return plan(OneTapActionType.NO_CATALOG);
        if (catalog.matching(input.id).isEmpty()) return plan(OneTapActionType.NO_MATCHING_DRIVER);

        Choice host = null;
        boolean needsHost = false;
        boolean hostUpdate = false;
        int requiredMinApi = 0;
        Installed curH = input.installedHost;
        boolean hostUsesSystem = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode);
        if (!hostUsesSystem) {
            host = catalog.defaultFor(input.id, Side.HOST, input.deviceSdkInt);
            if (host == null) {
                requiredMinApi = catalog.lowestDefaultHostMinApi(input.id);
                hostUsesSystem = requiredMinApi == 0;
            } else if (curH.isLocal() && !input.hostCrashedOnLoad) {
                host = null;
            } else {
                needsHost = input.hostCrashedOnLoad || !host.version.hostOut.equals(curH.out);
                hostUpdate = needsHost && host.driver.id.equals(curH.driverId);
            }
        }

        Choice guest = null;
        boolean needsGuest = false;
        boolean guestUpdate = false;
        boolean guestKeptLocal = false;
        Installed curG = input.installedGlobalGuest;
        if (input.hasAnyGuestConsumer) {
            guest = catalog.defaultFor(input.id, Side.GUEST, input.deviceSdkInt);
            if (guest != null && curG.isLocal()) {
                guest = null;
                guestKeptLocal = true;
            } else if (guest != null) {
                needsGuest = !guest.version.guestOut.equals(curG.out);
                guestUpdate = needsGuest && guest.driver.id.equals(curG.driverId);
            }
        }

        OneTapActionType type;
        if (requiredMinApi > 0 && !curH.installed() && guest == null) {
            type = OneTapActionType.INCOMPATIBLE_API;
        } else if (!needsHost && !needsGuest) {
            type = OneTapActionType.UP_TO_DATE;
        } else if (hostUpdate || guestUpdate) {
            type = OneTapActionType.UPDATE;
        } else {
            type = OneTapActionType.INSTALL;
        }
        return new OneTapGpuPlan(type, host, guest, needsHost, hostUpdate, needsGuest, guestUpdate, hostUsesSystem,
            requiredMinApi, guestKeptLocal);
    }

    /* ======================== PARSING ======================== */

    public static GpuCatalog parse(InputStream in) throws IOException {
        Map<String, Object> root = obj(readValue(new JsonStream(in)));
        List<Driver> drivers = new ArrayList<>();
        for (Object o : list(root.get("drivers"))) {
            Map<String, Object> d = obj(o);
            String id = str(d.get("id"));
            List<Match> match = new ArrayList<>();
            for (Object mo : list(d.get("match"))) {
                Map<String, Object> m = obj(mo);
                List<String> models = new ArrayList<>();
                for (Object model : list(m.get("models"))) {
                    models.add(model instanceof Long ? String.valueOf(model) : str(model));
                }
                match.add(new Match(str(m.get("gpu")), Collections.unmodifiableList(models), num(m.get("from"), -1),
                    num(m.get("to"), -1), strings(m.get("vendors")), stringMap(m.get("env")),
                    !Boolean.FALSE.equals(m.get("defaultHost"))));
            }
            List<Version> versions = new ArrayList<>();
            for (Object vo : list(d.get("versions"))) {
                Map<String, Object> v = obj(vo);
                Map<String, Object> host = obj(v.get("host"));
                versions.add(new Version(id, str(v.get("version")), str(v.get("date")),
                    str(v.get("vulkanApiVersion")), str(host.get("out")), num(host.get("minApi"), 0),
                    str(obj(v.get("guest")).get("out"))));
            }
            Map<String, Object> desc = obj(d.get("description"));
            drivers.add(new Driver(id, str(d.get("kind")), str(d.get("name")), str(desc.get("en")),
                str(desc.get("zh-CN")), Collections.unmodifiableList(match), Collections.unmodifiableList(versions)));
        }
        return new GpuCatalog(Collections.unmodifiableList(drivers));
    }

    private static Object readValue(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == '{') {
            js.expect('{');
            Map<String, Object> m = new LinkedHashMap<>();
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                m.put(k, readValue(js));
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }
            return m;
        }
        if (b == '[') {
            js.expect('[');
            List<Object> l = new ArrayList<>();
            while (!js.tryConsume(']')) {
                l.add(readValue(js));
                if (!js.tryConsume(',')) {
                    js.expect(']');
                    break;
                }
            }
            return l;
        }
        if (b == '"') return js.readString();
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        if (b == '-' || (b >= '0' && b <= '9')) return js.readLongOrSkip();
        js.skipValue(0);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) {
        return o instanceof List ? (List<Object>) o : Collections.emptyList();
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : "";
    }

    private static int num(Object o, int fallback) {
        return o instanceof Long ? ((Long) o).intValue() : fallback;
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        for (Object e : list(o)) out.add(str(e));
        return Collections.unmodifiableList(out);
    }

    private static Map<String, String> stringMap(Object o) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : obj(o).entrySet()) out.put(e.getKey(), str(e.getValue()));
        return Collections.unmodifiableMap(out);
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
