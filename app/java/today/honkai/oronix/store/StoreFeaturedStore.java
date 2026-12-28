package today.honkai.oronix.store;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.ui.AsyncActionRunner;

/**
 * Curated Store catalog cache (<filesDir>/store-featured.json) seeded from APK assets and refreshed
 * silently in the background via ETag + GitHub mirror failover.
 */
final class StoreFeaturedStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "store-featured.json";
    private static final String CATALOG_FILE = "store-featured.json";
    private static final String ETAG_FILE = "store-featured.etag";
    private static final long REFRESH_THROTTLE_MS = 30L * 60L * 1000L;

    private static final AtomicBoolean REFRESHING = new AtomicBoolean(false);
    private static final AtomicLong LAST_ATTEMPT_MS = new AtomicLong(0L);

    private StoreFeaturedStore() {}

    static final class RefreshResult {
        final boolean notModified;
        final StoreFeaturedLogic.Catalog catalog;

        RefreshResult(boolean notModified, StoreFeaturedLogic.Catalog catalog) {
            this.notModified = notModified;
            this.catalog = catalog;
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    static StoreFeaturedLogic.Catalog load(Context ctx) {
        String cachedJson = readCachedCatalogJson(ctx);
        if (cachedJson != null) {
            try {
                return StoreFeaturedLogic.parseCatalogJson(cachedJson);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = ctx.getApplicationContext().getAssets().open(CATALOG_ASSET)) {
            String bundled = PosixFs.readCappedUtf8(in, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES, null,
                "Featured catalog exceeds " + (StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES / 1048576) + " MB limit");
            return StoreFeaturedLogic.parseCatalogJson(bundled);
        } catch (Throwable ignored) {
            return StoreFeaturedLogic.Catalog.EMPTY;
        }
    }

    private static String readCachedCatalogJson(Context ctx) {
        synchronized (LOCK) {
            return PosixFs.readPrivateTextNoFollow(catalogFile(ctx), StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES);
        }
    }

    /**
     * Triggers a silent, throttled, non-blocking background ETag refresh of store-featured.json.
     * Invokes {@code onUpdated} (on the background thread) only when a newer catalog is downloaded.
     */
    static void refreshIfStaleAsync(Context ctx, String effectiveProxy,
                                    Consumer<StoreFeaturedLogic.Catalog> onUpdated) {
        Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        long lastCheck = Math.max(LAST_ATTEMPT_MS.get(), StorePrefs.getFeaturedLastCheckMs(app));
        if (lastCheck > 0L && now >= lastCheck && (now - lastCheck) < REFRESH_THROTTLE_MS) {
            return;
        }
        if (!REFRESHING.compareAndSet(false, true)) return;
        LAST_ATTEMPT_MS.set(now);
        AsyncActionRunner.runBackground(() -> {
            try {
                RefreshResult res = refreshCatalog(app, effectiveProxy, null);
                StorePrefs.setFeaturedLastCheckMs(app, System.currentTimeMillis());
                if (!res.notModified && res.catalog != null && !res.catalog.isEmpty() && onUpdated != null) {
                    onUpdated.accept(res.catalog);
                }
            } catch (Throwable ignored) {
                /* Silent background refresh: never interrupt or nag the user when offline. */
            } finally {
                REFRESHING.set(false);
            }
        });
    }

    static RefreshResult refreshCatalog(Context ctx, String effectiveProxy,
                                        HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedCatalogJson(app);
            if (cached != null) {
                try {
                    StoreFeaturedLogic.parseCatalogJson(cached);
                    String raw = PosixFs.readPrivateTextNoFollow(etagFile(app), 4096);
                    if (raw != null) {
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(raw);
                    }
                } catch (Throwable ignored) {}
            }
        }

        final StoreFeaturedLogic.Catalog[] parsedHolder = { null };
        VerifiedFetch.FetchResult res = VerifiedFetch.fetchConditionalBytesWithMirrors(
            app,
            StoreFeaturedLogic.CATALOG_URL,
            new VerifiedFetch.MirrorOptions()
                .proxyOverride(effectiveProxy)
                .emptyCandidatesMessage("No candidate URL for featured catalog")
                .allFailedMessage("Failed to refresh featured catalog"),
            new VerifiedFetch.FetchOptions(StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES)
                .ifNoneMatch(ifNoneMatch.isEmpty() ? null : ifNoneMatch)
                .tooLargeMessage("Featured catalog exceeds "
                    + (StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES / 1048576) + " MB limit")
                .payloadValidator(r -> {
                    if (r.notModified) return;
                    String json = r.utf8();
                    if (json.trim().isEmpty()) {
                        throw new IOException("Empty featured catalog response");
                    }
                    parsedHolder[0] = StoreFeaturedLogic.parseCatalogJson(json);
                }),
            cancel);
        if (res.notModified) {
            return new RefreshResult(true, load(app));
        }
        synchronized (LOCK) {
            PosixFs.writePrivateBytesAtomic(catalogFile(app), res.bytes, 0600);
            File ef = etagFile(app);
            if (!res.etag.isEmpty()) {
                PosixFs.writePrivateBytesAtomic(ef, (res.etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
            } else {
                PosixFs.removeIfFileOrSymlink(ef);
            }
        }
        return new RefreshResult(false, parsedHolder[0]);
    }
}
