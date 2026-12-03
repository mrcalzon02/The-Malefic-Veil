package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Exercises the shipped Harrower controls and HUD with a live authenticated City A host. */
public final class HarrowerAbilityHudTest {
    private static final long SEED = 20261020L;
    private static final String SKITTER_READY = "F  SKITTER  READY";
    private static final String LISTENING_READY = "CTRL+F LISTENING HORROR  READY";

    public static void main(String[] args) throws Exception {
        var rules = new WorldCreationConfig("Harrower HUD " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 4, 0, CityLayout.Version.FRONTAGE);
        var network = Files.createTempDirectory("veil-harrower-hud-");
        try {
            var transport = Setup.initialize(network, null);
            char[] secret = Files.readString(network.resolve("room.secret")).toCharArray();
            var credentials = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
            Arrays.fill(secret, '\0');
            rules.saveNew();
            try (var host = new LanServer(0, SEED, rules.directory(), false, HostAiSettings.defaults(), transport)) {
                checkHud(host, credentials);
            } finally {
                credentials.clear();
                clean(rules.directory());
            }
        } finally {
            clean(network);
        }
    }

    private static void checkHud(LanServer host, Hbnet.Client credentials) throws Exception {
        var client = new AtomicReference<MaleficVeil>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                try {
                    client.set(MaleficVeil.createGpuSession(new MaleficVeil.GpuLaunch(null, "127.0.0.1", host.port(),
                        CharacterRoster.Faction.THE_BEGOTTEN, FactionClasses.get(FactionClasses.HARROWER_ID), credentials)));
                } catch (IOException failure) { throw new IllegalStateException(failure); }
            });
            MaleficVeil game = client.get();
            game.gpuSceneReady();
            await(() -> game.gpuFrame().primaryAbility().equals(SKITTER_READY)
                    && game.gpuFrame().secondaryAbility().equals(LISTENING_READY), "ground ability readiness");
            var arena = host.match;
            ArenaSystems.Player actor;
            CityTraversal.Stair stairs;
            synchronized (arena) {
                actor = arena.roster().stream().findFirst().orElseThrow();
                stairs = arena.world.cityTraversal.stairs().stream().filter(run -> run.lowerLevel() == 0
                    && run.plot().x() == 6 && run.plot().y() == 18).findFirst().orElseThrow();
                for (var npc : arena.world.npcs) npc.hp = 0;
            }
            await(() -> actor.ready, "renderer scene ready");
            double foot = -.375, middle = stairs.run() * .5;
            synchronized (arena) {
                actor.x = stairs.worldX(foot, 0);
                actor.y = stairs.worldY(foot, 0);
                actor.resetWalkingPose();
                climb(arena, actor, stairs, foot, middle);
                require(actor.walkingPose().stair() >= 0, "Fixture never entered the seeded stair");
            }
            await(() -> game.gpuFrame().footElevation() > .5 && game.gpuFrame().footElevation() < 2.5,
                "live client on stair");
            await(() -> game.gpuFrame().notice().isEmpty(), "entrance notices to clear");
            await(() -> game.gpuFrame().primaryAbility().equals("F  SKITTER  GROUND ONLY")
                && game.gpuFrame().secondaryAbility().equals("CTRL+F LISTENING HORROR  OFF STAIRS"),
                "stair ability availability");
            press(game, true);
            await(() -> game.gpuFrame().notice().equals("LISTENING HORROR  LEAVE THE STAIRS"),
                "visible host Listening Horror denial");
            press(game, false);
            await(() -> game.gpuFrame().notice().equals("SKITTER NOT GROUNDED"), "unchanged host Skitter denial");
            synchronized (arena) {
                climb(arena, actor, stairs, middle, stairs.run() + .4);
                require(actor.walkingPose().level() == 1 && actor.walkingPose().stair() < 0, "Fixture missed upper landing");
            }
            await(() -> game.gpuFrame().footElevation() == 3
                && game.gpuFrame().primaryAbility().equals("F  SKITTER  GROUND ONLY")
                && game.gpuFrame().secondaryAbility().equals(LISTENING_READY), "upper landing availability");
            press(game, true);
            await(() -> game.gpuFrame().secondaryAbility().startsWith("LISTENING HORROR  "),
                "actual Listening Horror use on a supported landing");
            System.out.println("PASS HARROWER_STAIR_HUD ground ready, stair restrictions, visible refusal, upper landing cast");
        } finally {
            if (client.get() != null) {
                client.get().gpuShutdown();
                SwingUtilities.invokeAndWait(() -> {});
            }
        }
    }

    private static void press(MaleficVeil game, boolean listening) {
        if (listening) game.gpuKey(KeyEvent.VK_CONTROL, true);
        game.gpuKey(KeyEvent.VK_F, true);
        game.gpuKey(KeyEvent.VK_F, false);
        if (listening) game.gpuKey(KeyEvent.VK_CONTROL, false);
    }

    private static void climb(ArenaSystems host, ArenaSystems.Player actor, CityTraversal.Stair stairs,
                              double start, double end) {
        int steps = (int)Math.ceil((end - start) / .125);
        for (int i = 1; i <= steps; i++) {
            double at = start + (end - start) * i / steps;
            require(host.move(actor.id, stairs.worldX(at, 0), stairs.worldY(at, 0), stairs.heading(), 0),
                "Authoritative stair step rejected");
        }
    }

    private static void clean(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static void await(BooleanSupplier condition, String phase) throws InterruptedException {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + phase);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
