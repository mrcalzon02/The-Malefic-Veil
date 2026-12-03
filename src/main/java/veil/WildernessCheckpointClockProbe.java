package veil;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.zip.CRC32;

/** Preserve different per-node regeneration deadlines through migration and ledger fallback. */
public final class WildernessCheckpointClockProbe {
    private static final long SEED=20261042L;
    private static final long INITIAL=23_000L, FIRST_DUE=40_000L, SECOND_DUE=47_000L;
    private static final int FIRST=67, SECOND=66;

    private static ArenaSystems world(){
        return new ArenaSystems(SEED,false,CityLayout.Version.FRONTAGE);
    }
    private static void check(boolean pass,String detail){
        if(!pass)throw new AssertionError(detail);
    }
    private static void advance(WorldHarvesting wild,long to){
        while(wild.checkpoint().clock()<to){
            long gap=to-wild.checkpoint().clock();
            wild.advance(Math.min(1000,gap));
        }
    }
    private static void timed(WorldHarvesting restored){
        check(restored.checkpoint().clock()==INITIAL,"Migrated wilderness clock changed");
        var first=restored.resources.node(FIRST);
        var second=restored.resources.node(SECOND);
        check(first.remaining()==0&&first.replenishesAt()==FIRST_DUE,"First timer missing");
        check(second.remaining()==0&&second.replenishesAt()==SECOND_DUE,"Second timer missing");
    }
    private static void stageLegacyPair(Path root)throws Exception{
        HostCheckpoint.save(world(),root);
        Path active=root.resolve("host-ledger.current");
        String[] pointer=Files.readString(active).trim().split("\\|",-1);
        Path realm=root.resolve(pointer[0]).resolve("realm.dat");
        byte[] current=Files.readAllBytes(realm);
        int tail=current.length-20; // The empty V13 clock and count precede the checksum.
        var currentBytes=ByteBuffer.wrap(current);
        check(currentBytes.getInt(4)==13&&currentBytes.getLong(tail)==0&&currentBytes.getInt(tail+8)==0,
            "Unexpected latest fixture format");
        byte[] legacy=Arrays.copyOf(current,tail+8);
        ByteBuffer.wrap(legacy).putInt(4,12);
        var crc=new CRC32();
        crc.update(legacy,0,tail);
        ByteBuffer.wrap(legacy).putLong(tail,crc.getValue());
        Files.write(realm,legacy);
        pointer[1]=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(legacy));
        Files.writeString(active,String.join("|",pointer)+"\n");
    }
    private static void exercise(Path root)throws Exception{
        Path sidecar=root.resolve("wilderness-resources.txt");
        String legacy="WILD_1|"+SEED+"|"+INITIAL+"\n"
            +FIRST+"|0|"+FIRST_DUE+"\n"+SECOND+"|0|"+SECOND_DUE+"\n";
        Files.writeString(sidecar,legacy);
        stageLegacyPair(root);
        ArenaSystems migrated=world();
        check(HostCheckpoint.load(migrated,root),"V12 pair did not load");
        migrated.wilderness().loadLegacyIfNeeded(root);
        timed(migrated.wilderness());
        HostCheckpoint.save(migrated,root);

        check(Files.readString(sidecar).equals(legacy),"Migration overwrote the legacy journal");
        Files.writeString(sidecar,"WILD_1|"+SEED+"|0\n");
        ArenaSystems restored=world();
        check(HostCheckpoint.load(restored,root),"Paired wilderness snapshot absent");
        restored.wilderness().loadLegacyIfNeeded(root);
        timed(restored.wilderness());

        advance(restored.wilderness(),FIRST_DUE-1);
        check(restored.wilderness().resources.node(FIRST).remaining()==0,"First node regenerated early");
        advance(restored.wilderness(),FIRST_DUE);
        var first=restored.wilderness().resources.node(FIRST);
        check(first.remaining()==first.capacity(),"First node did not regenerate at deadline");
        check(restored.wilderness().resources.node(SECOND).remaining()==0,"Second node regenerated with first");
        advance(restored.wilderness(),SECOND_DUE);
        var second=restored.wilderness().resources.node(SECOND);
        check(second.remaining()==second.capacity(),"Second node did not regenerate at deadline");
        HostCheckpoint.save(restored,root);

        String selected=Files.readString(root.resolve("host-ledger.current")).split("\\|")[0];
        Files.write(root.resolve(selected).resolve("realm.dat"),new byte[]{0});
        ArenaSystems fallback=world();
        check(HostCheckpoint.load(fallback,root),"Previous generation failed");
        fallback.wilderness().loadLegacyIfNeeded(root);
        timed(fallback.wilderness());
        System.out.println("PASS WILDERNESS_PAIRED_CLOCK migration=V12+WILD_1 clock="+INITIAL
            +" deadlines="+FIRST_DUE+","+SECOND_DUE+" stale-sidecar-ignored previous-generation-restored");
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("veil-wild-clock-");
        try{exercise(root);}
        finally{try(var paths=Files.walk(root)){
            for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
        }}
    }
}
