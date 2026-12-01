package veil;
import java.awt.*;
import java.util.List;

/** Readable prototype traces, electric arcs, projectiles, blast/puddle/smoke volumes. */
public final class ArsenalEffects {
    static Point project(double x,double y,double up,double px,double py,double a,int w,int h){double dx=x-px,dy=y-py,front=Math.cos(a)*dx+Math.sin(a)*dy,right=-Math.sin(a)*dx+Math.cos(a)*dy;if(front<.1)return null;return new Point((int)(w*.5+right/front*w*.746),(int)(h*.5-up/front*w*.746));}
    public static void draw(Graphics2D g,List<ArsenalSystems.Effect> list,World world,
                            CityTraversal.Pose viewer,double heading,int width,int height){
        double px=viewer.x(),py=viewer.y();
        int level=viewer.level();
        for(var effect:list){
            double distance=Math.hypot(effect.x()-px,effect.y()-py);
            double relativeHeight=effect.elevation()-viewer.elevation();
            if(distance>30||Math.abs(relativeHeight)>1.5)continue;
            boolean clear=level==0?world.lineClear(px,py,effect.x(),effect.y()):
                world.cityTraversal.clearOnLevel(level,px,py,effect.x(),effect.y());
            if(!clear)continue;
            boolean line=effect.kind().equals("BEAM")||effect.kind().equals("TRACE")||
                effect.kind().equals("ARC");
            double heightAboveEye=.2+relativeHeight;
            Point start=distance<.5?new Point(width/2,height/2):
                project(effect.x(),effect.y(),heightAboveEye,px,py,heading,width,height);
            if(start==null)continue;
            Color color=new Color(effect.color());
            g.setColor(new Color(color.getRed(),color.getGreen(),color.getBlue(),line?220:135));
            if(line){
                Point end=project(effect.tx(),effect.ty(),heightAboveEye,px,py,heading,width,height);
                if(end==null)continue;
                if(effect.kind().equals("ARC")){
                    int middleX=(start.x+end.x)/2+((effect.id()%7)-3)*2;
                    int middleY=(start.y+end.y)/2-4;
                    g.drawLine(start.x,start.y,middleX,middleY);
                    g.drawLine(middleX,middleY,end.x,end.y);
                }else g.drawLine(start.x,start.y,end.x,end.y);
            }else if(effect.kind().equals("SMOKE")&&distance<effect.size()){
                g.setColor(new Color(100,105,114,155));
                g.fillRect(0,0,width,height);
            }else{
                int r=(int)Math.max(2,Math.min(70,effect.size()/Math.max(.5,distance)*width*.45));
                g.fillOval(start.x-r,start.y-r,r*2,r*2);
            }
        }
    }
}
