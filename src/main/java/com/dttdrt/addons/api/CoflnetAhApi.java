package com.dttdrt.addons.api;

import com.dttdrt.addons.core.net.HttpTransportHelper;
import com.dttdrt.addons.core.net.HttpTransportHelper.HttpResult;
import com.dttdrt.addons.features.market.model.AhItemListing;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Communicates with the Coflnet AH API to retrieve live lowest BIN auctions,
 * cross-filtered against Hypixel's ended auctions feed.
 */
public class CoflnetAhApi {
    private static final String COFL_BASE = "https://sky.coflnet.com/api";
    private static final String HYPIXEL_ENDED_URL = "https://api.hypixel.net/v2/skyblock/auctions_ended";
    private static final long ENDED_CACHE_TTL_MS = 10_000L;
    private static final long ENDED_RETENTION_MS = 15L * 60_000L;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final Map<String, Long> RECENTLY_ENDED_UUIDS = new ConcurrentHashMap<>();
    private static volatile long lastEndedFetchTime = 0L;
    private static volatile Map<String, Double> cachedMoulberryBins = Collections.emptyMap();
    private static volatile long moulberryCacheTimeMs = 0L;
    private static final long MOULBERRY_CACHE_TTL_MS = 60_000L;
    private static final long COFL_BIN_CACHE_TTL_MS = 300_000L;
    private static final Map<String, CoflBinCacheEntry> COFL_SINGLE_BIN_CACHE = new ConcurrentHashMap<>();

    private record CoflBinCacheEntry(double price, long fetchedAtMs) {}

    public static CompletableFuture<List<AhItemListing>> getLowestBinsAsync(String itemId) {
        return getLowestBinsAsync(itemId, 7, false);
    }

    public static CompletableFuture<List<AhItemListing>> getLowestBinsAsync(String itemId, int limit) {
        return getLowestBinsAsync(itemId, limit, false);
    }

    /**
     * Retrieve up to `limit` lowest BIN auctions for the given Skyblock item ID.
     */
    public static CompletableFuture<List<AhItemListing>> getLowestBinsAsync(String itemId, int limit, boolean forceRefresh) {
        if (itemId == null || itemId.trim().isEmpty()) {
            return CompletableFuture.completedFuture(new ArrayList<>());
        }
        final int maxCount = Math.max(7, limit);
        final String targetId = itemId.toUpperCase(Locale.ROOT).trim();
        final String encodedTag = URLEncoder.encode(targetId, StandardCharsets.UTF_8);

        CompletableFuture<Void> endedFuture = refreshEndedAuctionsAsync(forceRefresh);

        int pageSize = maxCount <= 80 ? Math.min(100, Math.max(25, maxCount + 15)) : 100;
        int pagesNeeded = maxCount <= 80 ? 1 : Math.min(3, (maxCount + 15 + 99) / 100);

        List<CompletableFuture<List<AhItemListing>>> filterFutures = new ArrayList<>();
        for (int p = 0; p < pagesNeeded; p++) {
            filterFutures.add(fetchFilterPageAsync(targetId, encodedTag, p, pageSize));
        }

        CompletableFuture<List<AhItemListing>> primaryFuture = CompletableFuture
                .allOf(filterFutures.toArray(new CompletableFuture[0]))
                .thenCompose(v -> {
                    boolean anySucceeded = false;
                    List<AhItemListing> collected = new ArrayList<>();
                    for (CompletableFuture<List<AhItemListing>> f : filterFutures) {
                        List<AhItemListing> pageList = f.join();
                        if (pageList != null) {
                            anySucceeded = true;
                            collected.addAll(pageList);
                        }
                    }
                    if (anySucceeded) {
                        return CompletableFuture.completedFuture(collected);
                    }
                    return fetchLegacyActiveBinsAsync(targetId, encodedTag, maxCount);
                });

        return CompletableFuture.allOf(primaryFuture, endedFuture)
                .thenApply(v -> finalizeLowestBins(primaryFuture.join(), maxCount));
    }

    private static List<AhItemListing> finalizeLowestBins(List<AhItemListing> rawListings, int maxCount) {
        long now = System.currentTimeMillis();
        Map<String, AhItemListing> deduped = new LinkedHashMap<>();
        if (rawListings != null) {
            for (AhItemListing item : rawListings) {
                if (item.getEndTimestamp() <= now) continue;
                String normUuid = normalizeUuid(item.getAuctionUuid());
                if (!normUuid.isEmpty() && isRecentlyEnded(normUuid)) continue;
                String key = !normUuid.isEmpty() ? normUuid : (item.getSellerUuid() + ":" + item.getPrice());
                deduped.putIfAbsent(key, item);
            }
        }

        List<AhItemListing> results = new ArrayList<>(deduped.values());
        results.sort(Comparator.comparingLong(AhItemListing::getPrice));
        List<AhItemListing> topN = results.size() > maxCount ? new ArrayList<>(results.subList(0, maxCount)) : results;

        for (AhItemListing listing : topN) {
            String sName = listing.getSellerName();
            boolean missingName = sName == null || sName.isEmpty() || "Loading...".equals(sName) || "Unknown".equals(sName);
            if (missingName && !listing.getSellerUuid().isEmpty()) {
                if (PlayerNameResolver.getCachedName(listing.getSellerUuid()) == null) {
                    PlayerNameResolver.resolveAsync(listing.getSellerUuid(), listing::setSellerName);
                }
            }
        }
        return topN;
    }

    private static CompletableFuture<List<AhItemListing>> fetchFilterPageAsync(
            String targetId, String encodedTag, int page, int pageSize) {
        String url = COFL_BASE + "/auctions/active/filter?tags=" + encodedTag
                + "&Bin=true&orderBy=LOWEST_PRICE&page=" + page + "&pageSize=" + pageSize;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "DttdrtAddons/1.2.3")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        drainQuietly(response);
                        return null;
                    }
                    try {
                        String body = readResponseBody(response);
                        JsonElement parsed = JsonParser.parseString(body);
                        if (!parsed.isJsonObject()) return null;
                        JsonObject root = parsed.getAsJsonObject();
                        if (!root.has("items") || !root.get("items").isJsonArray()) {
                            return new ArrayList<AhItemListing>();
                        }
                        return parseAuctionArray(root.getAsJsonArray("items"), targetId);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .exceptionally(e -> null);
    }

    private static CompletableFuture<List<AhItemListing>> fetchLegacyActiveBinsAsync(
            String targetId, String encodedTag, int maxCount) {
        int pagesNeeded = Math.min(10, Math.max(1, (maxCount + 9) / 10));
        List<CompletableFuture<List<AhItemListing>>> pageFutures = new ArrayList<>();
        for (int p = 0; p < pagesNeeded; p++) {
            pageFutures.add(fetchLegacyPageAsync(targetId, encodedTag, p));
        }
        return CompletableFuture.allOf(pageFutures.toArray(new CompletableFuture[0]))
                .thenApply(v -> {
                    List<AhItemListing> combined = new ArrayList<>();
                    for (CompletableFuture<List<AhItemListing>> f : pageFutures) {
                        combined.addAll(f.join());
                    }
                    return combined;
                });
    }

    private static CompletableFuture<List<AhItemListing>> fetchLegacyPageAsync(
            String targetId, String encodedTag, int page) {
        String url = COFL_BASE + "/auctions/tag/" + encodedTag + "/active/bin?page=" + page;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "DttdrtAddons/1.2.3")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        drainQuietly(response);
                        return new ArrayList<AhItemListing>();
                    }
                    try {
                        String body = readResponseBody(response);
                        JsonElement parsed = JsonParser.parseString(body);
                        if (parsed.isJsonArray()) {
                            return parseAuctionArray(parsed.getAsJsonArray(), targetId);
                        }
                    } catch (Exception ignored) {}
                    return new ArrayList<AhItemListing>();
                })
                .exceptionally(e -> new ArrayList<>());
    }

    private static List<AhItemListing> parseAuctionArray(JsonArray array, String targetId) {
        List<AhItemListing> results = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (JsonElement elem : array) {
            if (!elem.isJsonObject()) continue;
            JsonObject obj = elem.getAsJsonObject();

            if (!obj.has("bin") || obj.get("bin").isJsonNull() || !obj.get("bin").getAsBoolean()) continue;
            if (hasActiveBid(obj)) continue;

            String uuid = obj.has("uuid") && !obj.get("uuid").isJsonNull() ? obj.get("uuid").getAsString()
                    : (obj.has("id") && !obj.get("id").isJsonNull() ? obj.get("id").getAsString() : "");
            long price = obj.has("startingBid") && !obj.get("startingBid").isJsonNull()
                    ? obj.get("startingBid").getAsLong()
                    : (obj.has("price") && !obj.get("price").isJsonNull() ? obj.get("price").getAsLong() : 0L);
            if (price <= 0L) continue;

            long startTimestamp = obj.has("start") && !obj.get("start").isJsonNull()
                    ? parseTimestamp(obj.get("start").getAsString()) : now;
            long endTimestamp = obj.has("end") && !obj.get("end").isJsonNull()
                    ? parseTimestamp(obj.get("end").getAsString()) : (startTimestamp + 86400000L);
            if (endTimestamp <= now) continue;

            String itemName = obj.has("itemName") && !obj.get("itemName").isJsonNull()
                    ? obj.get("itemName").getAsString() : targetId;
            String sellerUuid = obj.has("auctioneerId") && !obj.get("auctioneerId").isJsonNull()
                    ? obj.get("auctioneerId").getAsString()
                    : (obj.has("seller") && !obj.get("seller").isJsonNull() ? obj.get("seller").getAsString() : "");

            String playerName = obj.has("playerName") && !obj.get("playerName").isJsonNull()
                    ? obj.get("playerName").getAsString().trim() : "";
            if (playerName.isEmpty() && obj.has("sellerName") && !obj.get("sellerName").isJsonNull()) {
                playerName = obj.get("sellerName").getAsString().trim();
            }

            String sellerName;
            if (!playerName.isEmpty() && !"Loading...".equals(playerName) && !"Unknown".equals(playerName)) {
                PlayerNameResolver.cacheName(sellerUuid, playerName);
                sellerName = playerName;
            } else {
                String cachedName = PlayerNameResolver.getCachedName(sellerUuid);
                sellerName = cachedName != null ? cachedName : "Loading...";
            }

            String tier = obj.has("tier") && !obj.get("tier").isJsonNull() ? obj.get("tier").getAsString() : "COMMON";
            int count = obj.has("count") && !obj.get("count").isJsonNull() ? obj.get("count").getAsInt() : 1;

            results.add(new AhItemListing(uuid, targetId, itemName, price, sellerUuid, sellerName,
                    endTimestamp, startTimestamp, tier, count));
        }
        return results;
    }

    private static boolean hasActiveBid(JsonObject obj) {
        if (obj.has("highestBidAmount") && !obj.get("highestBidAmount").isJsonNull()) {
            if (obj.get("highestBidAmount").getAsLong() > 0L) return true;
        }
        if (obj.has("bids") && obj.get("bids").isJsonArray()) {
            if (obj.getAsJsonArray("bids").size() > 0) return true;
        }
        return false;
    }

    private static CompletableFuture<Void> refreshEndedAuctionsAsync(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastEndedFetchTime < ENDED_CACHE_TTL_MS)) {
            return CompletableFuture.completedFuture(null);
        }

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(HYPIXEL_ENDED_URL))
                .header("User-Agent", "DttdrtAddons/1.2.3")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                .thenAccept(resp -> {
                    if (resp.statusCode() != 200) {
                        drainQuietly(resp);
                        return;
                    }
                    try {
                        String body = readResponseBody(resp);
                        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
                        long fetchNow = System.currentTimeMillis();
                        if (root.has("auctions") && root.get("auctions").isJsonArray()) {
                            for (JsonElement el : root.getAsJsonArray("auctions")) {
                                if (!el.isJsonObject()) continue;
                                JsonObject a = el.getAsJsonObject();
                                String id = a.has("auction_id") && !a.get("auction_id").isJsonNull()
                                        ? normalizeUuid(a.get("auction_id").getAsString()) : "";
                                if (id.isEmpty()) continue;
                                long ts = a.has("timestamp") && !a.get("timestamp").isJsonNull()
                                        ? a.get("timestamp").getAsLong() : fetchNow;
                                RECENTLY_ENDED_UUIDS.put(id, ts);
                            }
                        }
                        long cutoff = fetchNow - ENDED_RETENTION_MS;
                        RECENTLY_ENDED_UUIDS.entrySet().removeIf(e -> e.getValue() < cutoff);
                        lastEndedFetchTime = fetchNow;
                    } catch (Exception ignored) {}
                })
                .exceptionally(ex -> null);
    }

    private static boolean isRecentlyEnded(String uuid) {
        String norm = normalizeUuid(uuid);
        return !norm.isEmpty() && RECENTLY_ENDED_UUIDS.containsKey(norm);
    }

    private static String normalizeUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) return "";
        return uuid.replace("-", "").toLowerCase(Locale.ROOT).trim();
    }

    private static long parseTimestamp(String ts) {
        if (ts == null || ts.isEmpty()) return System.currentTimeMillis();
        try {
            if (ts.endsWith("Z")) {
                return Instant.parse(ts).toEpochMilli();
            }
            if (ts.length() > 10 && (ts.indexOf('+', 10) >= 0 || ts.indexOf('-', 10) >= 0)) {
                return OffsetDateTime.parse(ts).toInstant().toEpochMilli();
            }
            return LocalDateTime.parse(ts).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private static String readResponseBody(HttpResponse<InputStream> resp) throws IOException {
        try (InputStream raw = resp.body()) {
            if (raw == null) return "";
            String enc = resp.headers().firstValue("Content-Encoding").orElse("").toLowerCase(Locale.ROOT);
            InputStream in = enc.contains("gzip") ? new GZIPInputStream(raw) : raw;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void drainQuietly(HttpResponse<InputStream> resp) {
        try {
            if (resp.body() != null) resp.body().close();
        } catch (IOException ignored) {}
    }

    /**
     * Fetches Lowest BIN prices per rarity tier for tiered pets (e.g. Scatha),
     * querying Coflnet live active BIN pages with Moulberry lowestbin fallback for missing tiers.
     */
    public static CompletableFuture<Map<String, Double>> getScathaPetLowestBinsAsync() {
        return getTieredPetLowestBinsAsync("PET_SCATHA", Map.of(
                "RARE", "SCATHA;2",
                "EPIC", "SCATHA;3",
                "LEGENDARY", "SCATHA;4"
        ));
    }

    /**
     * Fetches Lowest BIN prices per rarity tier for any Coflnet pet tag (e.g. PET_SCATHA, PET_BAL),
     * with Moulberry lowestbin.json fallback for missing tiers.
     */
    public static CompletableFuture<Map<String, Double>> getTieredPetLowestBinsAsync(
            String coflPetTag, Map<String, String> tierToKey) {
        return CompletableFuture.supplyAsync(() -> {
            refreshEndedAuctionsAsync(false).join();
            Map<String, Double> result = new ConcurrentHashMap<>();
            fetchTieredPetBinsFromCoflnet(coflPetTag, tierToKey, result);
            List<String> missing = new ArrayList<>();
            for (String key : tierToKey.values()) {
                if (!result.containsKey(key)) missing.add(key);
            }
            if (!missing.isEmpty()) {
                fillFromMoulberryLowestBins(missing, result);
            }
            return result;
        });
    }

    /**
     * Batch-fetches Lowest BIN prices for AH items (Crystal Nucleus drops like DIVAN_ALLOY,
     * PET_ITEM_QUICK_CLAW, PICKONIMBUS, PREHISTORIC_EGG, RECALL_POTION, plus BAL;3 / BAL;4).
     * Queries Moulberry lowestbin.json once, falling back to Coflnet active BIN for missing items.
     */
    public static CompletableFuture<Map<String, Double>> getNucleusAhLowestBinsAsync(List<String> flatAhKeys) {
        return CompletableFuture.supplyAsync(() -> {
            refreshEndedAuctionsAsync(false).join();
            Map<String, Double> result = new ConcurrentHashMap<>();
            if (flatAhKeys != null && !flatAhKeys.isEmpty()) {
                fillFromMoulberryLowestBins(flatAhKeys, result);
                for (String key : flatAhKeys) {
                    if (!result.containsKey(key) && !key.contains(";")) {
                        double coflMin = fetchFirstPageMinBinFromCoflnet(key);
                        if (coflMin > 0.0) {
                            result.put(key, coflMin);
                        }
                    }
                }
            }
            Map<String, String> balTiers = Map.of("EPIC", "BAL;3", "LEGENDARY", "BAL;4");
            if (!result.containsKey("BAL;3") || !result.containsKey("BAL;4")) {
                fetchTieredPetBinsFromCoflnet("PET_BAL", balTiers, result);
            }
            return result;
        });
    }

    private static void fetchTieredPetBinsFromCoflnet(
            String coflPetTag, Map<String, String> tierToKey, Map<String, Double> out) {
        String encodedTag = URLEncoder.encode(coflPetTag, StandardCharsets.UTF_8);
        boolean useFallback = false;
        long now = System.currentTimeMillis();

        for (int page = 0; page < 5; page++) {
            try {
                String url = COFL_BASE + "/auctions/active/filter?tags=" + encodedTag
                        + "&Bin=true&orderBy=LOWEST_PRICE&page=" + page + "&pageSize=100";
                HttpResult resp = HttpTransportHelper.send(
                        url,
                        "GET",
                        null,
                        Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                        10
                );
                if (resp.statusCode() != 200 || resp.body().isEmpty()) {
                    if (page == 0) useFallback = true;
                    break;
                }
                JsonElement parsed = JsonParser.parseString(resp.body());
                if (!parsed.isJsonObject()) {
                    if (page == 0) useFallback = true;
                    break;
                }
                JsonObject root = parsed.getAsJsonObject();
                if (!root.has("items") || !root.get("items").isJsonArray()) {
                    break;
                }
                JsonArray items = root.getAsJsonArray("items");
                if (items.isEmpty()) break;

                collectTieredPetPrices(items, tierToKey, out, now);
                if (allTiersFound(tierToKey, out) || items.size() < 100) {
                    break;
                }
            } catch (Throwable ignored) {
                if (page == 0) useFallback = true;
                break;
            }
        }

        if (!useFallback) return;

        for (int page = 0; page < 10; page++) {
            try {
                String url = COFL_BASE + "/auctions/tag/" + encodedTag + "/active/bin?page=" + page;
                HttpResult resp = HttpTransportHelper.send(
                        url,
                        "GET",
                        null,
                        Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                        10
                );
                if (resp.statusCode() != 200 || resp.body().isEmpty()) {
                    break;
                }
                JsonElement parsed = JsonParser.parseString(resp.body());
                if (!parsed.isJsonArray() || parsed.getAsJsonArray().isEmpty()) {
                    break;
                }
                collectTieredPetPrices(parsed.getAsJsonArray(), tierToKey, out, now);
                if (allTiersFound(tierToKey, out)) {
                    break;
                }
            } catch (Throwable ignored) {
                break;
            }
        }
    }

    private static void collectTieredPetPrices(
            JsonArray arr, Map<String, String> tierToKey, Map<String, Double> out, long now) {
        for (JsonElement elem : arr) {
            if (!elem.isJsonObject()) continue;
            JsonObject obj = elem.getAsJsonObject();
            if (!obj.has("bin") || obj.get("bin").isJsonNull() || !obj.get("bin").getAsBoolean()) continue;
            if (hasActiveBid(obj)) continue;
            String uuid = obj.has("uuid") && !obj.get("uuid").isJsonNull() ? obj.get("uuid").getAsString() : "";
            if (isRecentlyEnded(uuid)) continue;
            if (obj.has("end") && !obj.get("end").isJsonNull()) {
                if (parseTimestamp(obj.get("end").getAsString()) <= now) continue;
            }
            long price = obj.has("startingBid") && !obj.get("startingBid").isJsonNull()
                    ? obj.get("startingBid").getAsLong()
                    : (obj.has("price") && !obj.get("price").isJsonNull() ? obj.get("price").getAsLong() : 0L);
            if (price <= 0L) continue;
            String tier = obj.has("tier") && !obj.get("tier").isJsonNull()
                    ? obj.get("tier").getAsString().toUpperCase(Locale.ROOT)
                    : "";
            String key = tierToKey.get(tier);
            if (key != null) {
                out.merge(key, (double) price, Math::min);
            }
        }
    }

    private static boolean allTiersFound(Map<String, String> tierToKey, Map<String, Double> out) {
        for (String k : tierToKey.values()) {
            if (!out.containsKey(k)) {
                return false;
            }
        }
        return true;
    }

    private static double fetchFirstPageMinBinFromCoflnet(String tag) {
        String encodedTag = URLEncoder.encode(tag, StandardCharsets.UTF_8);
        long now = System.currentTimeMillis();
        try {
            String filterUrl = COFL_BASE + "/auctions/active/filter?tags=" + encodedTag
                    + "&Bin=true&orderBy=LOWEST_PRICE&page=0&pageSize=25";
            HttpResult resp = HttpTransportHelper.send(
                    filterUrl,
                    "GET",
                    null,
                    Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                    10
            );
            if (resp.statusCode() == 200 && !resp.body().isEmpty()) {
                JsonElement parsed = JsonParser.parseString(resp.body());
                if (parsed.isJsonObject() && parsed.getAsJsonObject().has("items")
                        && parsed.getAsJsonObject().get("items").isJsonArray()) {
                    return minValidBinPrice(parsed.getAsJsonObject().getAsJsonArray("items"), now);
                }
            }
        } catch (Throwable ignored) {}

        try {
            String url = COFL_BASE + "/auctions/tag/" + encodedTag + "/active/bin?page=0";
            HttpResult resp = HttpTransportHelper.send(
                    url,
                    "GET",
                    null,
                    Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                    10
            );
            if (resp.statusCode() != 200 || resp.body().isEmpty()) {
                return 0.0;
            }
            JsonElement parsed = JsonParser.parseString(resp.body());
            if (!parsed.isJsonArray()) return 0.0;
            return minValidBinPrice(parsed.getAsJsonArray(), now);
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    private static double minValidBinPrice(JsonArray arr, long now) {
        double best = 0.0;
        for (JsonElement elem : arr) {
            if (!elem.isJsonObject()) continue;
            JsonObject obj = elem.getAsJsonObject();
            if (!obj.has("bin") || obj.get("bin").isJsonNull() || !obj.get("bin").getAsBoolean()) continue;
            if (hasActiveBid(obj)) continue;
            String uuid = obj.has("uuid") && !obj.get("uuid").isJsonNull() ? obj.get("uuid").getAsString() : "";
            if (isRecentlyEnded(uuid)) continue;
            if (obj.has("end") && !obj.get("end").isJsonNull()) {
                if (parseTimestamp(obj.get("end").getAsString()) <= now) continue;
            }
            long price = obj.has("startingBid") && !obj.get("startingBid").isJsonNull()
                    ? obj.get("startingBid").getAsLong()
                    : (obj.has("price") && !obj.get("price").isJsonNull() ? obj.get("price").getAsLong() : 0L);
            if (price > 0L && (best <= 0.0 || price < best)) {
                best = price;
            }
        }
        return best;
    }

    /**
     * Batch-fetches Lowest BIN prices for arbitrary SkyBlock item IDs using a 60s cached
     * Moulberry lowestbin.json snapshot, falling back to Coflnet active BIN (5m cache, max 6 per batch)
     * for items missing from Moulberry.
     */
    public static CompletableFuture<Map<String, Double>> getLowestBinBatchAsync(Collection<String> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return CompletableFuture.completedFuture(Collections.emptyMap());
        }
        List<String> keys = new ArrayList<>();
        for (String id : itemIds) {
            if (id != null && !id.isEmpty()) {
                keys.add(id.toUpperCase(Locale.ROOT));
            }
        }
        if (keys.isEmpty()) {
            return CompletableFuture.completedFuture(Collections.emptyMap());
        }
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Double> out = new ConcurrentHashMap<>();
            Map<String, Double> mbMap = getCachedMoulberryBins();
            long now = System.currentTimeMillis();
            int coflQueries = 0;

            for (String key : keys) {
                Double mbPrice = mbMap.get(key);
                if (mbPrice != null && mbPrice > 0.0) {
                    out.put(key, mbPrice);
                    continue;
                }
                if (key.contains(";")) continue;

                CoflBinCacheEntry cached = COFL_SINGLE_BIN_CACHE.get(key);
                if (cached != null && (now - cached.fetchedAtMs()) < COFL_BIN_CACHE_TTL_MS) {
                    if (cached.price() > 0.0) {
                        out.put(key, cached.price());
                    }
                    continue;
                }

                if (coflQueries < 6) {
                    coflQueries++;
                    double coflMin = fetchFirstPageMinBinFromCoflnet(key);
                    COFL_SINGLE_BIN_CACHE.put(key, new CoflBinCacheEntry(coflMin, now));
                    if (coflMin > 0.0) {
                        out.put(key, coflMin);
                    }
                }
            }
            return out;
        });
    }

    private static Map<String, Double> getCachedMoulberryBins() {
        long now = System.currentTimeMillis();
        Map<String, Double> current = cachedMoulberryBins;
        if (!current.isEmpty() && (now - moulberryCacheTimeMs) < MOULBERRY_CACHE_TTL_MS) {
            return current;
        }
        synchronized (CoflnetAhApi.class) {
            now = System.currentTimeMillis();
            if (!cachedMoulberryBins.isEmpty() && (now - moulberryCacheTimeMs) < MOULBERRY_CACHE_TTL_MS) {
                return cachedMoulberryBins;
            }
            try {
                HttpResult mb = HttpTransportHelper.send(
                        "https://moulberry.codes/lowestbin.json",
                        "GET",
                        null,
                        Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                        10
                );
                if (mb.statusCode() == 200 && !mb.body().isEmpty()) {
                    JsonObject root = JsonParser.parseString(mb.body()).getAsJsonObject();
                    Map<String, Double> fresh = new ConcurrentHashMap<>(root.size());
                    for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                        if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                            try {
                                double val = entry.getValue().getAsDouble();
                                if (val > 0.0) {
                                    fresh.put(entry.getKey().toUpperCase(Locale.ROOT), val);
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                    if (!fresh.isEmpty()) {
                        cachedMoulberryBins = fresh;
                        moulberryCacheTimeMs = System.currentTimeMillis();
                    }
                }
            } catch (Throwable ignored) {}
            return cachedMoulberryBins;
        }
    }

    private static void fillFromMoulberryLowestBins(List<String> keys, Map<String, Double> out) {
        try {
            HttpResult mb = HttpTransportHelper.send(
                    "https://moulberry.codes/lowestbin.json",
                    "GET",
                    null,
                    Map.of("User-Agent", "DttdrtAddons/1.2.3", "Accept", "application/json"),
                    10
            );
            if (mb.statusCode() == 200 && !mb.body().isEmpty()) {
                JsonObject root = JsonParser.parseString(mb.body()).getAsJsonObject();
                for (String key : keys) {
                    if (!out.containsKey(key) && root.has(key) && root.get(key).isJsonPrimitive()) {
                        double val = root.get(key).getAsDouble();
                        if (val > 0.0) {
                            out.put(key, val);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
