package com.dttdrt.addons.test;

import com.dttdrt.addons.api.CoflnetAhApi;
import com.dttdrt.addons.api.HypixelBazaarApi;
import com.dttdrt.addons.api.ItemDatabase;
import com.dttdrt.addons.api.PriceHistoryApi;
import com.dttdrt.addons.features.market.model.AhItemListing;
import com.dttdrt.addons.features.market.model.BazaarItemSummary;
import com.dttdrt.addons.features.market.model.PriceHistoryPoint;
import com.dttdrt.addons.features.market.model.SkyblockItem;
import com.dttdrt.addons.util.NumberFormatUtils;

import java.util.List;

public class ApiTestRunner {
    public static void main(String[] args) throws Exception {
        System.out.println("=== 1. Fuzzy Search Test ===");
        ItemDatabase.syncFullCatalogAsync().get();
        System.out.println("Synced catalog size: " + ItemDatabase.getCatalogSize());

        String[] testQueries = {"hyp", "aote", "manticore", "enchanted", "necron"};
        for (String q : testQueries) {
            List<SkyblockItem> matches = ItemDatabase.fuzzySearch(q, false);
            System.out.println("Query '" + q + "' returned " + matches.size() + " matches:");
            for (SkyblockItem m : matches) {
                System.out.println("  -> [" + m.getTier() + "] " + m.getName() + " | Material: " + m.getVanillaMaterial()
                        + (m.getSkinValue() != null ? " | HasSkin: true" : ""));
            }
        }

        System.out.println("\n=== 2. Live Coflnet AH Lowest 7 BIN + Player Name Test ===");
        for (String ahTag : new String[]{"HYPERION", "SHADOW_FURY"}) {
            List<AhItemListing> bins = CoflnetAhApi.getLowestBinsAsync(ahTag, 7, true).get();
            Thread.sleep(1000);
            System.out.println("Found " + bins.size() + " lowest BIN auctions for " + ahTag + ":");
            long now = System.currentTimeMillis();
            for (int i = 0; i < bins.size(); i++) {
                AhItemListing l = bins.get(i);
                System.out.println("  #" + (i + 1) + " " + NumberFormatUtils.formatCompact(l.getPrice())
                        + " (" + NumberFormatUtils.formatWithCommas(l.getPrice()) + ") | Seller: " + l.getSellerName()
                        + " | " + l.getRelativeAgeString() + " | active=" + (l.getEndTimestamp() > now));
            }
        }

        System.out.println("\n=== 3. Live Hypixel Official Bazaar + Order Book Test ===");
        for (String bzTag : new String[]{"RECOMBOBULATOR_3000", "BOOSTER_COOKIE"}) {
            BazaarItemSummary bz = HypixelBazaarApi.getBazaarSummaryAsync(bzTag, true).get();
            if (bz != null) {
                double topSellOffer = bz.getSellOrderBook().isEmpty() ? 0 : bz.getSellOrderBook().get(0).getPricePerUnit();
                double topBuyOrder = bz.getBuyOrderBook().isEmpty() ? 0 : bz.getBuyOrderBook().get(0).getPricePerUnit();
                System.out.println("Bazaar data for " + bzTag + ":");
                System.out.println("  Instant Buy: " + bz.getInstantBuyPrice() + " (topSellOffer=" + topSellOffer + ")"
                        + " | Instant Sell: " + bz.getInstantSellPrice() + " (topBuyOrder=" + topBuyOrder + ")");
                System.out.println("  Buy Orders rows: " + bz.getBuyOrderBook().size() + " | Sell Orders rows: " + bz.getSellOrderBook().size());
            }
        }

        System.out.println("\n=== 4. Live Price History Test ===");
        List<PriceHistoryPoint> ahHist = PriceHistoryApi.getAhHistoryAsync("HYPERION", "day").get();
        List<PriceHistoryPoint> bzHist = PriceHistoryApi.getBazaarHistoryAsync("BOOSTER_COOKIE", "hour").get();
        System.out.println("AH day points: " + ahHist.size()
                + (ahHist.isEmpty() ? "" : " [" + ahHist.get(0).getTimestampLabel() + " .. " + ahHist.get(ahHist.size() - 1).getTimestampLabel() + "]"));
        System.out.println("BZ hour points: " + bzHist.size()
                + (bzHist.isEmpty() ? "" : " [" + bzHist.get(0).getTimestampLabel() + " .. " + bzHist.get(bzHist.size() - 1).getTimestampLabel() + "]"));

        System.out.println("\n=== ALL TESTS COMPLETED SUCCESSFULLY ===");
    }
}
