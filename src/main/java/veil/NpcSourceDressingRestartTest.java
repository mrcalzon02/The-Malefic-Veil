package veil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.zip.CRC32;

/** Verify that optional source dressing can only relocate an exact seeded Lost origin. */
public final class NpcSourceDressingRestartTest {
    private static final long SEED=20261042L;
    private static final int SLOT=27,SAVED_HP=57;
    private static final double SOURCE_X=86.5,SOURCE_Y=74.5;

    private static void check(boolean condition,String failure){
        if(!condition)throw new AssertionError(failure);
    }

    private static void reject(Path root,byte[] source,double changedX,double changedY)throws Exception{
        byte[] marker=ByteBuffer.allocate(20).putDouble(SOURCE_X).putDouble(SOURCE_Y).putInt(SAVED_HP).array();
        int offset=-1;
        for(int i=0;i<=source.length-marker.length;i++){
            if(Arrays.equals(source,i,i+marker.length,marker,0,marker.length)){
                check(offset<0,"Duplicated fixture NPC marker");
                offset=i;
            }
        }
        check(offset>=0,"Missing fixture NPC marker");
        byte[] altered=source.clone();
        ByteBuffer.wrap(altered).putDouble(offset,changedX).putDouble(offset+8,changedY);
        CRC32 crc=new CRC32();
        crc.update(altered,0,altered.length-8);
        ByteBuffer.wrap(altered).putLong(altered.length-8,crc.getValue());
        Files.write(DurableRealm.file(root),altered);
        try{
            DurableRealm.load(new ArenaSystems(SEED,false),root);
            throw new AssertionError("Accepted corrupt NPC at "+changedX+","+changedY);
        }catch(IOException expected){
            Throwable cause=expected;
            while(cause.getCause()!=null)cause=cause.getCause();
            check(cause.getMessage().equals("Invalid persisted NPC"),"Wrong rejection: "+cause);
        }
    }

    public static void main(String[] args)throws Exception{
        verify();
    }

    static void verify()throws Exception{
        check(GGBotCarPack.available(),"Expected the packaged, verified GGBot archive");
        Path root=Files.createTempDirectory("veil-source-dressing-");
        try{
            World installed=new World(SEED),source=installed.withoutOptionalCars();
            var older=source.npcs.get(SLOT);
            var current=installed.npcs.get(SLOT);
            check(older.x==SOURCE_X&&older.y==SOURCE_Y&&source.canWalk(older.x,older.y),"Wrong source origin");
            check(current.x==88.5&&current.y==74.5&&!installed.canWalk(older.x,older.y),"Wrong packaged wreck clearance");
            older.hp=SAVED_HP;
            ArenaSystems prior=new ArenaSystems(source,false);
            HostCheckpoint.save(prior,root);
            byte[] pointer=Files.readAllBytes(root.resolve("host-ledger.current"));
            byte[] priorRealm=Files.readAllBytes(DurableRealm.file(root));

            ArenaSystems reopened=new ArenaSystems(installed,false);
            check(HostCheckpoint.load(reopened,root),"Valid paired source generation did not reopen");
            check(current.x==88.5&&current.y==74.5&&current.hp==SAVED_HP,"Lost slot or health changed on restore");
            check(Arrays.equals(pointer,Files.readAllBytes(root.resolve("host-ledger.current")))&&
                Arrays.equals(priorRealm,Files.readAllBytes(DurableRealm.file(root))),"Read-only restore changed the source files");
            HostCheckpoint.save(reopened,root);
            ArenaSystems cold=new ArenaSystems(SEED,false);
            check(HostCheckpoint.load(cold,root)&&cold.world.npcs.get(SLOT).hp==SAVED_HP,
                "Ordinary paired restart lost the migrated NPC health");

            Path corrupt=Files.createDirectory(root.resolve("corrupt"));
            reject(corrupt,priorRealm,Double.NaN,SOURCE_Y);
            reject(corrupt,priorRealm,1e9,SOURCE_Y);
            double wallX=.5;
            while(wallX<World.SIZE&&!installed.solid(wallX,.5))wallX++;
            check(wallX<World.SIZE,"No solid City A boundary for corruption control");
            reject(corrupt,priorRealm,wallX,.5);
            check(source.canWalk(86.6,SOURCE_Y)&&!installed.canWalk(86.6,SOURCE_Y),"Non-origin wreck fixture changed");
            reject(corrupt,priorRealm,86.6,SOURCE_Y);
            System.out.println("PASS NPC_SOURCE_DRESSING exact older origin reopens paired; four corrupted positions rejected");
        }finally{
            try(var files=Files.walk(root)){
                for(Path file:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(file);
            }
        }
    }
}
