package veil;

import javax.swing.*;
import java.awt.*;
import java.awt.image.*;
import java.io.File;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import hbnet.Hbnet;
import hbnet.Setup;
import javax.imageio.ImageIO;

/**
 * Headless real Swing renderer smoke test: creates and paints the actual game panel.
 * Writes a screenshot artifact suitable for human build review.
 */
public final class RenderSmokeTest {
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static void waitFor(BooleanSupplier condition, String detail) throws InterruptedException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static void checkRemoteAppearance() throws Exception {
        long seed = 20261020L;
        Path room = Files.createTempDirectory("veil-render-actor-lan-");
        try {
            var hostTransport = Setup.initialize(room, null);
            char[] password = Files.readString(room.resolve("room.secret")).toCharArray();
            var actorTransport = new Hbnet.Client(hostTransport.fingerprint, "malefic-veil",
                Hbnet.Identity.create(), password);
            var firstTransport = new Hbnet.Client(hostTransport.fingerprint, "malefic-veil",
                Hbnet.Identity.create(), password);
            var secondTransport = new Hbnet.Client(hostTransport.fingerprint, "malefic-veil",
                Hbnet.Identity.create(), password);
            try (var host = new LanServer(0, seed, null, false, HostAiSettings.defaults(), hostTransport);
                 var actor = new NetLink("127.0.0.1", host.port(), actorTransport);
                 var firstViewer = new NetLink("127.0.0.1", host.port(), firstTransport);
                 var secondViewer = new NetLink("127.0.0.1", host.port(), secondTransport)) {
                var viewers = List.of(firstViewer, secondViewer);
                var faction = CharacterRoster.Faction.THE_BEGOTTEN;
                actor.selectFaction(faction);
                // The host can record Begotten affiliation while its playable classes are pending.
                var appearance = PlayerAppearance.resolve(faction, 0);
                double heading = .731;
                synchronized (host.match) {
                    host.match.player(actor.id).angle = heading;
                }
                waitFor(() -> actor.accountKey() != null && viewers.stream().allMatch(viewer -> {
                    var peer = viewer.others.get(actor.id);
                    return viewer.accountKey() != null && viewer.authoredWater() != null && peer != null
                        && peer.angle == heading && appearance.equals(peer.appearance());
                }), "the host-owned Begotten appearance and heading on both observers");
                check(List.of(actor.accountKey(), firstViewer.accountKey(), secondViewer.accountKey())
                        .stream().distinct().count() == 3,
                    "The two viewers and subject need independently authenticated accounts");
                String privateModel = "psx-begotten-harrower";
                boolean sourceAvailable = PsxCharacterMeshes.models().containsKey(privateModel);
                String mesh = "player-psx-begotten-harrower";
                SwingUtilities.invokeAndWait(() -> {
                    UrbanScene.ModelInstance firstView = null;
                    for (var viewer : viewers) {
                        var peer = viewer.others.get(actor.id);
                        check(peer.classId == 0,
                            "Legacy class metadata must stay compatible");
                        var game = MaleficVeil.gpuLanWaterSmokeSession(seed, viewer);
                        try {
                            var expected = new UrbanScene.ModelInstance(mesh, peer.x, peer.y,
                                heading + Math.PI / 2, 1, peer.opacity, peer.elevation);
                            if (!sourceAvailable) {
                                check(game.gpuFrame().dynamic().stream().noneMatch(model ->
                                        model.model().startsWith("hero-") || PsxCharacterMeshes.isEnemy(model.model())
                                            || model.model().startsWith("player-psx-")),
                                    "A client without the cast must never render a substitute actor");
                                continue;
                            }
                            var rendered = game.gpuFrame().dynamic().stream().filter(expected::equals).findFirst()
                                .orElseThrow(() -> new AssertionError(
                                    "Normal GPU frame did not project the authoritative actor mesh and pose"));
                            if (firstView == null) firstView = rendered;
                            else check(firstView.equals(rendered), "The two viewers rendered different remote actors");
                            var meshes = game.gpuDynamicMeshes();
                            String enemyMesh = privateModel;
                            check(meshes.get(mesh) != null && meshes.get(mesh) == meshes.get(enemyMesh),
                                "The player alias did not use the selected geometry available to this client");
                            check(!PsxCharacterMeshes.isEnemy(mesh) && PsxCharacterMeshes.isEnemy(enemyMesh),
                                "The player alias must preserve the Lost proximity cue for NPCs only");
                            if (sourceAvailable) check(PsxCharacterMeshes.isImported(mesh),
                                "The software renderer must use the selected player atlas");
                        } finally {
                            game.gpuShutdown();
                        }
                    }
                });
                SwingUtilities.invokeAndWait(() -> {});
                System.out.println("PASS GPU_REMOTE_APPEARANCE two authenticated observers, default class, mesh " + mesh);
            } finally {
                actorTransport.clear();
                firstTransport.clear();
                secondTransport.clear();
                Arrays.fill(password, '\0');
            }
        } finally {
            try (var paths = Files.walk(room)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    public static void main(String[] args)throws Exception{
        System.setProperty("java.awt.headless","true");
        final Throwable[] error={null};
        SwingUtilities.invokeAndWait(()->{
            try{
                Constructor<MaleficVeil> c=MaleficVeil.class.getDeclaredConstructor(
                    JFrame.class,long.class,int.class,NetLink.class);
                c.setAccessible(true);
                MaleficVeil panel=c.newInstance(null,20261020L,2,null);
                Field timer=MaleficVeil.class.getDeclaredField("timer");
                timer.setAccessible(true);
                ((javax.swing.Timer)timer.get(panel)).stop();
                panel.setSize(960,600);
                BufferedImage image=new BufferedImage(960,600,BufferedImage.TYPE_INT_ARGB);
                Graphics2D g=image.createGraphics();
                panel.paint(g);g.dispose();
                java.util.Set<Integer> colors=new java.util.HashSet<>();
                for(int y=20;y<500;y+=11)for(int x=20;x<940;x+=11)colors.add(image.getRGB(x,y));
                check(colors.size()>12,"renderer produced insufficient visual variation: "+colors.size());
                File out=new File("build/test-visuals/arena-screenshot.png");
                out.getParentFile().mkdirs();
                check(ImageIO.write(image,"png",out),"failed to write PNG");
                check(out.length()>4000,"render artifact unexpectedly empty");
                System.out.println("PASS RenderSmokeTest: "+colors.size()+" visible colors, "+out.length()+" PNG bytes");
            }catch(Throwable t){error[0]=t;}
        });
        if(error[0]!=null)throw new AssertionError("Real Swing panel render failed",error[0]);
        checkRemoteAppearance();
    }
}
