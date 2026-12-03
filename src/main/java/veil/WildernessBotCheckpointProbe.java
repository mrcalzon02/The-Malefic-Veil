package veil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

/** Old AI carry snapshots cannot replace the bot inventory in a newer paired save. */
public final class WildernessBotCheckpointProbe {
    private static final long SEED=20261042L;
    private static final int TIMBER=67;
    private static final HostAiSettings.Rules BOTS=HostAiSettings.fromOptions(
        java.util.List.of("--ai-count=1"));

    private static void check(boolean condition,String reason){
        if(!condition)throw new AssertionError(reason);
    }
    private static int amount(ArenaSystems.Player actor){
        return actor.survival.status().inventory().getOrDefault(SurvivalCrafting.Item.TIMBER,0);
    }
    private static void exercise(WorldCreationConfig world)throws Exception{
        ArenaSystems mirror=new ArenaSystems(SEED,false,CityLayout.Version.FRONTAGE);
        new FactionAiDirector(mirror,mirror.wilderness(),BOTS).save(world.directory());
        Path legacy=world.directory().resolve("ai-carry.dat");
        byte[] before=Files.readAllBytes(legacy);
        String identity;
        int beforeHarvest;
        try(var host=new LanServer(0,SEED,world.directory(),false,BOTS)){
            synchronized(host.match){
                var bot=host.match.roster().iterator().next();
                identity=bot.accountKey;
                check(amount(bot)==0,"Expected the empty legacy bot inventory");
                bot.x=15;bot.y=-43.5;bot.angle=-Math.PI/2;
                bot.resetWalkingPose();
                beforeHarvest=host.harvesting.resources.node(TIMBER).remaining();
                check(host.match.harvest(bot.id,TIMBER).accepted()&&amount(bot)==1,
                    "Expected a real host-granted timber unit");
            }
            host.saveNow();
        }
        check(Arrays.equals(before,Files.readAllBytes(legacy)),"Legacy AI mirror was rewritten");
        try(var host=new LanServer(0,SEED,world.directory(),false,BOTS)){
            synchronized(host.match){
                var bot=host.match.roster().iterator().next();
                check(bot.accountKey.equals(identity)&&amount(bot)==1,"Stale AI carry discarded the paired grant");
                check(host.harvesting.resources.node(TIMBER).remaining()==beforeHarvest-1,
                    "Paired bot harvest debit was lost");
            }
        }
        System.out.println("PASS WILDERNESS_BOT_CHECKPOINT stale-ai-carry-ignored carried=1 remaining="+(beforeHarvest-1));
    }
    public static void main(String[] args)throws Exception{
        var world=new WorldCreationConfig("Bot Timber "+UUID.randomUUID().toString().substring(0,8),
            SEED,false,"multi","normal","normal",2,1,CityLayout.Version.FRONTAGE);
        world.saveNew();
        try{exercise(world);}
        finally{try(var paths=Files.walk(world.directory())){
            for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
        }}
    }
}
