package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Separate authenticated clients verify the host-selected actor visual and the legacy wire shapes. */
public final class PlayerAppearanceLanTest {
    private static final long SEED = 20261020L;
    private static final CharacterRoster.Faction UNRAVELED = CharacterRoster.Faction.THE_UNRAVELED;
    private static final CharacterRoster.Faction PENITENT = CharacterRoster.Faction.THE_PENITENT;
    private static final PlayerAppearance WARDEN =
        new PlayerAppearance(UNRAVELED, 0, "unraveled-warden", "unraveled-warden");
    private static final PlayerAppearance STITCHER =
        new PlayerAppearance(UNRAVELED, 1, "unraveled-stitcher", "unraveled-medic");
    private static final PlayerAppearance CONFESSOR =
        new PlayerAppearance(PENITENT, 3, "penitent-confessor", "penitent-confessor");

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void await(BooleanSupplier observed, String detail, NetLink... clients)
            throws InterruptedException {
        long until = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < until) {
            for (var client : clients) {
                check(client.connected(), "Client disconnected during " + detail);
                // The actual game drains these events every frame.
                client.npcs.clear();
            }
            if (observed.getAsBoolean()) return;
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static void reject(Runnable mismatch) {
        try {
            mismatch.run();
            throw new AssertionError("Accepted noncanonical player appearance");
        } catch (IllegalArgumentException expected) {
            // A mismatched role, faction or appearance is an invalid wire record.
        }
    }

    private static void verifyCatalog() {
        var models = new GameplayMeshes().meshes();
        var actorMeshes = List.of(WARDEN.meshId(), STITCHER.meshId(), CONFESSOR.meshId());
        check(actorMeshes.equals(List.of("hero-warden", "hero-medic", "hero-occultist"))
            && actorMeshes.stream().allMatch(id -> models.containsKey(id) && models.get(id).triangleCount() > 0)
            && actorMeshes.stream().map(id -> models.get(id).triangles()).distinct().count() == 3,
            "Playable roles must resolve to three distinct installed models");
        check(PlayerAppearance.resolve(UNRAVELED, 1).equals(STITCHER)
            && PlayerAppearance.read("THE_PENITENT", 3, "penitent-confessor", "penitent-confessor").equals(CONFESSOR),
            "Canonical role expectations differ from the installed roster");
        reject(() -> PlayerAppearance.read("THE_UNRAVELED", 1, "unraveled-warden", "unraveled-medic"));
        reject(() -> PlayerAppearance.read("THE_UNRAVELED", 1, "unraveled-stitcher", "unraveled-warden"));
        reject(() -> PlayerAppearance.read("THE_PENITENT", 3, "penitent-confessor", "hero-occultist"));
        reject(() -> PlayerAppearance.read("THE_UNKNOWN", 1, "unraveled-stitcher", "unraveled-medic"));
        reject(() -> PlayerAppearance.read("THE_UNRAVELED", 4, "unraveled-stitcher", "unraveled-medic"));
        reject(() -> PlayerAppearance.read("THE_PENITENT", 3, "", "penitent-confessor"));
        var begotten = PlayerAppearance.resolve(CharacterRoster.Faction.THE_BEGOTTEN, 0);
        check(begotten.roleId().equals("-") && begotten.appearanceId().equals("begotten-harrower"),
            "A fallback visual must not advertise an admitted Begotten role");
        var selected = PlayerAppearance.resolve(CharacterRoster.Faction.THE_BEGOTTEN, 0, FactionClasses.HARROWER_ID);
        check(selected.roleId().equals(FactionClasses.HARROWER_ID)
            && selected.appearanceId().equals(begotten.appearanceId()),
            "Typed admission should preserve the selected appearance");
        reject(() -> PlayerAppearance.read(selected.factionId(), 0, selected.roleId(), selected.appearanceId()));
        check(PlayerAppearance.read(selected.factionId(), 0, selected.roleId(), selected.appearanceId(), true)
                .equals(selected), "Negotiated player appearance lost the typed role");
    }

    private static void ready(LanServer host, NetLink client) throws InterruptedException {
        await(() -> client.actorMotion() && client.actorStyle() && client.cityFloors() && client.self() != null && client.accountKey() != null,
            "authenticated actor motion, style and floor negotiation", client);
        client.sceneReady();
        await(() -> host.match.player(client.id).ready, "scene ready", client);
    }

    private static void choose(LanServer host, NetLink client, PlayerAppearance style, NetLink... clients)
            throws InterruptedException {
        client.selectFaction(style.faction());
        await(() -> style.factionId().equals(client.faction()), "host faction assignment", clients);
        client.choose(style.classId());
        await(() -> host.match.player(client.id).classId == style.classId(), "host class assignment", clients);
    }

    private static boolean observes(NetLink observer, NetLink actor, PlayerAppearance appearance) {
        var remote = observer.others.get(actor.id);
        var self = actor.self();
        return remote != null && self != null && appearance.equals(remote.appearance())
            && appearance.meshId().equals(remote.appearance().meshId())
            && remote.classId == appearance.classId() && remote.walkingPose().equals(self.walkingPose())
            && remote.angle == self.angle();
    }

    private static PlayerMotion observedMotion(NetLink observer, NetLink witness, NetLink actor,
            PlayerMotion.Clip clip) {
        var first = observer.others.get(actor.id);
        var second = witness.others.get(actor.id);
        if (first == null || second == null || first.motion() == null || !first.motion().equals(second.motion())
                || first.motion().clip() != clip || !first.walkingPose().equals(second.walkingPose())) return null;
        return first.motion();
    }

    private static void walkStair(LanServer host, NetLink actor, NetLink observer, NetLink witness)
            throws InterruptedException {
        var stair = host.match.world.cityTraversal.stairs().stream()
            .filter(s -> s.lowerLevel() == 0 && s.plot().x() == 6 && s.plot().y() == 18).findFirst().orElseThrow();
        double bottom = -.375, landing = stair.run() + .375;
        // Stage the first position at the foot. Every subsequent pose is resolved by normal host movement.
        synchronized (host.match) {
            var player = host.match.player(actor.id);
            player.x = stair.worldX(bottom, 0);
            player.y = stair.worldY(bottom, 0);
            player.resetWalkingPose();
        }
        int steps = (int)Math.ceil((landing - bottom) / .125);
        for (int i = 1; i <= steps; i++) {
            double along = bottom + (landing - bottom) * i / steps;
            double x = stair.worldX(along, 0), z = stair.worldY(along, 0);
            Thread.sleep(15);
            actor.state(x, z, stair.heading(), 0);
            await(() -> actor.self() != null && actor.self().x() == x && actor.self().y() == z,
                "host stair movement", actor, observer, witness);
            if (i == steps / 2) {
                check(actor.self().stair() == stair.id() && actor.self().elevation() > 0
                    && actor.self().elevation() < 3, "Host never put the styled actor on the stair");
                var wanted = PlayerMotion.walk((along - bottom) % PlayerMotion.WALK_METRES);
                await(() -> {
                    var seen = observedMotion(observer, witness, actor, PlayerMotion.Clip.WALK);
                    return observes(observer, actor, STITCHER) && observes(witness, actor, STITCHER)
                        && seen != null && Math.abs(seen.sample() - wanted.sample()) <= 1;
                }, "identical walk phase from approved stair distance", actor, observer, witness);
            }
        }
        check(actor.self().level() == 1 && actor.self().elevation() == 3 && actor.self().stair() == -1,
            "Styled actor did not reach the upper floor");
        await(() -> observes(observer, actor, STITCHER) && observes(witness, actor, STITCHER)
                && observedMotion(observer, witness, actor, PlayerMotion.Clip.IDLE) != null,
            "identical landing pose and host idle transition", actor, observer, witness);
        var standing = actor.self();
        var baseline = observer.others.get(actor.id).motion();
        check(baseline != null, "Both clients lost the landing's idle motion");
        for (int i = 0; i < 4; i++) {
            actor.state(standing.x() + 20, standing.y(), standing.angle(), 2);
            actor.state(standing.x(), standing.y(), standing.angle(), 0);
            Thread.sleep(50);
        }
        await(() -> {
            var idle = observedMotion(observer, witness, actor, PlayerMotion.Clip.IDLE);
            return idle != null && !idle.equals(baseline) && actor.self().walkingPose().equals(standing.walkingPose());
        }, "blocked and zero-distance moves leave the actor idle without stopping the clip", actor, observer, witness);
    }

    private static String packet(BufferedReader reader, Predicate<String> isExpected, NetLink... clients)
            throws IOException {
        long until = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < until) {
            for (var client : clients) client.npcs.clear();
            String line = Lines.read(reader, 16384);
            if (line == null) throw new IOException("Legacy client disconnected before its expected packet");
            if (isExpected.test(line)) return line;
            check(!line.equals("ACTOR_STYLE|1"), "Legacy peer received an unsolicited actor-style acknowledgement");
        }
        throw new IOException("Legacy client did not receive the expected packet");
    }

    private static void verifyLegacy(LanServer host, Hbnet.Client credentials, NetLink actor,
            NetLink observer, NetLink witness) throws Exception {
        try (var socket = credentials.connect("127.0.0.1", host.port());
             var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
             var writer = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            socket.setSoTimeout(8000);
            var welcome = packet(reader, line -> line.startsWith("WELCOME|"), actor, observer, witness).split("\\|", -1);
            int legacy = Integer.parseInt(welcome[1]);
            String observed = "PEER|" + actor.id + "|";
            var old = packet(reader, line -> line.startsWith(observed), actor, observer, witness).split("\\|", -1);
            check(old.length == 8 && old[7].equals("1") && old[6].equals("0.0"),
                "Original legacy peer shape or upper-floor visibility changed");
            writer.println("CITY_FLOORS|1");
            packet(reader, line -> line.equals("CITY_FLOORS|1"), actor, observer, witness);
            var floors = packet(reader, line -> line.startsWith(observed), actor, observer, witness).split("\\|", -1);
            check(floors.length == 11 && floors[8].equals("3.0") && floors[9].equals("1") && floors[10].equals("-1"),
                "The legacy floor-aware packet has lost its original shape or floor");

            writer.println("FACTION_JOIN|THE_UNRAVELED");
            await(() -> host.match.factions.faction(host.match.player(legacy).accountKey) == UNRAVELED,
                "legacy account faction assignment", actor, observer, witness);
            var own = host.match.player(legacy);
            var pose = own.walkingPose();
            writer.println("CHOOSE|3");
            writer.println("ACTOR_STYLE|1|THE_PENITENT|penitent-confessor|penitent-confessor");
            writer.println("ACTOR_STYLE|2");
            writer.println("ACTOR_MOTION|1");
            writer.println("ACTOR_MOTION|1|WALK|255");
            writer.println("PEER|" + legacy + "|50|50|1|100|1|3|0|0|-1|THE_PENITENT|penitent-confessor|penitent-confessor");
            writer.println("PING|771");
            packet(reader, line -> line.equals("PONG|771"), actor, observer, witness);
            check(own.classId == 0 && own.walkingPose().equals(pose)
                && host.match.factions.faction(own.accountKey) == UNRAVELED,
                "Invalid actor proposals changed the authoritative role, pose or faction");
            await(() -> {
                var seen = observer.others.get(legacy);
                return seen != null && WARDEN.equals(seen.appearance()) && seen.walkingPose().equals(pose);
            }, "modern observer kept the legacy actor's host-selected appearance", actor, observer, witness);
            var after = packet(reader, line -> line.startsWith(observed), actor, observer, witness).split("\\|", -1);
            check(after.length == 11, "Invalid request changed the legacy peer's negotiation");

            writer.println("ACTOR_STYLE|1");
            packet(reader, line -> line.equals("ACTOR_STYLE|1"), actor, observer, witness);
            var styled = packet(reader, line -> line.startsWith(observed), actor, observer, witness).split("\\|", -1);
            check(styled.length == 14 && styled[8].equals("3.0") && styled[9].equals("1") && styled[10].equals("-1")
                && PlayerAppearance.read(styled[11], Integer.parseInt(styled[7]), styled[12], styled[13]).equals(STITCHER),
                "Negotiated 14-field peer packet lost the floor or canonical appearance");
            writer.println("ACTOR_MOTION|1");
            packet(reader, line -> line.equals("ACTOR_MOTION|1"), actor, observer, witness);
            var animated = packet(reader, line -> line.startsWith(observed)
                && line.split("\\|", -1).length == 16, actor, observer, witness).split("\\|", -1);
            var motion = new PlayerMotion(PlayerMotion.Clip.valueOf(animated[14]), Integer.parseInt(animated[15]));
            check(motion.clip() == PlayerMotion.Clip.IDLE
                && PlayerAppearance.read(animated[11], Integer.parseInt(animated[7]), animated[12], animated[13]).equals(STITCHER),
                "Negotiated 16-field packet lost the authoritative idle and appearance");

            writer.println("ACTOR_EQUIPMENT|1");
            writer.println("PING|772");
            packet(reader,line->{
                check(!line.equals("ACTOR_EQUIPMENT|1"),"Equipment was accepted before role negotiation");
                return line.equals("PONG|772");
            },actor,observer,witness);
            writer.println("ACTOR_ROLE|1");
            packet(reader,line->line.equals("ACTOR_ROLE|1"),actor,observer,witness);
            writer.println("ACTOR_EQUIPMENT|1");
            packet(reader,line->line.equals("ACTOR_EQUIPMENT|1"),actor,observer,witness);
            var equipped=packet(reader,line->line.startsWith(observed)&&line.split("\\|",-1).length==17,
                actor,observer,witness).split("\\|",-1);
            check(equipped[16].equals("0")&&equipped[8].equals("3.0")&&
                PlayerAppearance.read(equipped[11],Integer.parseInt(equipped[7]),equipped[12],equipped[13]).equals(STITCHER),
                "Negotiated equipment frame lost the host's starter weapon, floor or appearance");
        }
    }

    private static void exercise(WorldCreationConfig config, Hbnet.Server transport, List<Hbnet.Client> credentials)
            throws Exception {
        String owner;
        try (var host = new LanServer(0, SEED, config.directory(), false, HostAiSettings.defaults(), transport);
             var actor = new NetLink("127.0.0.1", host.port(), credentials.get(0));
             var observer = new NetLink("127.0.0.1", host.port(), credentials.get(1));
             var witness = new NetLink("127.0.0.1", host.port(), credentials.get(2))) {
            ready(host, actor);
            ready(host, observer);
            ready(host, witness);
            owner = actor.accountKey();
            check(List.of(actor.accountKey(), observer.accountKey(), witness.accountKey()).stream().distinct().count() == 3,
                "Styled observers did not authenticate independently");
            choose(host, actor, WARDEN, actor, observer, witness);
            choose(host, observer, CONFESSOR, actor, observer, witness);
            await(() -> observes(observer, actor, WARDEN) && observes(witness, actor, WARDEN)
                && observes(actor, observer, CONFESSOR) && observes(witness, observer, CONFESSOR),
                "exact initial roles and distinct faction appearances", actor, observer, witness);
            await(()->{
                var seen=observer.others.get(actor.id);
                var corroborated=witness.others.get(actor.id);
                return seen!=null&&corroborated!=null&&seen.heldWeapon==0&&corroborated.heldWeapon==0;
            },"host-declared starter weapon on both observers",actor,observer,witness);
            actor.choose(STITCHER.classId());
            await(() -> observes(observer, actor, STITCHER) && observes(witness, actor, STITCHER),
                "new class and its appearance on both observers", actor, observer, witness);
            walkStair(host, actor, observer, witness);
            verifyLegacy(host, credentials.get(3), actor, observer, witness);
            int priorSeat = actor.id;
            actor.close();
            await(() -> host.match.player(priorSeat) == null && !observer.others.containsKey(priorSeat),
                "disconnect removed the old styled player", observer, witness);
            try (var reopened = new NetLink("127.0.0.1", host.port(), credentials.get(0))) {
                ready(host, reopened);
                await(() -> owner.equals(reopened.accountKey()) && UNRAVELED.name().equals(reopened.faction())
                    && observes(observer, reopened, STITCHER) && observes(witness, reopened, STITCHER),
                    "same account rejoined with its saved appearance and role", reopened, observer, witness);
                check(reopened.id != priorSeat && reopened.self().level() == 0,
                    "Reconnect reused a network seat or failed safe ground return");
                host.saveNow();
            }
        }
        try (var host = new LanServer(0, SEED, config.directory(), false, HostAiSettings.defaults(), transport);
             var actor = new NetLink("127.0.0.1", host.port(), credentials.get(0));
             var observer = new NetLink("127.0.0.1", host.port(), credentials.get(1))) {
            ready(host, actor);
            ready(host, observer);
            await(() -> owner.equals(actor.accountKey()) && UNRAVELED.name().equals(actor.faction())
                && PENITENT.name().equals(observer.faction()) && observes(observer, actor, STITCHER)
                && observes(actor, observer, CONFESSOR), "both persisted roles after a cold host restart", actor, observer);
        }
    }

    private static void clean(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        verifyCatalog();
        var config = new WorldCreationConfig("Actor LAN " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 4, 0, CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-actor-keys-");
        try {
            var transport = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var credentials = new java.util.ArrayList<Hbnet.Client>();
            try {
                for (int i = 0; i < 4; i++)
                    credentials.add(new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), key));
                config.saveNew();
                try {
                    exercise(config, transport, credentials);
                } finally {
                    clean(config.directory());
                }
            } finally {
                Arrays.fill(key, '\0');
                credentials.forEach(Hbnet.Client::clear);
            }
        } finally {
            clean(network);
        }
        System.out.println("PASS PLAYER_APPEARANCE_LAN distinct installed meshes, same styled stair pose and motion, 8/11/14/16/17 peer packets, canonical validation, reconnect and restart");
    }
}
