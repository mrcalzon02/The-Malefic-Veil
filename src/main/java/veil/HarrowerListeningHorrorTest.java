package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.awt.event.KeyEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import javax.swing.SwingUtilities;

/** Host ability timing, authenticated wire isolation, and the installed input/HUD when requested. */
public final class HarrowerListeningHorrorTest {
    private static final long SEED = 20261020L;
    private static final String HARROWER = FactionClasses.HARROWER_ID;
    private static final CharacterRoster.Faction BEGOTTEN = CharacterRoster.Faction.THE_BEGOTTEN;
    private static final CharacterRoster.Faction UNRAVELED = CharacterRoster.Faction.THE_UNRAVELED;
    private static final int EAST = 1 << FearScent.E.ordinal();
    private record Point(double x, double z) {}

    private static void authority() throws ReflectiveOperationException {
        var host = new ArenaSystems(new World(SEED, CityLayout.Version.FRONTAGE), false);
        var source = player(host, 1, BEGOTTEN);
        var hollow = player(host, 2, UNRAVELED);
        var ally = player(host, 3, BEGOTTEN);
        var lane = openLane(host);
        stage(source, lane);
        stage(ally, new Point(lane.x() + 3, lane.z()));
        stage(hollow, new Point(lane.x() + 9.125, lane.z()));
        check(host.beginListeningHorror(source.id, 1).status() == ListeningHorror.Status.ROLE_REQUIRED,
            "Unselected Begotten fallback activated Listening Horror");
        check(host.chooseRole(source.id, HARROWER), "Harrower selection failed");
        source.ready = false;
        check(host.beginListeningHorror(source.id, 1).status() == ListeningHorror.Status.NOT_READY,
            "A loading role activated Listening Horror");
        source.ready = true;
        host.choose(hollow.id, 2);
        check(host.ability(hollow.id), "Could not enter Hollow concealment");
        var activation = host.beginListeningHorror(source.id, 1);
        check(activation.equals(new ListeningHorror.Result(ListeningHorror.Status.OK, 5000, 26000))
            && source.protectedUntil > host.time(), "Listening Horror changed protection before its reply was queued");
        tick(host, 1000);
        host.armListeningHorror(source.id, 2);
        check(host.pollListeningHorror(source.id) == null, "An unacknowledged cast or wrong sequence released a pulse");
        host.armListeningHorror(source.id, 1);
        check(source.protectedUntil == 0 && host.listeningHorrorCooldownMs(source.id) == 26000,
            "Queued activation did not begin the full cooldown and end grace");
        check(!host.move(hollow.id, lane.x() - 12, lane.z(), 0, 0), "Teleport fixture unexpectedly moved");
        pulse(host, source.id, 0);
        tick(host, 1499);
        check(host.pollListeningHorror(source.id) == null, "Pulse triggered before 1.5 s");
        walk(host, hollow, lane.x() + 9, lane.z());
        tick(host, 1);
        check(hollow.visibility < .1, "Fixture Hollow was visible instead of concealed");
        pulse(host, source.id, EAST);
        tick(host, 1499);
        stage(hollow, new Point(lane.x() + 9.126, lane.z()));
        walk(host, hollow, lane.x() + 9.001, lane.z());
        walk(host, ally, lane.x() + 3.125, lane.z());
        tick(host, 1);
        pulse(host, source.id, 0);
        tick(host, 1499);
        stage(hollow, new Point(lane.x() + 7, lane.z()));
        walk(host, hollow, lane.x() + 7.125, lane.z());
        host.world.devices.add(new World.Device(lane.x() + 4, lane.z(), ArenaSystems.BARRICADE));
        tick(host, 1);
        pulse(host, source.id, 0);
        tick(host, 500);
        check(host.pollListeningHorror(source.id) == null &&
            host.beginListeningHorror(source.id, 2).status() == ListeningHorror.Status.COOLDOWN,
            "The expired window pulsed or cooldown was bypassed");
        tick(host, 21000);
        check(host.listeningHorrorCooldownMs(source.id) == 0, "Cooldown did not end at 26 s");
        var casts = ArenaSystems.class.getDeclaredField("listeningCasts");
        casts.setAccessible(true);
        check(((java.util.Map<?, ?>) casts.get(host)).isEmpty(), "Expired account cast was retained");
        var stair = host.world.cityTraversal.stairs().stream().filter(s -> s.lowerLevel() == 0
            && s.plot().x() == 6 && s.plot().y() == 18).findFirst().orElseThrow();
        double start = -.375, end = stair.run() + .4;
        stage(hollow, new Point(stair.worldX(start, 0), stair.worldY(start, 0)));
        for (double at = start + .125; at < end; at += .125)
            walk(host, hollow, stair.worldX(at, 0), stair.worldY(at, 0));
        walk(host, hollow, stair.worldX(end, 0), stair.worldY(end, 0));
        stage(source, new Point(hollow.x + .5, hollow.y));
        check(hollow.walkingPose().level() == 1 && source.onGround(), "The test did not separate the floors");
        check(host.beginListeningHorror(source.id, 3).status() == ListeningHorror.Status.OK,
            "Could not start a new window after cooldown");
        host.armListeningHorror(source.id, 3);
        pulse(host, source.id, 0);
        source.dead = true;
        tick(host, 1500);
        check(host.pollListeningHorror(source.id) == null, "A dead Harrower received a pulse");
        System.out.println("PASS LISTENING_HORROR_AUTHORITY 5s/1.5s/26s, 9m, Hollow motion, ally, cover, floor, death");
    }

    private static ArenaSystems.Player player(ArenaSystems host, int id, CharacterRoster.Faction faction) {
        var player = host.join(id);
        check(host.assignAccount(id, "acct_" + Integer.toString(id).repeat(64)) && host.enrollFaction(id, faction)
            && host.beginLoading(id) && host.sceneReady(id), "Cannot initialize deterministic player");
        return player;
    }

    private static Point openLane(ArenaSystems host) {
        for (int z = 2; z < World.SIZE - 3; z++) for (int x = 2; x < World.SIZE - 11; x++) {
            double a = x + .5, b = z + .5;
            if (host.world.canWalk(a,b) && host.world.canWalk(a+3.125,b) && host.world.canWalk(a+7.125,b)
                && host.world.canWalk(a+9.126,b) && host.clearOnLevel(0,a,b,a+9.2,b)
                && host.vehicles.states().stream().noneMatch(car -> car.hp() > 0 && car.x() > a - 1
                    && car.x() < a + 10 && Math.abs(car.y() - b) < 1)) return new Point(a,b);
        }
        throw new AssertionError("No validated seeded listening lane");
    }

    private static void tick(ArenaSystems host, int ms) {
        while (ms > 0) {
            int step = Math.min(ms, 1000);
            host.advance(step);
            ms -= step;
        }
    }

    private static void stage(ArenaSystems.Player p, Point point) {
        p.x = point.x();
        p.y = point.z();
        p.angle = 0;
        p.resetWalkingPose();
    }

    private static void walk(ArenaSystems host, ArenaSystems.Player actor, double x, double z) {
        check(host.move(actor.id, x,z, 0,1), "Host did not accept the actual footprint");
    }

    private static void pulse(ArenaSystems host, int id, int expected) {
        var pulse = host.pollListeningHorror(id);
        check(pulse != null && pulse.directions() == expected && host.pollListeningHorror(id) == null,
            "Wrong or repeated pulse. Expected " + expected + " received " + pulse);
    }

    private static void network(Hbnet.Server transport, char[] secret, boolean desktop) throws Exception {
        var actorKey = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
        var oldKey = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
        var targetKey = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
        var heartbeats = Executors.newSingleThreadScheduledExecutor();
        try (var host = new LanServer(0, SEED, null, false, HostAiSettings.defaults(), transport);
             var actor = new NetLink("127.0.0.1", host.port(), actorKey);
             var target = new NetLink("127.0.0.1", host.port(), targetKey);
             var old = oldKey.connect("127.0.0.1", host.port());
             var reader = new BufferedReader(new InputStreamReader(old.getInputStream(), StandardCharsets.US_ASCII));
             var writer = new PrintWriter(old.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            old.setSoTimeout(6000);
            heartbeats.scheduleAtFixedRate(() -> { actor.ping(); target.ping(); writer.println("PING|1"); },
                0, 1, TimeUnit.SECONDS);
            String other = "PEER|" + actor.id + "|";
            int oldId = Integer.parseInt(line(reader, raw -> raw.startsWith("WELCOME|"), false).split("\\|")[1]);
            check(line(reader, raw -> raw.startsWith(other), false).split("\\|").length == 8,
                "Unnegotiated peer framing changed");
            for (String request : new String[]{"CITY_FLOORS|1", "ACTOR_STYLE|1", "ACTOR_MOTION|1", "ACTOR_ROLE|1",
                    "FACTION_JOIN|" + BEGOTTEN.name(), "ROLE_SELECT|" + HARROWER, "SCENE_READY"}) writer.println(request);
            line(reader, raw -> raw.equals("SCENE_READY_RESULT|OK"), false);
            line(reader, raw -> raw.startsWith(other) && raw.split("\\|").length == 16, false);
            await(() -> actor.self() != null && actor.listeningHorrorSupported(), "typed cap");
            actor.selectFaction(BEGOTTEN);
            await(() -> actor.faction().equals(BEGOTTEN.name()), "faction");
            actor.sceneReady();
            actor.selectRole(HARROWER);
            await(() -> HARROWER.equals(actor.selectedRoleId()), "Harrower selection");
            target.selectFaction(UNRAVELED);
            await(() -> target.faction().equals(UNRAVELED.name()), "hostile faction");
            target.choose(2);
            target.sceneReady();
            await(() -> host.match.player(target.id).ready, "hostile readiness");
            Point lane;
            synchronized (host.match) {
                host.match.world.npcs.clear();
                lane = openLane(host.match);
                stage(host.match.player(actor.id), lane);
                stage(host.match.player(oldId), lane);
                stage(host.match.player(target.id), new Point(lane.x()+7, lane.z()));
            }
            var walking = new AtomicBoolean(true);
            heartbeats.scheduleAtFixedRate(() -> {
                if (walking.get() && target.self() != null) {
                    double x = lane.x() + (target.self().x() > lane.x() + 7.05 ? 7 : 7.125);
                    target.state(x, lane.z(), 0, 1);
                }
            }, 0, 100, TimeUnit.MILLISECONDS);
            await(() -> target.self().x() == lane.x()+7.125, "accepted hostile movement");
            check(actor.listenHorror() == 1, "Client did not send the ability request");
            await(() -> actor.listeningHorrorActiveMs() > 0, "activation receipt");
            await(() -> actor.listeningHorrorDirections() == EAST, "direction of actual host-acknowledged movement");
            long after = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1700);
            line(reader, raw -> System.nanoTime() >= after, false);

            writer.println("LISTEN_HORROR_CAP|1");
            line(reader, raw -> raw.equals("LISTEN_HORROR_CAP|1"), true);
            writer.println("LISTEN_HORROR|19");
            check(line(reader, raw -> {
                check(!raw.startsWith("LISTEN_HORROR_PULSE|"), "A pulse was queued before the activation result");
                return raw.startsWith("LISTEN_HORROR_RESULT|");
            }, true)
                .equals("LISTEN_HORROR_RESULT|19|OK|5000|26000"), "Raw activation framing changed");
            long received = -1;
            for (int i = 0; i < 4; i++) {
                check(line(reader, raw -> raw.startsWith("LISTEN_HORROR_PULSE|"), true)
                    .equals("LISTEN_HORROR_PULSE|19|" + (i == 0 ? EAST : 0)),
                    "Pulse did not isolate the live footsteps or leaked data after the target stopped");
                walking.set(false);
                long now = System.nanoTime();
                if (received >= 0) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(now - received);
                    check(elapsed >= 1400 && elapsed <= 1650, "Wire pulse interval was " + elapsed + " ms");
                }
                received = now;
            }
            long ended = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1650);
            line(reader, raw -> {
                check(!raw.startsWith("LISTEN_HORROR_PULSE|"), "A fifth pulse escaped the active window");
                return System.nanoTime() >= ended;
            }, true);
            check(actor.listeningHorrorCooldownMs() > 0 && actor.listeningHorrorActiveMs() == 0,
                "Client active/cooldown state did not expire independently");
            actor.close();
            await(() -> host.match.player(actor.id) == null, "prior seat removal");
            try (var rejoined = new NetLink("127.0.0.1", host.port(), actorKey)) {
                await(() -> HARROWER.equals(rejoined.selectedRoleId()) && rejoined.listeningHorrorCooldownMs() > 0,
                    "same-host cooldown after reconnect");
                check(rejoined.listeningHorrorActiveMs() == 0 && rejoined.listeningHorrorDirections() == 0,
                    "Reconnected seat inherited a live pulse");
            }
            System.out.println("PASS LISTENING_HORROR_LAN four direction masks, 1.5s pacing, old 8/16-field peers");
            if (desktop) desktop(host, transport, secret, lane, walking);
        } finally {
            heartbeats.shutdownNow();
            actorKey.clear();
            oldKey.clear();
            targetKey.clear();
        }
    }

    private static void desktop(LanServer host, Hbnet.Server transport, char[] secret, Point lane, AtomicBoolean walking)
            throws Exception {
        var key = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
        var held = new AtomicReference<MaleficVeil>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                try {
                    held.set(MaleficVeil.createGpuSession(new MaleficVeil.GpuLaunch(null, "127.0.0.1", host.port(),
                        BEGOTTEN, FactionClasses.get(HARROWER), key)));
                } catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            var game = held.get();
            game.gpuSceneReady();
            await(() -> game.gpuFrame().secondaryAbility().equals("CTRL+F LISTENING HORROR  READY"), "HUD ready");
            var desktopActor = host.match.roster().stream().filter(p -> HARROWER.equals(host.match.selectedRoleId(p.id)))
                .max(Comparator.comparingInt(p -> p.id)).orElseThrow();
            await(() -> desktopActor.ready, "shipped renderer scene readiness");
            synchronized (host.match) {
                stage(desktopActor, lane);
            }
            await(() -> Math.hypot(game.gpuFrame().x() - lane.x(), game.gpuFrame().z() - lane.z()) < .01,
                "desktop authoritative pose");
            walking.set(true);
            game.gpuKey(KeyEvent.VK_CONTROL, true);
            game.gpuKey(KeyEvent.VK_F, true);
            game.gpuKey(KeyEvent.VK_F, false);
            game.gpuKey(KeyEvent.VK_CONTROL, false);
            await(() -> game.gpuFrame().secondaryAbility().startsWith("LISTENING HORROR  "), "Ctrl+F activation");
            await(() -> !game.gpuFrame().movementCue().isEmpty(), "live movement cue");
            var frame = game.gpuFrame();
            check(frame.movementCue().equals("MOVEMENT  " + FearScent.E.relativeLabel(frame.yaw())),
                "Desktop cue did not resolve the host's east sector: " + frame.movementCue());
            check(game.gpuFrame().primaryAbility().equals("F  SKITTER  READY"), "Secondary input activated Skitter");
            System.out.println("PASS LISTENING_HORROR_INPUT " + game.gpuFrame().secondaryAbility()
                + " / " + game.gpuFrame().movementCue());
        } finally {
            if (held.get() != null) held.get().gpuShutdown();
            key.clear();
        }
    }

    private static String line(BufferedReader reader, Predicate<String> wanted, boolean allowListening) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < deadline) {
            String value = Lines.read(reader, 16384);
            check(value != null && (allowListening || !value.startsWith("LISTEN_HORROR")),
                "Legacy socket closed or received an unnegotiated listening frame");
            if (wanted.test(value)) return value;
        }
        throw new AssertionError("Timed out waiting for wire frame");
    }

    private static void await(BooleanSupplier condition, String step) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + step);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    public static void main(String[] args) throws Exception {
        authority();
        var network = Files.createTempDirectory("veil-listening-horror-");
        try {
            var transport = Setup.initialize(network, null);
            char[] secret = Files.readString(network.resolve("room.secret")).toCharArray();
            try { network(transport, secret, Arrays.asList(args).contains("--desktop")); }
            finally { Arrays.fill(secret, '\0'); }
        } finally {
            try (var paths = Files.walk(network)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
