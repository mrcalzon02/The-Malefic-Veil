package veil;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Physical generated sites feed the existing authoritative scavenging transaction. */
public final class CitySiteSalvageTest {
    private static final Set<CityLootEconomy.Source> THEMED = EnumSet.of(
        CityLootEconomy.Source.MARKET_STOCK, CityLootEconomy.Source.PHARMACY_STOCK,
        CityLootEconomy.Source.WORKSHOP_SALVAGE, CityLootEconomy.Source.DEPOT_STOCK);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static double[] approach(World world, CityLootEconomy.Container container) {
        for (double dx = -2; dx <= 2; dx += .4) {
            for (double dy = -2; dy <= 2; dy += .4) {
                double x = container.x() + dx, y = container.y() + dy;
                if (world.canWalk(x, y) && world.lineClear(x, y, container.x(), container.y()))
                    return new double[]{x, y};
            }
        }
        return null;
    }

    private static void transact(World world, CityLootEconomy economy,
                                 CityLootEconomy.Container source, double[] player) {
        SurvivalCrafting full = new SurvivalCrafting();
        check(full.acquire(SurvivalCrafting.Item.FIBER, 200, false), "Cannot set up a full bag");
        check(!economy.scavenge(source.id(), player[0], player[1], full),
              "Overweight scavenging was accepted");
        check(!economy.looted(source.id()), "Full bag spent the source");
        SurvivalCrafting normal = new SurvivalCrafting();
        check(!economy.scavenge(source.id(), source.x() + 4, source.y(), normal),
              "Out-of-range scavenging was accepted");
        check(!economy.scavenge(source.id(), Double.NaN, source.y(), normal),
              "Non-finite host position was accepted");
        check(economy.scavenge(source.id(), player[0], player[1], normal),
              "Could not search reachable " + source.source());
        check(normal.count(source.item()) == source.quantity(), "Search minted wrong item quantity");
        check(economy.looted(source.id()), "Accepted search did not deplete");
        check(!economy.scavenge(source.id(), player[0], player[1], new SurvivalCrafting()),
              "Second character duplicated the source");
        check(world.worldStructureAt(source.x(), source.y(), .1),
              "Searchable city footprint became buildable");
    }

    public static void main(String[] args) {
        Set<CityLootEconomy.Source> reached = EnumSet.noneOf(CityLootEconomy.Source.class);
        for (long seed : List.of(11L, 93L, 20261021L, 3732L, 6423L, 2013L, 825L, 319841L)) {
            World world = new World(seed, CityLayout.Version.FRONTAGE);
            CityLootEconomy economy = new CityLootEconomy(world);
            check(economy.containers().equals(new CityLootEconomy(world).containers()),
                  "Generated pools are not deterministic");
            for (var source : economy.containers()) {
                check(world.city.categoryAt((int) source.x(), (int) source.y()) != CityLayout.Category.SAFE,
                      "Protected city plot received salvage");
                boolean validDrop = CitySiteSalvage.pool(source.source()).stream().anyMatch(row ->
                    row.item() == source.item() && row.minimum() <= source.quantity() &&
                    row.maximum() >= source.quantity());
                check(validDrop, "Source selected an item outside its pool");
                if (!THEMED.contains(source.source()) || reached.contains(source.source())) continue;
                double[] player = approach(world, source);
                if (player == null) continue;
                transact(world, economy, source, player);
                reached.add(source.source());
            }
            if (reached.containsAll(THEMED)) break;
        }
        check(reached.containsAll(THEMED), "Missing reachable phased city salvage pools: " + reached);
        System.out.println("PASS CitySiteSalvageTest: " + reached);
    }
}
