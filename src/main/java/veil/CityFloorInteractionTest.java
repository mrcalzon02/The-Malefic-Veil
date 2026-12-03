package veil;

/** Ground devices and benches cannot be used through an upper deck. */
public final class CityFloorInteractionTest {
    private record Fixture(CityTraversal.Stair stair, double x, double y,
                           double targetX, double targetY, double benchX, double benchY, double aim) {}

    private static void check(boolean accepted, String detail) {
        if (!accepted) throw new AssertionError(detail);
    }

    private static Fixture fixture(World world) {
        for (CityTraversal.Stair stair : world.cityTraversal.stairs()) {
            if (stair.lowerLevel() != 0) continue;
            double landing = stair.run() + .3;
            double x = stair.worldX(landing, 0);
            double y = stair.worldY(landing, 0);
            if (!world.canWalk(x, y) || !world.cityTraversal.supports(1, x, y)) continue;
            for (double side : new double[]{-1.1, 1.1}) {
                double tx = stair.worldX(landing, side);
                double ty = stair.worldY(landing, side);
                double bx = stair.worldX(landing, -side);
                double by = stair.worldY(landing, -side);
                if (world.canWalk(tx, ty) && world.lineClear(x, y, tx, ty)
                        && world.cityTraversal.supports(1, tx, ty)
                        && world.canWalk(bx, by) && world.lineClear(x, y, bx, by))
                    return new Fixture(stair, x, y, tx, ty, bx, by, Math.atan2(ty-y, tx-x));
            }
        }
        throw new AssertionError("No shared ground and upper landing projection");
    }

    private static void climb(ArenaSystems host, ArenaSystems.Player player, Fixture route) {
        CityTraversal.Stair stair = route.stair();
        double start = -.35;
        player.x = stair.worldX(start, 0);
        player.y = stair.worldY(start, 0);
        player.resetWalkingPose();
        check(host.world.canWalk(player.x, player.y), "lower stair approach is blocked");
        double run = stair.run() + .3;
        int steps = (int)Math.ceil((run - start) / .15);
        for (int i = 1; i <= steps; i++) {
            double at = start + (run - start) * i / steps;
            host.advance(100);
            check(host.move(player.id, stair.worldX(at, 0), stair.worldY(at, 0), route.aim(), 0),
                "host rejected stair movement at " + at);
        }
        check(player.walkingPose().level() == 1 && player.walkingPose().stair() < 0
                && Math.abs(player.elevation() - CityLayout.SECTION) < 1e-6,
            "host never reached the supported upper deck");
    }

    public static void main(String[] args) {
        ArenaSystems host = new ArenaSystems(20261020, false, CityLayout.Version.FRONTAGE);
        ArenaSystems.Player player = host.join(1);
        Fixture route = fixture(host.world);
        climb(host, player, route);
        host.world.npcs.clear();

        World.Device bench = new World.Device(route.benchX(), route.benchY(), ArenaSystems.FIELD_BENCH);
        bench.ownerId = player.id;
        bench.ownerKey = player.accountKey;
        World.Device target = new World.Device(route.targetX(), route.targetY(), ArenaSystems.BARRICADE);
        target.ownerId = 2;
        target.ownerKey = "guest_2";
        host.world.devices.add(bench);
        host.world.devices.add(target);
        int scrap = player.scrap;
        int pickup = host.world.pickups.size();
        host.world.pickups.add(new World.Pickup(route.x(), route.y(), 2));

        check(host.fire(player.id, 0), "upper-floor shot did not fire");
        check(target.hp == 100, "upper-floor shot damaged a device beneath the deck");
        check(!host.pickup(player.id, pickup), "upper-floor pickup reached through the deck");
        check(host.arsenal.view(player.id).benchTier() == 0, "upper-floor view exposed the ground bench");
        check(host.arsenal.craft(player.id, 40).reason().equals("OWN_BENCH_REQUIRED"),
            "upper-floor crafting found the bench beneath the deck");
        check(host.arsenal.upgrade(player.id).reason().equals("OWN_BENCH_REQUIRED")
                && bench.tier == 1 && player.scrap == scrap,
            "upper-floor bench upgrade reached through the deck");

        ArenaSystems.Player ground = host.join(3);
        ground.x = route.x();
        ground.y = route.y();
        ground.angle = route.aim();
        ground.resetWalkingPose();
        bench.ownerId = ground.id;
        bench.ownerKey = ground.accountKey;
        check(host.arsenal.view(ground.id).benchTier() == 1, "ground player cannot see their own bench");
        check(host.arsenal.craft(ground.id, 40).ok() && ground.scrap == scrap - 2,
            "ground player cannot craft ammunition at their own bench");
        check(host.pickup(ground.id, pickup), "ground pickup should remain reachable");
        check(host.fire(ground.id, 0) && target.hp < 100,
            "ground shot no longer damages the device on its own floor");
        System.out.println("PASS CityFloorInteractionTest: real stair ascent, projected ground device, bench, and pickup separation");
    }
}
