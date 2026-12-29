package io.github.kisara115522.diverelay;

/** A single direct or relative stroke in visible video pixels. Times use monotonic uptime. */
final class Trackpad {
    interface Sink {
        boolean send(String action,double x,double y,double scrollPixels);
        default boolean send(String action,double x,double y){return send(action,x,y,0);}
    }
    private final Sink output;
    private final double slop, density;
    private final long holdDelay;
    private double width,height,lastX,lastY,scrollPixels;
    private double x=.5,y=.5;
    private long started,lastSample,lastMove=-1000;
    private boolean direct=true,touching,moving,dragging,pending;

    Trackpad(double slop,double density,long holdDelay,Sink output) {
        this.slop=slop;
        this.density=density;
        this.holdDelay=holdDelay;
        this.output=output;
    }

    double x(){return x;}
    double y(){return y;}
    boolean dragging(){return dragging;}
    boolean direct(){return direct;}
    void setDirect(boolean enabled) {
        if(direct==enabled)return;
        cancel();
        direct=enabled;
    }

    private boolean inside(double px,double py){
        return px>=0 && py>=0 && px<width && py<height;
    }
    private void place(double px,double py){
        x=Math.max(0,Math.min(1,px/Math.max(1,width-1)));
        y=Math.max(0,Math.min(1,py/Math.max(1,height-1)));
    }

    void start(double px,double py,double w,double h,long now) {
        cancel();
        if(w<=0 || h<=0)return;
        width=w;height=h;
        if(direct){
            if(!inside(px,py))return;
            place(px,py);
        }
        lastX=px;lastY=py;
        started=lastSample=now;
        touching=true;
    }

    void move(double px,double py,long now) {
        if(!touching)return;
        double dx=px-lastX,dy=py-lastY;
        double distance=Math.hypot(dx,dy);
        if(direct && !dragging) {
            if(!inside(px,py)){cancel();return;}
            // Lock the axis once. Keep x/y anchored in the pane touched on DOWN.
            if(!moving){
                if(distance<=slop)return;
                if(Math.abs(dy)<=Math.abs(dx)){cancel();return;}
                moving=true;
                dy-=Math.copySign(slop,dy);
            }
            scrollPixels+=dy;
            lastY=py;
            lastSample=now;
            pending=Math.abs(scrollPixels)>=1;
            if(pending)pulse(now);
            return;
        }
        if(distance==0 || (!moving && !dragging && distance<=slop))return;
        if(direct)place(px,py);
        else {
            // Slow strokes give pixel control. A fast stroke can cross a wide desktop.
            double speed=distance/(density*Math.max(8,now-lastSample));
            double gain=.65+Math.min(1.85,speed*1.3);
            x=Math.max(0,Math.min(1,x+dx*gain/width));
            y=Math.max(0,Math.min(1,y+dy*gain/height));
        }
        lastSample=now;lastX=px;lastY=py;
        moving=pending=true;
        pulse(now);
    }

    long nextDelay(long now) {
        if(pending)return Math.max(0,lastMove+17-now);
        if(dragging)return Math.max(0,lastMove+145-now);
        if(touching && !moving)return Math.max(0,started+holdDelay-now);
        return -1;
    }

    void pulse(long now) {
        if(nextDelay(now)!=0)return;
        // A delayed UI callback must not initiate or revive a stale press.
        if((dragging && now-lastMove>=350) || (pending && now-lastSample>=300)
                || (touching && !moving && !dragging && now-started>=holdDelay+300)){
            cancel();
            return;
        }
        if(touching && !moving && !dragging) {
            dragging=output.send("down",x,y);
            if(!dragging)touching=false;
        } else if(direct && !dragging) {
            pending=false;
            if(!output.send("scroll",x,y,scrollPixels))cancel();
            scrollPixels=0;
        } else {
            pending=false;
            if(!output.send(dragging?"drag":"move",x,y))cancel();
        }
        lastMove=now;
    }

    void end(double px,double py,long now) {
        if(!touching)return;
        move(px,py,now);
        if(!touching)return;
        if(dragging) {
            pending=false;
            output.send("up",x,y);
        } else if(!moving && now-started<holdDelay) {
            output.send("click",x,y);
        }
        touching=moving=dragging=false;
    }

    void cancel() {
        if(dragging)output.send("cancel",x,y);
        touching=moving=dragging=pending=false;
        scrollPixels=0;
    }
}
