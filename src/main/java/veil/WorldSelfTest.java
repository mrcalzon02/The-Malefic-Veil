package veil;

import java.util.ArrayDeque;

/** Run with: java -cp out veil.WorldSelfTest */
public final class WorldSelfTest {
    private static void check(boolean yes,String message) {
        if(!yes)throw new AssertionError(message);
    }
    private static boolean referenceWalk(World w,java.util.List<World.UrbanProp> props,double x,double y){
        double r=.19;
        if(w.solid(x-r,y-r)||w.solid(x+r,y-r)||w.solid(x-r,y+r)||w.solid(x+r,y+r))return false;
        if(w.detailedCity(x,y))for(World.UrbanProp p:props)
            if(Math.hypot(x-p.x(),y-p.y())<p.radius()+r)return false;
        return true;
    }
    private static boolean referenceLine(World w,java.util.List<World.UrbanProp> props,double x,double y,double tx,double ty){
        double dx=tx-x,dy=ty-y,len=Math.hypot(dx,dy);
        if(len<.01)return true;
        for(double d=.08;d<len-.08;d+=.08)
            if(w.solid(x+dx*d/len,y+dy*d/len))return false;
        for(World.UrbanProp p:props){
            double t=Math.max(0,Math.min(1,((p.x()-x)*dx+(p.y()-y)*dy)/(len*len)));
            if(t>.05&&t<.95&&Math.hypot(x+dx*t-p.x(),y+dy*t-p.y())<p.radius())return false;
        }
        return true;
    }
    private static void collisionParity(World w){
        var props=w.urbanProps.stream().filter(World.UrbanProp::solid).toList();
        check(!props.isEmpty(),"collision parity requires physical props");
        var random=new java.util.Random(w.seed^0x434f4c4c4953494fL);
        int points=0,lines=0;
        for(int i=0;i<1200;i++){
            double x=random.nextDouble()*(World.SIZE+8)-4,y=random.nextDouble()*(World.SIZE+8)-4;
            check(w.canWalk(x,y)==referenceWalk(w,props,x,y),"walker broad-phase mismatch seed "+w.seed+" at "+x+","+y);
            points++;
            double tx=x+(random.nextDouble()-.5)*36,ty=y+(random.nextDouble()-.5)*36;
            check(w.lineClear(x,y,tx,ty)==referenceLine(w,props,x,y,tx,ty),"LOS broad-phase mismatch seed "+w.seed);
            lines++;
        }
        for(World.UrbanProp p:props){
            for(double delta:new double[]{-1e-6,0,1e-6})for(int i=0;i<8;i++){
                double angle=i*Math.PI/4,reach=p.radius()+.19+delta;
                double x=p.x()+Math.cos(angle)*reach,y=p.y()+Math.sin(angle)*reach;
                check(w.canWalk(x,y)==referenceWalk(w,props,x,y),"collider edge mismatch seed "+w.seed);
                points++;
            }
        }
        for(int edge=12;edge<World.SIZE;edge+=12)for(double delta:new double[]{-1e-6,0,1e-6}){
            for(int i=0;i<World.SIZE;i+=3){
                double x=edge+delta,y=i+.5;
                check(w.canWalk(x,y)==referenceWalk(w,props,x,y),"vertical bucket seam mismatch");
                check(w.canWalk(y,x)==referenceWalk(w,props,y,x),"horizontal bucket seam mismatch");
                points+=2;
            }
        }
        check(!w.canWalk(Double.NaN,1)&&!w.canWalk(1,Double.POSITIVE_INFINITY),"nonfinite walker accepted");
        check(!w.lineClear(Double.NaN,1,2,2)&&!w.lineClear(1,1,2,Double.POSITIVE_INFINITY),"nonfinite LOS accepted");
        check(w.worldStructureAt(1,1,Double.NaN),"nonfinite construction radius accepted");
        System.out.println("PASS collision parity seed "+w.seed+": "+points+" walker comparisons, "+lines+" LOS comparisons");
    }
    public static void main(String[] args){
        long[] seeds={0,1,5,42,20261020L,-1,Long.MAX_VALUE};
        for(long seed:seeds){
            World a=new World(seed),b=new World(seed);
            int open=0;
            for(int x=0;x<World.SIZE;x++)for(int y=0;y<World.SIZE;y++){
                check(a.tile(x,y)==b.tile(x,y),"non-deterministic geometry");
                if(a.tile(x,y)==0)open++;
            }
            check(open>World.SIZE*World.SIZE/2,"too few playable tiles");
            check(a.npcs.size()==45&&a.pickups.size()==170,"incorrect spawn populations");
            boolean[][] seen=new boolean[World.SIZE][World.SIZE];
            ArrayDeque<int[]> q=new ArrayDeque<>();
            int sx=(int)a.spawns[0][0],sy=(int)a.spawns[0][1];
            q.add(new int[]{sx,sy});seen[sx][sy]=true;
            int[][] dir={{0,1},{0,-1},{1,0},{-1,0}};
            while(!q.isEmpty()){
                int[] t=q.removeFirst();
                for(int[] d:dir){
                    int x=t[0]+d[0],y=t[1]+d[1];
                    if(x<0||y<0||x>=World.SIZE||y>=World.SIZE||seen[x][y]||a.tile(x,y)!=0)continue;
                    seen[x][y]=true;q.addLast(new int[]{x,y});
                }
            }
            for(double[] s:a.spawns) {
                int x=(int)s[0],y=(int)s[1];
                check(a.canWalk(s[0],s[1]),"spawn blocked");
                check(seen[x][y],"spawn inaccessible on seed "+seed);
            }
            for(World.Pickup item:a.pickups){
                check(a.canWalk(item.x,item.y),"pickup inside wall or urban collider");
                CityLayout.Category zone=a.city.categoryAt((int)item.x,(int)item.y);
                if(item.kind==0||item.kind==6)check(zone==CityLayout.Category.SAFE,"medical pickup outside safe zone");
                if(item.kind>=2&&item.kind<=5)check(zone==CityLayout.Category.RESOURCE,"supplies outside resource plot");
            }
            for(World.Npc npc:a.npcs){
                check(a.canWalk(npc.x,npc.y),"npc inside wall or urban collider");
                CityLayout.Category zone=a.city.categoryAt((int)npc.x,(int)npc.y);
                check(zone==CityLayout.Category.HAZARD||zone==CityLayout.Category.OPEN,"hostile spawned in protected zone");
            }
            check(!a.lineClear(-4,-4,10,10),"line-of-sight crossed outside city");
            collisionParity(a);
            System.out.println("PASS seed "+seed+": "+open+" open tiles, spawns connected");
        }
        System.out.println("ALL WORLD INVARIANTS PASS");
    }
}
