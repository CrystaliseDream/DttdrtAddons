package com.dttdrt.addons.api;

import com.dttdrt.addons.features.market.model.PriceHistoryPoint;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Fetches historical price series for AH and Bazaar items from Coflnet.
 */
public class PriceHistoryApi {
    private static final String COFL_BASE = "https://sky.coflnet.com/api";
    private static final DateTimeFormatter LOCAL_LABEL_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Fetches AH price history. Range: "day", "week", or "month".
     */
    public static CompletableFuture<List<PriceHistoryPoint>> getAhHistoryAsync(String itemId, String range) {
        if (itemId == null || itemId.trim().isEmpty()) {
            return CompletableFuture.completedFuture(new ArrayList<>());
        }
        String r = (range == null || range.isEmpty()) ? "week" : range.toLowerCase(Locale.ROOT);
        String encodedId = URLEncoder.encode(itemId.toUpperCase(Locale.ROOT).trim(), StandardCharsets.UTF_8);
        String url = COFL_BASE + "/item/price/" + encodedId + "/history/" + r;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "DttdrtAddons/1.2.0")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    List<PriceHistoryPoint> points = new ArrayList<>();
                    if (resp.statusCode() == 200) {
                        try {
                            JsonElement parsed = JsonParser.parseString(resp.body());
                            if (parsed.isJsonArray()) {
                                JsonArray arr = parsed.getAsJsonArray();
                                for (JsonElement el : arr) {
                                    if (!el.isJsonObject()) continue;
                                    JsonObject obj = el.getAsJsonObject();
                                    double min = obj.has("min") && !obj.get("min").isJsonNull() ? obj.get("min").getAsDouble() : 0;
                                    double avg = obj.has("avg") && !obj.get("avg").isJsonNull() ? obj.get("avg").getAsDouble() : min;
                                    String rawTime = obj.has("time") && !obj.get("time").isJsonNull() ? obj.get("time").getAsString() : "";
                                    long epoch = parseUtcEpochMillis(rawTime);
                                    String time = formatTimeLabel(epoch, rawTime);
                                    if (avg > 0 || min > 0) {
                                        points.add(new PriceHistoryPoint(epoch, time, avg > 0 ? avg : min, min > 0 ? min : avg));
                                    }
                                }
                                points.sort(Comparator.comparingLong(PriceHistoryPoint::getEpochMillis));
                            }
                        } catch (Exception ignored) {}
                    }
                    return points;
                })
                .exceptionally(ex -> new ArrayList<>());
    }

    /**
     * Fetches Bazaar price history. Range: "hour", "day", or "week".
     */
    public static CompletableFuture<List<PriceHistoryPoint>> getBazaarHistoryAsync(String productId, String range) {
        if (productId == null || productId.trim().isEmpty()) {
            return CompletableFuture.completedFuture(new ArrayList<>());
        }
        String r = (range == null || range.isEmpty()) ? "week" : range.toLowerCase(Locale.ROOT);
        String encodedId = URLEncoder.encode(productId.toUpperCase(Locale.ROOT).trim(), StandardCharsets.UTF_8);
        String url = COFL_BASE + "/bazaar/" + encodedId + "/history/" + r;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "DttdrtAddons/1.2.0")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        return HTTP_CLIENT.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    List<PriceHistoryPoint> points = new ArrayList<>();
                    if (resp.statusCode() == 200) {
                        try {
                            JsonElement parsed = JsonParser.parseString(resp.body());
                            if (parsed.isJsonArray()) {
                                JsonArray arr = parsed.getAsJsonArray();
                                for (JsonElement el : arr) {
                                    if (!el.isJsonObject()) continue;
                                    JsonObject obj = el.getAsJsonObject();
                                    double buy = obj.has("buy") && !obj.get("buy").isJsonNull() ? obj.get("buy").getAsDouble() : 0;
                                    double sell = obj.has("sell") && !obj.get("sell").isJsonNull() ? obj.get("sell").getAsDouble() : 0;
                                    String rawTs = obj.has("timestamp") && !obj.get("timestamp").isJsonNull() ? obj.get("timestamp").getAsString() : "";
                                    long epoch = parseUtcEpochMillis(rawTs);
                                    String time = formatTimeLabel(epoch, rawTs);
                                    if (buy > 0 || sell > 0) {
                                        points.add(new PriceHistoryPoint(epoch, time, buy, sell));
                                    }
                                }
                                points.sort(Comparator.comparingLong(PriceHistoryPoint::getEpochMillis));
                            }
                        } catch (Exception ignored) {}
                    }
                    return points;
                })
                .exceptionally(ex -> new ArrayList<>());
    }

    private static long parseUtcEpochMillis(String iso) {
        if (iso == null || iso.isEmpty()) return 0L;
        try {
            if (iso.endsWith("Z")) {
                return Instant.parse(iso).toEpochMilli();
            }
            if (iso.length() > 10 && (iso.indexOf('+', 10) >= 0 || iso.indexOf('-', 10) >= 0)) {
                return OffsetDateTime.parse(iso).toInstant().toEpochMilli();
            }
            return LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static String formatTimeLabel(long epochMillis, String fallbackIso) {
        if (epochMillis > 0L) {
            return Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(LOCAL_LABEL_FMT);
        }
        if (fallbackIso == null || fallbackIso.length() < 16) return fallbackIso != null ? fallbackIso : "";
        return fallbackIso.substring(5, 10) + " " + fallbackIso.substring(11, 16);
    }
}
