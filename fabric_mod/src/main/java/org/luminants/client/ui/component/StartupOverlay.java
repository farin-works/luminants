package org.luminants.client.ui.component;

import io.wispforest.owo.ui.core.Color;
import io.wispforest.owo.ui.core.OwoUIGraphics;
import io.wispforest.owo.ui.core.Surface;
import net.minecraft.network.chat.Component;
import org.luminants.client.ui.animation.LoadingTimeline;

import static org.luminants.client.ui.theme.LobbyTheme.*;

/** Native surface port of the signal artwork in temps/src/LuminantsMotion.jsx.
 * Geometry is drawn in the original 3200x1800 design coordinate space. */
public final class StartupOverlay {
    private static final Component AUTH = text("АВТОРИЗАЦИЯ");
    private static final Component SESSION = text("ПРОВЕРКА СЕССИИ");
    private static final int[][] WHITE_MARK = {{0,264},{200,264},{288,176},{88,176}};
    private static final int[][] PINK_MARK = {{0,128},{136,-8},{136,104},{0,240}};
    private StartupOverlay() {}

    public static Surface surface(java.util.function.LongSupplier elapsed, java.util.function.BooleanSupplier reduced,
                                  java.util.function.DoubleSupplier opacity) {
        return (g,c) -> draw(g,c.x(),c.y(),c.width(),c.height(),
                LoadingTimeline.sample(elapsed.getAsLong(),reduced.getAsBoolean()),(float)opacity.getAsDouble());
    }

    private static void draw(OwoUIGraphics g,int x,int y,int w,int h,LoadingTimeline.Frame f,float opacity) {
        if (w<=0 || h<=0 || opacity<=0) return;
        g.fill(x,y,x+w,y+h,alpha(0xff36383f,.57f*opacity));
        float scale=Math.max(w/3200f,h/1800f);
        g.pose().pushMatrix();
        g.pose().translate(x+w*.5f,y+h*.5f);
        g.pose().scale(scale,scale);
        int distance=Math.round(180+1050*f.travel());
        for(int dir : new int[]{-1,1}) {
            line(g,dir*(distance+150),0,dir*2600,0,3,FOREGROUND,f.packet()*.86f*opacity);
            for(int i=0;i<13;i++) {
                float taper=1-i/13f*.65f;
                int height=Math.round(37*(.45f+.55f*(float)Math.abs(Math.sin(i*1.74-f.time()/3400f*Math.PI*14)))*taper);
                int px=dir*(distance+i*150/13);
                line(g,px,-height/2,px,height/2,i==0?5:3,i==0?ACCENT:FOREGROUND,
                        f.packet()*(.65f+.35f*taper)*opacity);
            }
        }
        if(f.frame()>0) {
            int split=Math.round(f.split()*112);
            for(int dir : new int[]{-1,1})
                outline(g,-166+dir*split,-162-dir*split,332,324,5,FOREGROUND,f.frame()*opacity);
            outline(g,-151,-145,302,290,2,FOREGROUND,f.frame()*(1-f.split())*.65f*opacity);
            line(g,-166,-121,-166,-162,5,ACCENT,f.frame()*opacity);
            line(g,-166,-162,-125,-162,5,ACCENT,f.frame()*opacity);
            line(g,166,121,166,162,5,ACCENT,f.frame()*opacity);
            line(g,166,162,125,162,5,ACCENT,f.frame()*opacity);
        }
        if(f.bars()>0 || f.traces()>0) {
            g.pose().pushMatrix();
            g.pose().rotate((float)Math.toRadians(-32));
            int tip=Math.round(3900*(1-2*LoadingTimeline.out(LoadingTimeline.phase(f.time(),2370,2530))));
            int bar=Math.round(92-86*LoadingTimeline.out(LoadingTimeline.phase(f.time(),2560,2700)));
            for(int i=-1;i<=1;i++) {
                int dir=i==0?1:-1;
                int left=Math.min(dir*3900,dir*tip),right=Math.max(dir*3900,dir*tip),py=i*112;
                rect(g,left,py-bar/2,right,py+bar/2,i==0?ACCENT:FOREGROUND,f.bars()*opacity);
                line(g,-3900,py,3900,py,3,i==0?ACCENT:FOREGROUND,f.traces()*opacity);
            }
            g.pose().popMatrix();
        }
        if(f.guide()>0) {
            float progress=LoadingTimeline.out(LoadingTimeline.phase(f.time(),2720,3040));
            int half=Math.round(164+780*progress), shift=Math.round(156+52*progress);
            for(int dir:new int[]{-1,1}) {
                line(g,dir*half,-2600,dir*half,2600,3,FOREGROUND,f.guide()*opacity);
                line(g,-2600,dir*shift,2600,dir*shift,3,FOREGROUND,f.guide()*opacity);
            }
        }
        if(f.seed()>0) {
            g.pose().pushMatrix();
            g.pose().rotate((float)Math.toRadians(45+90*LoadingTimeline.phase(f.time(),2050,2370)));
            rect(g,-10,-10,10,10,FOREGROUND,f.seed()*opacity);
            g.pose().popMatrix();
        }
        if(f.mark()>0) {
            g.pose().pushMatrix();
            g.pose().scale(f.scale(),f.scale());
            g.pose().translate(-144,-128);
            // Both original mark polygons are parallelograms. Scan conversion
            // emits horizontal spans, retaining the exact SVG outline.
            polygon(g,WHITE_MARK,FOREGROUND,f.mark()*opacity);
            polygon(g,PINK_MARK,ACCENT,f.mark()*opacity);
            g.pose().popMatrix();
        }
        g.pose().popMatrix();
        int margin=Math.max(6,Math.round(Math.min(w,h)*.04f)),length=Math.max(5,Math.round(18*scale));
        for(int dx:new int[]{-1,1}) for(int dy:new int[]{-1,1}) {
            int px=dx<0?x+margin:x+w-margin,py=dy<0?y+margin:y+h-margin;
            line(g,px,py,px-dx*length,py,1,FOREGROUND,.38f*opacity);
            line(g,px,py,px,py-dy*length,1,FOREGROUND,.38f*opacity);
        }
        float textAlpha=f.textOpacity()*opacity;
        if(textAlpha>.01f) {
            boolean auth=f.phase()==LoadingTimeline.TextPhase.AUTHORIZATION;
            float tx=auth?x+w*.09f-f.textOffset():x+w*.91f+f.textOffset();
            g.drawText(auth?AUTH:SESSION,tx,y+h*.5f+(auth?-24:18),1,alpha(FOREGROUND,textAlpha),
                    auth?OwoUIGraphics.TextAnchor.TOP_LEFT:OwoUIGraphics.TextAnchor.TOP_RIGHT);
        }
    }

    private static void polygon(OwoUIGraphics g,int[][] vertices,int color,float opacity) {
        // Original polygons are convex; horizontal intersections form one span.
        for(int y=-8;y<264;y+=2) {
            float left=Float.POSITIVE_INFINITY,right=Float.NEGATIVE_INFINITY;
            float scan=y+1;
            for(int i=0;i<vertices.length;i++) {
                int[] a=vertices[i],b=vertices[(i+1)%vertices.length];
                if(scan<Math.min(a[1],b[1]) || scan>=Math.max(a[1],b[1])) continue;
                float p=a[0]+(b[0]-a[0])*(scan-a[1])/(b[1]-a[1]);
                left=Math.min(left,p);right=Math.max(right,p);
            }
            if(left<right) rect(g,(int)Math.floor(left),y,(int)Math.ceil(right),y+2,color,opacity);
        }
    }
    private static void outline(OwoUIGraphics g,int x,int y,int w,int h,int stroke,int color,float a) {
        rect(g,x,y,x+w,y+stroke,color,a);rect(g,x,y+h-stroke,x+w,y+h,color,a);
        rect(g,x,y+stroke,x+stroke,y+h-stroke,color,a);rect(g,x+w-stroke,y+stroke,x+w,y+h-stroke,color,a);
    }
    private static void line(OwoUIGraphics g,int x,int y,int xx,int yy,int stroke,int color,float a) {
        if(a>.001f) g.drawLine(x,y,xx,yy,stroke,Color.ofArgb(alpha(color,a)));
    }
    private static void rect(OwoUIGraphics g,int x,int y,int xx,int yy,int color,float a) {
        if(a>.001f && xx>x && yy>y) g.fill(x,y,xx,yy,alpha(color,a));
    }
    private static int alpha(int color,float a) {
        return (Math.round(Math.max(0,Math.min(1,a))*255)<<24)|(color&0xffffff);
    }
}
