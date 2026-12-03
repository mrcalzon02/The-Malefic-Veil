package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** The reference freight terminal loads through its real doorway and saves the live truck. */
public final class WarehouseCargoLanTest {
    private static final long SEED = 20261020L;
    private static final int YARD = 0, TRUCK = 0;
    private static final double BAY_X = 118.5, BAY_Z = 34.5, PARK_X = 121.5;
    private static final double ROAD_HEADING = Math.PI / 2;
    private static final String RESOURCE = "METAL_STOCK";

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void await(BooleanSupplier condition, String detail, NetLink... peers) throws InterruptedException {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (var peer : peers) {
                check(peer.connected(), "Peer " + peer.id + " disconnected during " + detail);
                // Gameplay consumes these transient actor events each frame.
                peer.npcs.clear();
            }
            if (condition.getAsBoolean()) return;
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static void ready(LanServer host, NetLink client) throws InterruptedException {
        await(() -> client.accountKey() != null && client.cityFloors()
            && client.cargoYards.containsKey(YARD) && client.cars.containsKey(TRUCK), "freight snapshot", client);
        check(client.cityVersion == CityLayout.Version.FRONTAGE, "Client joined a different city layout");
        client.selectFaction(CharacterRoster.Faction.THE_UNRAVELED);
        await(() -> client.faction().equals("THE_UNRAVELED"), "faction admission", client);
        client.sceneReady();
        await(() -> host.match.player(client.id).ready, "scene ready", client);
    }

    private static void stageOnFoot(LanServer host, NetLink driver, double x) {
        synchronized (host.match) {
            var player = host.match.player(driver.id);
            player.x = x;
            player.y = BAY_Z;
            player.resetWalkingPose();
        }
    }

    private static void walk(NetLink driver, NetLink observer, double from, double to) throws InterruptedException {
        int steps = (int)Math.ceil(Math.abs(from - to) / .125);
        double heading = to < from ? Math.PI : 0;
        for (int i = 1; i <= steps; i++) {
            double x = from + (to - from) * i / steps;
            Thread.sleep(20);
            driver.state(x, BAY_Z, heading, 0);
            await(() -> driver.self() != null && Math.abs(driver.self().x() - x) < .00001
                && Math.abs(driver.self().y() - BAY_Z) < .00001, "ground route through the freight door", driver, observer);
        }
    }

    private static void expectLoad(NetLink driver, boolean accepted) throws InterruptedException {
        driver.loadCargo(TRUCK, YARD);
        await(() -> !driver.cargoResults.isEmpty(), "cargo load response", driver);
        check(driver.cargoResults.remove().equals(accepted ? "LOAD|OK" : "LOAD|REJECTED"),
            "Unexpected host freight load decision");
    }

    private static void verifyMountedLoad(NetLink driver, NetLink observer, LanServer host) throws IOException {
        var local = TruckView.local(host.match.vehicles.state(TRUCK), host.match.vehicles.cargo(TRUCK));
        var remote = TruckView.network(observer.cars.get(TRUCK), observer.truckCargo);
        check(local != null && local.loaded() && remote != null && remote.loaded(), "Loaded model is missing");
        check(TruckView.hasDriver(observer.cars.get(TRUCK).hp(), observer.cars.get(TRUCK).driverId(), driver.id),
            "Observer did not receive the occupied loaded truck");
        var instances = new ArrayList<UrbanScene.ModelInstance>();
        remote.appendMeshes(instances);
        check(instances.size() == 3 && instances.get(0).model().equals("truck-green")
            && instances.get(1).model().equals(VehicleCabin.modelId("truck-green"))
            && instances.get(2).equals(remote.cargoInstance()), "Occupied truck dropped its cab, body or bed load");
        var cargo = remote.cargoInstance();
        check(cargo.model().equals("truck-green-cargo") && cargo.heightOffset() > 0
            && GlbMesh.asset(cargo.model()).triangleCount() > 0, "No source cargo mesh on the truck bed");
    }

    private static Vehicles.State run(WorldCreationConfig settings, Hbnet.Server transport,
            Hbnet.Client first, Hbnet.Client second) throws Exception {
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), transport);
             var driver = new NetLink("127.0.0.1", host.port(), first);
             var observer = new NetLink("127.0.0.1", host.port(), second)) {
            ready(host, driver);
            ready(host, observer);
            var world = host.match.world;
            var terminal = world.city.plots().stream().filter(plot -> plot.x() == 18 && plot.y() == 4)
                .findFirst().orElseThrow();
            var door = world.city.entrances(terminal).stream()
                .filter(entry -> entry.roadFacing() && entry.side() == CityLayout.Side.EAST)
                .findFirst().orElseThrow();
            var yard = host.match.cargo.sites().get(YARD);
            check(yard.id() == YARD && yard.plot().equals("2x2_resource_freight-terminal")
                && yard.x() + .5 == BAY_X && yard.y() + .5 == BAY_Z && yard.resource().equals(RESOURCE)
                && yard.stock() == 1 && yard.groundMesh().equals("pallet"), "Freight yard identity or stock changed");
            check(door.x() == 120 && door.y() == BAY_Z && world.lineClear(BAY_X, BAY_Z, PARK_X, BAY_Z),
                "The freight bay and street parking do not line up through the east door");

            double blockedZ = 37.5;
            check(!world.lineClear(BAY_X, BAY_Z, BAY_X, blockedZ) && blockedZ - BAY_Z < 4.2,
                "The wall control must be obstructed while still within loading range");
            check(host.match.vehicles.restore(TRUCK, BAY_X, blockedZ, 0, 100, 200),
                "Cannot park the wall control truck");
            stageOnFoot(host, driver, BAY_X);
            expectLoad(driver, false);
            check(host.match.cargo.sites().get(YARD).stock() == 1
                && host.match.vehicles.cargo(TRUCK).resourceType() == null, "Denied transfer depleted the pallet");

            check(host.match.vehicles.restore(TRUCK, PARK_X, BAY_Z, ROAD_HEADING, 100, 200),
                "Cannot park at the east loading door");
            stageOnFoot(host, driver, 120.375);
            walk(driver, observer, 120.375, 119);
            expectLoad(driver, true);
            await(() -> RESOURCE.equals(driver.truckCargo.get(TRUCK))
                && RESOURCE.equals(observer.truckCargo.get(TRUCK))
                && observer.cargoYards.get(YARD).stock() == 0, "cargo and depleted pallet replication", driver, observer);
            expectLoad(driver, false);

            walk(driver, observer, 119, 119.75);
            driver.ride(TRUCK);
            await(() -> driver.drivenCar() == TRUCK && observer.cars.get(TRUCK).driverId() == driver.id,
                "occupied truck replication", driver, observer);
            verifyMountedLoad(driver, observer, host);
            driver.drive(1, 0);
            await(() -> {
                var car = observer.cars.get(TRUCK);
                return car.y() >= BAY_Z + 6 && car.speed() > 0;
            }, "a six metre loaded drive along the east street", driver, observer);
            var driving = host.match.vehicles.state(TRUCK);
            check(Math.abs(driving.x() - PARK_X) < .00001 && driving.speed() <= 3.2
                && driving.hp() == 200 && driving.fuel() < 100
                && RESOURCE.equals(host.match.vehicles.cargo(TRUCK).resourceType()),
                "Loaded truck left the lane or lost its cargo");
            synchronized (host.match) {
                // Advance the standard coast-to-stop on the host without a wall-clock wait.
                check(host.match.driveVehicle(driver.id, 0, 0), "Host refused to stop the occupied truck");
                for (int ticks = 0; ticks < 40 && host.match.vehicles.state(TRUCK).speed() != 0; ticks++)
                    host.match.advance(100);
                check(host.match.vehicles.state(TRUCK).speed() == 0, "Truck did not coast to a stop");
            }
            driver.exitCar();
            await(() -> !driver.rideResults.isEmpty() && driver.rideResults.contains("EXITED")
                && observer.cars.get(TRUCK).driverId() < 0, "dismount replication", driver, observer);
            host.saveNow();
            return host.match.vehicles.state(TRUCK);
        }
    }

    private static void verifyRestart(WorldCreationConfig settings, Hbnet.Server transport,
            Hbnet.Client first, Vehicles.State parked) throws Exception {
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), transport);
             var client = new NetLink("127.0.0.1", host.port(), first)) {
            ready(host, client);
            await(() -> RESOURCE.equals(client.truckCargo.get(TRUCK)), "loaded truck after restart", client);
            var yard = client.cargoYards.get(YARD);
            var actual = host.match.vehicles.state(TRUCK);
            check(yard.stock() == 0 && yard.x() + .5 == BAY_X && yard.y() + .5 == BAY_Z
                && yard.type().equals(RESOURCE) && host.match.cargo.sites().get(YARD).refillAt() > host.match.cargo.time()
                && actual.driverId() < 0 && actual.x() == parked.x() && actual.y() == parked.y()
                && actual.fuel() == parked.fuel(), "Restart lost or duplicated the truck, pallet or cooldown");
        }
    }

    private static void deleteFixture(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        var settings = new WorldCreationConfig("Warehouse LAN " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-warehouse-keys-");
        try {
            var transport = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var first = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            var second = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            try {
                settings.saveNew();
                try {
                    verifyRestart(settings, transport, first, run(settings, transport, first, second));
                } finally {
                    deleteFixture(settings.directory());
                }
            } finally {
                Arrays.fill(key, '\0');
                first.clear();
                second.clear();
            }
        } finally {
            deleteFixture(network);
        }
        System.out.println("PASS WAREHOUSE_CARGO_LAN east door, wall denial, occupied load, loaded drive, durable cargo and pallet");
    }
}
