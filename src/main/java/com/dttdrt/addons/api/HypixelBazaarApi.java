package com.dttdrt.addons.api;

import com.dttdrt.addons.features.market.model.BazaarItemSummary;
import com.dttdrt.addons.features.market.model.BazaarOrderEntry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/**
 * Fetches real-time Bazaar market state and order book directly from Hypixel's official API.
 * Uses top-of-book order summary prices (lowest sell offer / highest buy order) with
 * quick_status fallback when an order book side is empty.
 */
public class HypixelBazaarApi {
    private static final String BAZAAR_URL = "https://api.hypixel.net/v2/skyblock/bazaar";
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static volatile JsonObject cachedBazaarData = null;
    private static volatile long lastCacheTime = 0;
    private static final long CACHE_TTL_MS = 10_000L;

    public static CompletableFuture<BazaarItemSummary> getBazaarSummaryAsync(String productId) {
        return getBazaarSummaryAsync(productId, false);
    }

    /**
     * Asynchronously query market state and order books for a specific product in Bazaar.
     */
    public static CompletableFuture<BazaarItemSummary> getBazaarSummaryAsync(String productId, boolean forceRefresh) {
        if (productId == null || productId.trim().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        String targetId = productId.toUpperCase(Locale.ROOT).trim();

        if (!forceRefresh && cachedBazaarData != null && (System.currentTimeMillis() - lastCacheTime < CACHE_TTL_MS)) {
            return CompletableFuture.completedFuture(extractSummary(cachedBazaarData, targetId));
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BAZAAR_URL))
                .header("User-Agent", "DttdrtAddons/1.1.9")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .timeout(Duration.ofSeconds(12))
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
                        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
                        if (root.has("products") && root.get("products").isJsonObject()) {
                            cachedBazaarData = root.getAsJsonObject("products");
                            lastCacheTime = System.currentTimeMillis();
                            ItemDatabase.ensureBazaarIdsRegistered(cachedBazaarData.keySet());
                            return extractSummary(cachedBazaarData, targetId);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    return null;
                })
                .exceptionally(ex -> null);
    }

    private static BazaarItemSummary extractSummary(JsonObject products, String targetId) {
        if (products == null || !products.has(targetId)) {
            return null;
        }

        JsonObject product = products.getAsJsonObject(targetId);
        JsonObject quickStatus = product.has("quick_status") && product.get("quick_status").isJsonObject()
                ? product.getAsJsonObject("quick_status") : null;

        if (quickStatus == null) {
            return null;
        }

        double qsBuyPrice = quickStatus.has("buyPrice") ? quickStatus.get("buyPrice").getAsDouble() : 0.0;
        double qsSellPrice = quickStatus.has("sellPrice") ? quickStatus.get("sellPrice").getAsDouble() : 0.0;
        long buyVolume = quickStatus.has("buyVolume") ? quickStatus.get("buyVolume").getAsLong() : 0L;
        long sellVolume = quickStatus.has("sellVolume") ? quickStatus.get("sellVolume").getAsLong() : 0L;
        int buyOrders = quickStatus.has("buyOrders") ? quickStatus.get("buyOrders").getAsInt() : 0;
        int sellOrders = quickStatus.has("sellOrders") ? quickStatus.get("sellOrders").getAsInt() : 0;

        // Hypixel API: sell_summary = Buy Orders (highest first), buy_summary = Sell Offers (lowest first)
        List<BazaarOrderEntry> buyOrderBook = parseOrderSummary(product.getAsJsonArray("sell_summary"), false);
        List<BazaarOrderEntry> sellOrderBook = parseOrderSummary(product.getAsJsonArray("buy_summary"), true);

        double instantBuyPrice = !sellOrderBook.isEmpty() ? sellOrderBook.get(0).getPricePerUnit() : qsBuyPrice;
        double instantSellPrice = !buyOrderBook.isEmpty() ? buyOrderBook.get(0).getPricePerUnit() : qsSellPrice;

        return new BazaarItemSummary(targetId, instantBuyPrice, instantSellPrice, buyVolume, sellVolume,
                buyOrders, sellOrders, buyOrderBook, sellOrderBook);
    }

    private static List<BazaarOrderEntry> parseOrderSummary(JsonArray arr, boolean ascending) {
        List<BazaarOrderEntry> entries = new ArrayList<>();
        if (arr == null) return entries;
        for (JsonElement elem : arr) {
            if (!elem.isJsonObject()) continue;
            JsonObject obj = elem.getAsJsonObject();
            int orders = obj.has("orders") ? obj.get("orders").getAsInt() : 1;
            long amount = obj.has("amount") ? obj.get("amount").getAsLong() : 0L;
            double unitPrice = obj.has("pricePerUnit") ? obj.get("pricePerUnit").getAsDouble() : 0.0;
            if (amount > 0 && unitPrice > 0) {
                entries.add(new BazaarOrderEntry(orders, amount, unitPrice));
            }
        }
        Comparator<BazaarOrderEntry> cmp = Comparator.comparingDouble(BazaarOrderEntry::getPricePerUnit);
        entries.sort(ascending ? cmp : cmp.reversed());
        return entries;
    }

    /**
     * Batch-fetches [sellOfferPrice (top buy_summary), buyOrderPrice (top sell_summary)]
     * for the given Bazaar product IDs, reusing the 10s cache.
     */
    public static CompletableFuture<Map<String, double[]>> getBatchPricesAsync(Collection<String> productIds) {
        if (cachedBazaarData != null && (System.currentTimeMillis() - lastCacheTime < CACHE_TTL_MS)) {
            return CompletableFuture.completedFuture(extractBatchPrices(cachedBazaarData, productIds));
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BAZAAR_URL))
                .header("User-Agent", "DttdrtAddons/1.1.9")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .timeout(Duration.ofSeconds(12))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        drainQuietly(response);
                        return new HashMap<String, double[]>();
                    }
                    try {
                        String body = readResponseBody(response);
                        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
                        if (root.has("products") && root.get("products").isJsonObject()) {
                            cachedBazaarData = root.getAsJsonObject("products");
                            lastCacheTime = System.currentTimeMillis();
                            return extractBatchPrices(cachedBazaarData, productIds);
                        }
                    } catch (Exception ignored) {}
                    return new HashMap<String, double[]>();
                })
                .exceptionally(t -> new HashMap<>());
    }

    private static Map<String, double[]> extractBatchPrices(JsonObject products, Collection<String> productIds) {
        Map<String, double[]> map = new HashMap<>();
        if (products == null || productIds == null) return map;
        for (String id : productIds) {
            if (!products.has(id)) continue;
            JsonObject product = products.getAsJsonObject(id);
            JsonObject qs = product.has("quick_status") && product.get("quick_status").isJsonObject()
                    ? product.getAsJsonObject("quick_status") : null;
            if (qs == null) continue;
            double sellOffer = topSummaryPrice(product.getAsJsonArray("buy_summary"), true);
            if (sellOffer <= 0.0) {
                sellOffer = qs.has("buyPrice") ? qs.get("buyPrice").getAsDouble() : 0.0;
            }
            double buyOrder = topSummaryPrice(product.getAsJsonArray("sell_summary"), false);
            if (buyOrder <= 0.0) {
                buyOrder = qs.has("sellPrice") ? qs.get("sellPrice").getAsDouble() : 0.0;
            }
            map.put(id, new double[]{sellOffer, buyOrder});
        }
        return map;
    }

    private static double topSummaryPrice(JsonArray arr, boolean minPrice) {
        if (arr == null || arr.isEmpty()) return 0.0;
        double best = 0.0;
        for (JsonElement elem : arr) {
            if (!elem.isJsonObject()) continue;
            JsonObject obj = elem.getAsJsonObject();
            long amount = obj.has("amount") ? obj.get("amount").getAsLong() : 0L;
            double unitPrice = obj.has("pricePerUnit") ? obj.get("pricePerUnit").getAsDouble() : 0.0;
            if (amount <= 0 || unitPrice <= 0.0) continue;
            if (best <= 0.0 || (minPrice ? unitPrice < best : unitPrice > best)) {
                best = unitPrice;
            }
        }
        return best;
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
}
