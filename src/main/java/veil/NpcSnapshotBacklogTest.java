package veil;

import java.util.List;

/** Stable NPC pose replacement must survive the delay before the live renderer starts draining. */
public final class NpcSnapshotBacklogTest {
    public static void main(String[] args) throws Exception {
        verifyReplacementAndWire();
        verifyJoinBacklog();
        System.out.println("PASS NPC_SNAPSHOT_BACKLOG bounded slot replacement, legacy wire, atomic drain, delayed join");
    }

    private static void verifyReplacementAndWire() {
        var pending = new NetLink.NpcSnapshots();
        var legacy = NetLink.decodeNpc("NPC|5|11.0|12.0|80".split("\\|"));
        var update = NetLink.decodeNpc(("NPC|5|13.0|14.0|72|" + LostBoneShiv.WINDUP + "|2").split("\\|"));
        var other = NetLink.decodeNpc("NPC|6|3.0|4.0|75".split("\\|"));
        check(legacy != null && legacy.attackPhase() == 0 && legacy.attackTargetId() == -1,
            "Legacy NPC pose failed to decode");
        check(update != null && update.attackPhase() == LostBoneShiv.WINDUP && update.attackTargetId() == 2,
            "Current NPC attack phase failed to decode");
        for (int i = 0; i < 4096; i++) pending.add(legacy);
        pending.add(other);
        pending.add(update);
        pending.add(new NetLink.NpcEvent(-1, 0, 0, 0, 0, -1));
        pending.add(new NetLink.NpcEvent(2048, 0, 0, 0, 0, -1));
        check(pending.size() == 2, "Repeated or out-of-bounds NPC slots expanded the backlog");
        var snapshot = pending.drain();
        pending.add(legacy);
        check(snapshot.equals(List.of(update, other)) && pending.drain().equals(List.of(legacy))
            && pending.drain().isEmpty(), "Batch drain lost a current pose, retained a stale pose or mixed the next frame");
    }

    private static void verifyJoinBacklog() throws Exception {
        try (var host = new LanServer(0, 20261020L);
             var client = new NetLink("127.0.0.1", host.port())) {
            long leaveLoadingAt = host.match.time() + 5500;
            long deadline = System.nanoTime() + 10_000_000_000L;
            // The LEGACY City A host emits 45 NPC snapshots per 100 ms. This crosses
            // the previous 2,048-frame cap while leaving every real actor frame intact.
            while (host.match.time() < leaveLoadingAt) {
                check(client.connected(), "Client disconnected before consuming its first game frame");
                check(System.nanoTime() < deadline, "Host did not reach the delayed-load checkpoint");
                Thread.sleep(20);
            }
            var batch = client.npcs.drain();
            check(client.connected() && client.self() != null && batch.size() == host.match.world.npcs.size()
                && batch.stream().map(NetLink.NpcEvent::index).distinct().count() == batch.size(),
                "Delayed client did not retain one pose per NPC while continuing to receive host state");
            client.sceneReady();
            deadline = System.nanoTime() + 5_000_000_000L;
            while (client.connected() && (!host.match.player(client.id).ready || client.npcs.size() == 0)
                && System.nanoTime() < deadline) Thread.sleep(20);
            check(client.connected() && host.match.player(client.id).ready && !client.npcs.drain().isEmpty(),
                "The client could not enter normal play or receive a later frame after draining");
        }
    }

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }
}
