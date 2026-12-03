package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.function.BooleanSupplier;

/** Legacy classes may grant their powers only to a matching faction or an unaffiliated actor. */
public final class LegacyAbilityFactionLanTest {
    private static final long SEED = 42;
    private static final CharacterRoster.Faction UNRAVELED = CharacterRoster.Faction.THE_UNRAVELED;
    private static final CharacterRoster.Faction PENITENT = CharacterRoster.Faction.THE_PENITENT;
    private static final CharacterRoster.Faction BEGOTTEN = CharacterRoster.Faction.THE_BEGOTTEN;

    private record AbilityState(int role, int cash, int scrap, long lastAbility, long grace) {
        static AbilityState read(ArenaSystems host, int id) {
            synchronized (host) {
                var actor = host.player(id);
                return new AbilityState(actor.classId, actor.cash, actor.scrap, actor.abilityAt, actor.protectedUntil);
            }
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void await(BooleanSupplier condition, String detail, NetLink... clients)
            throws InterruptedException {
        long until = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < until) {
            for (var client : clients) {
                check(client.connected(), "Client disconnected before " + detail);
                client.npcs.clear();
            }
            if (condition.getAsBoolean()) return;
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static void verifyVisibilityAndLegacyCompatibility() {
        var host = new ArenaSystems(SEED);
        var scout = host.join(1);
        check(host.assignAccount(1, "acct_" + "1".repeat(64)), "Cannot assign scout account");
        double visible = scout.visibility;
        host.choose(1, 2);
        check(host.ability(1) && scout.visibility < visible, "Unaffiliated Hollow lost its legacy ability");
        check(host.enrollFaction(1, BEGOTTEN) && scout.classId == 2 && scout.shadeUntil > host.time()
                && scout.visibility == visible,
            "Foreign concealment survived enrollment or the host silently equipped a different role");
        host.refreshVisibility(scout);
        check(scout.visibility == visible, "A subsequent visibility refresh restored foreign concealment");

        var warden = host.join(2);
        check(host.assignAccount(2, "acct_" + "2".repeat(64)) && host.enrollFaction(2, UNRAVELED),
            "Cannot enroll Warden");
        int cash = warden.cash, scrap = warden.scrap;
        host.choose(2, 3);
        check(warden.classId == 0 && host.ability(2) && warden.cash == cash + 35 && warden.scrap == scrap + 1,
            "Wrong-faction selection or existing Warden behavior changed");
    }

    private static void ready(LanServer host, NetLink client, NetLink... peers) throws InterruptedException {
        await(() -> client.accountKey() != null && client.self() != null, "TLS account", peers);
        client.sceneReady();
        await(() -> host.match.player(client.id).ready, "host scene readiness", peers);
    }

    private static void denied(LanServer host, NetLink actor, double angle, NetLink... peers)
            throws InterruptedException {
        var before = AbilityState.read(host.match, actor.id);
        var pose = actor.self();
        check(host.match.world.canWalk(pose.x(), pose.y()) && pose.angle() != angle
            && host.match.time() - before.lastAbility() >= 18_000 && host.match.time() < before.grace(),
            "Denial control requires legal movement, spawn grace, and no cooldown");
        actor.ability();
        // STATE is handled after ABILITY on this socket. The new angle proves the denial was processed.
        actor.state(pose.x(), pose.y(), angle, 0);
        await(() -> actor.self().angle() == angle, "server movement receipt after the denied ability", peers);
        check(before.equals(AbilityState.read(host.match, actor.id)),
            "Denied ability changed resources, the selected role, the cooldown, or spawn grace");
    }

    private static void exercise(Path worlds, Hbnet.Server transport, Hbnet.Client first, Hbnet.Client second)
            throws Exception {
        String account;
        try (var host = new LanServer(0, SEED, worlds, false, HostAiSettings.defaults(), transport);
             var begotten = new NetLink("127.0.0.1", host.port(), first);
             var penitent = new NetLink("127.0.0.1", host.port(), second)) {
            ready(host, begotten, begotten, penitent);
            ready(host, penitent, begotten, penitent);
            account = begotten.accountKey();
            check(!account.equals(penitent.accountKey()), "The TLS clients did not have separate accounts");
            begotten.selectFaction(BEGOTTEN);
            penitent.selectFaction(PENITENT);
            await(() -> BEGOTTEN.name().equals(begotten.faction()) && PENITENT.name().equals(penitent.faction()),
                "faction enrollment", begotten, penitent);
            begotten.choose(3);
            denied(host, begotten, .25, begotten, penitent);
            denied(host, penitent, .5, begotten, penitent);
            check(AbilityState.read(host.match, begotten.id).role() == 0
                && AbilityState.read(host.match, penitent.id).role() == 0, "Enrollment silently chose a role");

            penitent.choose(3);
            synchronized (host.match) {
                host.match.player(penitent.id).sanity = 30;
            }
            penitent.ability();
            await(() -> penitent.self().sanity() == 75, "matching Confessor power through NetLink", begotten, penitent);
            var confessor = AbilityState.read(host.match, penitent.id);
            check(confessor.role() == 3 && confessor.lastAbility() >= 0 && confessor.grace() == 0,
                "Denial consumed the legitimate role's first activation or disabled its normal effects");
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, worlds, false, HostAiSettings.defaults(), transport);
             var reopened = new NetLink("127.0.0.1", host.port(), first)) {
            ready(host, reopened, reopened);
            await(() -> account.equals(reopened.accountKey()) && BEGOTTEN.name().equals(reopened.faction()),
                "saved Begotten account", reopened);
            check(AbilityState.read(host.match, reopened.id).role() == 0, "Old account role was changed during restore");
            denied(host, reopened, .75, reopened);
        }
    }

    public static void main(String[] args) throws Exception {
        verifyVisibilityAndLegacyCompatibility();
        Path root = Files.createTempDirectory("veil-legacy-ability-faction-");
        try {
            Path network = root.resolve("network");
            var transport = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var first = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            var second = new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            try {
                exercise(root.resolve("world"), transport, first, second);
            } finally {
                Arrays.fill(key, '\0');
                first.clear();
                second.clear();
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS LEGACY_ABILITY_FACTION_LAN foreign roles denied through restart, old shade ends on enrollment, matching abilities preserved");
    }
}
