package veil;

import java.util.List;
import java.util.Map;

import static veil.SurvivalCrafting.Item.*;

/** Search pools for physical containers on the generated city map. */
final class CitySiteSalvage {
    record Entry(SurvivalCrafting.Item item, int weight, int minimum, int maximum) {
        Entry {
            if (item == null || weight < 1 || minimum < 1 || maximum < minimum)
                throw new IllegalArgumentException("Invalid city salvage entry");
        }

        int quantity(long roll) {
            return minimum + Math.floorMod(roll >>> 19, maximum - minimum + 1);
        }
    }

    record Reward(SurvivalCrafting.Item item, int quantity) {}

    private static final Map<CityLootEconomy.Source, List<Entry>> POOLS = Map.of(
        CityLootEconomy.Source.DUMPSTER, List.of(
            entry(FIBER, 1, 1, 3), entry(EDIBLES, 1, 1, 3),
            entry(DIRTY_WATER, 1, 1, 3), entry(MEDICINAL_HERBS, 1, 1, 3), entry(TIMBER, 1, 1, 3)),
        CityLootEconomy.Source.TRUCK, List.of(
            entry(FIBER, 1, 1, 3), entry(FIELD_STONE, 1, 1, 3),
            entry(RAW_ORE, 1, 1, 3), entry(TIMBER, 1, 1, 3), entry(EDIBLES, 1, 1, 3)),
        CityLootEconomy.Source.MARKET_STOCK, List.of(
            entry(EDIBLES, 6, 1, 3), entry(RATIONS, 2, 1, 2),
            entry(CLEAN_WATER, 2, 1, 2), entry(FIBER, 1, 1, 2)),
        CityLootEconomy.Source.PHARMACY_STOCK, List.of(
            entry(MEDICINAL_HERBS, 5, 1, 3), entry(BANDAGE, 3, 1, 2),
            entry(CLEAN_WATER, 2, 1, 2)),
        CityLootEconomy.Source.WORKSHOP_SALVAGE, List.of(
            entry(RAW_ORE, 5, 1, 3), entry(TIMBER, 3, 1, 3),
            entry(FIBER, 2, 1, 2), entry(FIELD_STONE, 1, 1, 2)),
        CityLootEconomy.Source.DEPOT_STOCK, List.of(
            entry(TIMBER, 5, 2, 4), entry(FIBER, 4, 2, 4),
            entry(EDIBLES, 3, 1, 2), entry(RAW_ORE, 2, 1, 2))
    );

    private CitySiteSalvage() {}

    private static Entry entry(SurvivalCrafting.Item item, int weight, int minimum, int maximum) {
        return new Entry(item, weight, minimum, maximum);
    }

    static List<Entry> pool(CityLootEconomy.Source source) {
        return POOLS.get(source);
    }

    static Reward reward(CityLootEconomy.Source source, long roll) {
        List<Entry> entries = pool(source);
        int ticket = Math.floorMod(roll, entries.stream().mapToInt(Entry::weight).sum());
        for (Entry entry : entries) {
            if (ticket < entry.weight()) return new Reward(entry.item(), entry.quantity(roll));
            ticket -= entry.weight();
        }
        throw new IllegalStateException("City drop pool is incomplete for " + source);
    }

    static CityLootEconomy.Source source(CityLayout city, World.UrbanProp prop) {
        boolean dumpster = prop.model().equals("detail-dumpster-closed");
        boolean truck = prop.model().startsWith("truck-");
        if (!dumpster && !truck) return null;
        int tileX = (int) Math.floor(prop.x()), tileY = (int) Math.floor(prop.y());
        CityLayout.Category category = city.categoryAt(tileX, tileY);
        if (category == CityLayout.Category.SAFE) return null;
        if (category == CityLayout.Category.RESOURCE) {
            int cellX = tileX / CityLayout.CELL, cellY = tileY / CityLayout.CELL;
            for (CityLayout.Plot plot : city.plots()) {
                if (cellX < plot.x() || cellX >= plot.right() || cellY < plot.y() || cellY >= plot.bottom())
                    continue;
                String template = plot.template().id();
                String role = template.substring(template.lastIndexOf('_') + 1);
                CityLootEconomy.Source themed = switch (role) {
                    case "abandoned-market" -> CityLootEconomy.Source.MARKET_STOCK;
                    case "field-pharmacy" -> CityLootEconomy.Source.PHARMACY_STOCK;
                    case "workshop", "salvage-yard", "vehicle-scrapyard" -> CityLootEconomy.Source.WORKSHOP_SALVAGE;
                    case "supply-depot", "freight-terminal" -> CityLootEconomy.Source.DEPOT_STOCK;
                    default -> null;
                };
                if (themed != null) return themed;
                break;
            }
        }
        return truck ? CityLootEconomy.Source.TRUCK : CityLootEconomy.Source.DUMPSTER;
    }
}
