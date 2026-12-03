package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Verifies playable-role identity, combat, and paid station revival through authenticated LAN. */
public final class PlayableRoleReviveLanTest {
    private static final long SEED = 20261020L;
    private static final double TARGET_DISTANCE = 2.4;
    private static final CharacterRoster.Faction UNRAVELED = CharacterRoster.Faction.THE_UNRAVELED;
    private static final CharacterRoster.Faction PENITENT = CharacterRoster.Faction.THE_PENITENT;
    private static final CharacterRoster.Faction BEGOTTEN = CharacterRoster.Faction.THE_BEGOTTEN;

    private record Loadout(PlayerAppearance appearance, String authoredMesh) {}
    private record Position(double x, double z) {}

    private static final List<Loadout> LOADOUTS = List.of(
        new Loadout(new PlayerAppearance(UNRAVELED, 0, "unraveled-warden", "unraveled-warden"), "psx-unraveled-warden"),
        new Loadout(new PlayerAppearance(UNRAVELED, 1, "unraveled-stitcher", "unraveled-medic"), "psx-unraveled-medic"),
        new Loadout(new PlayerAppearance(UNRAVELED, 2, "unraveled-hollow", "unraveled-shade"), "psx-unraveled-shade"),
        new Loadout(new PlayerAppearance(PENITENT, 3, "penitent-confessor", "penitent-confessor"), "psx-penitent-confessor"),
        new Loadout(new PlayerAppearance(BEGOTTEN, 0, FactionClasses.HARROWER_ID, FactionClasses.HARROWER_ID),
            "player-psx-begotten-harrower"));

    public static void main(String[] args) throws Exception {
        check(args.length==0||(args.length==1&&args[0].equals("--authored-cast")),"Unexpected role test argument");
        verifyAuthoredMeshes(args.length==1);
        var network = Files.createTempDirectory("veil-role-revive-");
        try {
            var transport = Setup.initialize(network, null);
            char[] secret = Files.readString(network.resolve("room.secret")).toCharArray();
            try {
                exercise(transport, secret);
            } finally {
                Arrays.fill(secret, '\0');
            }
        } finally {
            try (var paths = Files.walk(network)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS PLAYABLE_ROLE_REVIVE_LAN five authenticated roles, host combat, death lockout, and paid station revival");
    }

    private static void verifyAuthoredMeshes(boolean required) throws Exception {
        check(FactionClasses.all().stream().filter(FactionClasses.Role::playable).map(FactionClasses.Role::id).toList()
            .equals(LOADOUTS.stream().map(loadout -> loadout.appearance().roleId()).toList()),
            "The fixture must cover the full playable roster");
        if (PsxCharacterMeshes.models().isEmpty()) {
            check(!required, "Set -Dveil.psx.cast to the complete local authored cast");
            return;
        }
        var catalog = new AtomicReference<Map<String, GlbMesh>>();
        SwingUtilities.invokeAndWait(() -> {
            var game = MaleficVeil.gpuSmokeSession(SEED);
            try {
                catalog.set(game.gpuDynamicMeshes());
            } finally {
                game.gpuShutdown();
            }
        });
        var geometry = new HashSet<List<GlbMesh.Triangle>>();
        for (var loadout : LOADOUTS) {
            String id = PsxCharacterMeshes.playerId(loadout.appearance());
            var mesh = catalog.get().get(id);
            check(id.equals(loadout.authoredMesh()) && mesh != null && mesh.triangleCount() > 0,
                "Desktop cannot resolve " + loadout.appearance().roleId() + " to " + loadout.authoredMesh());
            check(mesh.surfaces().stream().anyMatch(surface -> surface.texture()!=null&&mesh.textureBytes(surface.texture())!=null),
                "Authored role atlas missing for " + id);
            check(geometry.add(mesh.triangles()), "Roles share identical authored geometry at " + id);
        }
        System.out.println("PASS AUTHORED_PLAYABLE_ROSTER five distinct PSX meshes and texture atlases");
    }

    private static void exercise(Hbnet.Server transport, char[] secret) throws Exception {
        var shooterKey = credentials(transport, secret);
        try (var host = new LanServer(0, SEED, null, false, HostAiSettings.defaults(), transport);
             var shooter = new NetLink("127.0.0.1", host.port(), shooterKey)) {
            ready(host, shooter);
            Position lane = placePaidStation(host.match, shooter);
            Set<String> accounts = new HashSet<>();
            accounts.add(shooter.accountKey());
            for (var loadout : LOADOUTS) {
                var actorKey = credentials(transport, secret);
                try (var actor = new NetLink("127.0.0.1", host.port(), actorKey)) {
                    ready(host, actor);
                    check(accounts.add(actor.accountKey()), "Role did not receive a distinct authenticated account");
                    exerciseRole(host.match, shooter, actor, lane, loadout);
                } finally {
                    actorKey.clear();
                }
            }
        } finally {
            shooterKey.clear();
        }
    }

    private static Hbnet.Client credentials(Hbnet.Server transport, char[] secret) throws Exception {
        return new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
    }

    private static void ready(LanServer host, NetLink client) throws InterruptedException {
        await(() -> client.accountKey() != null && client.self() != null && client.actorRole()
            && client.actorMotion() && client.actorStyle() && client.cityFloors(), "authenticated role negotiation", client);
        client.sceneReady();
        await(() -> host.match.player(client.id).ready, "host scene readiness", client);
    }

    private static Position placePaidStation(ArenaSystems host, NetLink shooter) throws InterruptedException {
        Position lane = findLane(host, shooter.id);
        var before = shooter.self();
        shooter.build(ArenaSystems.REVIVE_STATION);
        await(() -> !shooter.buildResults.isEmpty(), "revive station receipt", shooter);
        var receipt = shooter.buildResults.remove();
        check(receipt.kind() == ArenaSystems.REVIVE_STATION && receipt.reason().equals("OK")
            && receipt.cashCost() > 0 && receipt.suppliesCost() > 0, "Revive station build failed: " + receipt);
        await(() -> shooter.self().cash() == before.cash() - receipt.cashCost()
            && shooter.self().supplies() == before.supplies() - receipt.suppliesCost(), "station material debit", shooter);
        await(() -> shooter.structures.stream().anyMatch(device -> device.kind() == ArenaSystems.REVIVE_STATION
            && device.x() == lane.x() + 1.1 && device.y() == lane.z()), "replicated station position", shooter);
        return lane;
    }

    private static Position findLane(ArenaSystems host, int shooterId) {
        synchronized (host) {
            // Keep incidental Lost spawns from entering this deterministic PvP sightline.
            host.world.npcs.clear();
            var shooter = host.player(shooterId);
            for (int z = -144; z <= 264; z += 5) for (int x = -144; x <= 264; x += 5) {
                double startX = x + .5, startZ = z + .5, targetX = startX + TARGET_DISTANCE;
                if (host.world.detailedCity(startX, startZ) || !host.world.canWalk(startX, startZ)
                    || !host.world.canWalk(targetX, startZ - .125)
                    || !host.world.lineClear(startX, startZ, targetX, startZ)) continue;
                place(shooter, startX, startZ);
                if (host.reviewBuild(shooterId, ArenaSystems.REVIVE_STATION).allowed())
                    return new Position(startX, startZ);
            }
        }
        throw new AssertionError("No buildable wilderness sightline for station revival");
    }

    private static void exerciseRole(ArenaSystems host, NetLink shooter, NetLink actor, Position lane, Loadout loadout)
            throws InterruptedException {
        var expected = loadout.appearance();
        actor.selectFaction(expected.faction());
        await(() -> actor.faction().equals(expected.factionId()), "faction " + expected.factionId(), shooter, actor);
        if (FactionClasses.HARROWER_ID.equals(expected.roleId())) {
            check(actor.selectRole(expected.roleId()), "Client could not request typed Harrower selection");
        } else {
            actor.choose(expected.classId());
        }
        await(() -> observes(shooter, actor, loadout, 100), "living appearance " + expected.roleId(), shooter, actor);

        boolean carrying=expected.roleId().equals("unraveled-warden");
        if(carrying){
            var container=host.cityLoot.containers().stream().filter(c->host.world.canWalk(c.x()+1,c.y())&&
                host.world.lineClear(c.x()+1,c.y(),c.x(),c.y())).findFirst().orElseThrow();
            synchronized(host){place(host.player(actor.id),container.x()+1,container.y());}
            actor.scavenge(container.id());
            await(() -> actor.itemResults.contains("SCAVENGE_RESULT|"+container.id()+"|OK")&&
                actor.survivalInventory.equals(Map.of(container.item().name(),container.quantity())),
                "real salvage before death",shooter,actor);
        }
        double targetX = lane.x() + TARGET_DISTANCE;
        synchronized (host) {
            place(host.player(actor.id), targetX, lane.z() - .125);
            // Elapse the real host's arrival protection and any prior shot cooldown.
            for (int i = 0; i < 7; i++) host.advance(1000);
        }
        actor.state(targetX, lane.z(), 0, 0);
        await(() -> actor.self().x() == targetX && actor.self().y() == lane.z()
            && observes(shooter, actor, loadout, 100), "host accepted movement and peer pose", shooter, actor);

        if (shooter.self().shellClip() < 2) {
            shooter.reload(1);
            await(() -> shooter.self().shellClip() >= 2, "host shotgun reload", shooter, actor);
        }
        fire(shooter, actor);
        host.advance(900);
        fire(shooter, actor);
        await(() -> actor.self().dead() && observes(shooter, actor, loadout, 0),
            "shared death and appearance", shooter, actor);
        if(carrying)await(() -> actor.survivalInventory.isEmpty(),"carried stock cleared on the same connection",shooter,actor);
        actor.respawn(0);
        await(() -> actor.respawnResults.contains("WAIT"), "server death lockout", shooter, actor);
        check(actor.self().dead() && actor.self().shellClip() == 0 && actor.self().pistolClip() == 0,
            "The fallen player kept loaded weapons or bypassed the wait");

        for (int i = 0; i < 3; i++) host.advance(1000);
        await(() -> !actor.self().dead() && observes(shooter, actor, loadout, 35),
            "shared station revive and unchanged appearance", shooter, actor);
        check(actor.self().x() == targetX && actor.self().y() == lane.z() && actor.self().shellClip() == 0
            && actor.self().pistolClip() == 0, "Station revival displaced the player or gave free ammunition");
        check(actor.survivalInventory.isEmpty(),"Station revival restored lost carried stock");
        System.out.println("PASS ROLE_STATION_REVIVAL role=" + expected.roleId());
    }

    private static void place(ArenaSystems.Player actor, double x, double z) {
        actor.x = x;
        actor.y = z;
        actor.angle = 0;
        actor.resetWalkingPose();
    }

    private static void fire(NetLink shooter, NetLink actor) throws InterruptedException {
        long sequence = shooter.fire(1);
        await(() -> !shooter.shots.isEmpty(), "host shotgun receipt", shooter, actor);
        var receipt = shooter.shots.remove();
        check(receipt.sequence() == sequence && receipt.fired() && receipt.outcome().equals("PLAYER")
            && receipt.targetId() == actor.id && receipt.damage() > 0, "Shot did not damage the selected role: " + receipt);
    }

    private static boolean observes(NetLink shooter, NetLink actor, Loadout loadout, int health) {
        var remote = shooter.others.get(actor.id);
        var local = actor.self();
        return remote != null && local != null && local.health() == health && remote.hp == health
            && loadout.appearance().equals(remote.appearance())
            && remote.motion() != null && remote.walkingPose().equals(local.walkingPose())
            && remote.opacity == local.visibility();
    }

    private static void await(BooleanSupplier condition, String step, NetLink... clients) throws InterruptedException {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (var client : clients) {
                check(client.connected(), "Client disconnected during " + step);
                client.npcs.clear();
            }
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out during " + step);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
