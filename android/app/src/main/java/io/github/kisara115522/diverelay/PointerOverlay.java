package io.github.kisara115522.diverelay;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/** Direct taps show brief feedback. Relative motion keeps a local cursor visible. */
final class PointerOverlay extends View {
    private final MainActivity app;
    private final Trackpad pad;
    private VideoLayout image;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private float centerX,centerY,span,panSpan;
    private long tapUntil;
    private final int slop;
    private final Runnable timer=this::pulse;

    PointerOverlay(MainActivity app){
        super(app);
        this.app=app;
        density=getResources().getDisplayMetrics().density;
        slop=ViewConfiguration.get(app).getScaledTouchSlop();
        pad=new Trackpad(slop,density,ViewConfiguration.getLongPressTimeout(),this::send);
        setVisibility(GONE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setDirect(boolean direct){
        if(pad.direct()==direct)return;
        cancel();
        pad.setDirect(direct);
    }

    private boolean send(String action,double x,double y,double scrollPixels){
        Link link=app.link;
        if(link==null || image==null)return false;
        double fx=image.frameX(x),fy=image.frameY(y);
        if("scroll".equals(action)){
            tapUntil=0;
            app.desktopText.cancelProbe();
            if(!link.canScroll()){
                if(link.canPoint())app.toast(Language.tr("请更新 Mac 主机以使用上下滚动。"));
                return false;
            }
            // Local fill may hide part of the frame. Measure against its full height.
            double dy=Math.max(-.25,Math.min(.25,scrollPixels/image.height));
            return link.pointer(action,fx,fy,dy);
        }
        if(!pad.direct() || !"click".equals(action))return link.pointer(action,fx,fy);
        if(!app.desktopClick(link,fx,fy))return false;
        tapUntil=SystemClock.uptimeMillis()+180;
        postInvalidateDelayed(180);
        return true;
    }

    private void pulse(){
        long now=SystemClock.uptimeMillis();
        if(!app.live || !app.controlling || !app.foreground || !app.hasWindowFocus() || app.voiceBlocksInput()){
            cancel();return;
        }
        boolean held=pad.dragging();
        pad.pulse(now);
        if(!held && pad.dragging())performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        update();
    }

    private void update(){
        app.ui.removeCallbacks(timer);
        long delay=pad.nextDelay(SystemClock.uptimeMillis());
        if(delay>=0)app.ui.postDelayed(timer,delay);
        invalidate();
    }

    void cancel(){
        span=panSpan=0;
        cancelStroke();
    }

    private void cancelStroke(){
        app.ui.removeCallbacks(timer);
        tapUntil=0;
        pad.cancel();
        invalidate();
    }

    void setVideoLayout(VideoLayout next){
        if(image!=null && !next.sameSize(image))cancel();
        else if(image!=null && pad.direct() && (image.left!=next.left || image.top!=next.top)){
            // Cancel only the one-finger target. Two-finger crop panning must continue.
            cancelStroke();
        }
        image=next;
        invalidate();
    }

    void touch(MotionEvent e){
        int w=app.surface.getWidth(),h=app.surface.getHeight();
        if(image==null || w<=0 || h<=0 || app.voiceBlocksInput() || !app.foreground || !app.hasWindowFocus()){
            cancel();return;
        }
        int action=e.getActionMasked();
        if(action==MotionEvent.ACTION_CANCEL || action==MotionEvent.ACTION_POINTER_UP ||
            e.getPointerCount()>2){
            cancel();return;
        }
        if(e.getPointerCount()==2){
            // Two fingers move/scale the viewport. The remaining finger must lift
            // before a new stroke can start, so a pinch never commits a click.
            float cx=(e.getX(0)+e.getX(1))/2,cy=(e.getY(0)+e.getY(1))/2;
            float distance=(float)Math.hypot(e.getX(1)-e.getX(0),e.getY(1)-e.getY(0));
            if(action==MotionEvent.ACTION_POINTER_DOWN){
                cancel();
                if(app.z==1)panSpan=distance;
            }
            if(span>density*12 && distance>density*12 && action==MotionEvent.ACTION_MOVE){
                // Measure cumulative span change so jitter stays local and a slow pinch still zooms.
                if(panSpan>0 && Math.abs(distance-panSpan)<=2*slop){
                    app.panCrop(Math.round(cx-centerX),Math.round(cy-centerY));
                }else{
                    double next=Math.max(1,Math.min(4,app.z*distance/(panSpan>0?panSpan:span)));
                    panSpan=0;
                    double midX=image.left+w*.5,midY=image.top+h*.5;
                    app.setView(app.x+((centerX-midX)/app.z-(cx-midX)/next)/w,
                                app.y+((centerY-midY)/app.z-(cy-midY)/next)/h,next);
                }
            }
            span=distance;
            centerX=cx;centerY=cy;
            return;
        }
        if(!app.controlling)return;
        if(app.link==null || !app.link.canPoint()){cancel();return;}
        long now=SystemClock.uptimeMillis();
        if(now-e.getEventTime()>300){cancel();return;}
        double px=image.visibleX(e.getX()),py=image.visibleY(e.getY());
        switch(action){
            case MotionEvent.ACTION_DOWN:
                tapUntil=0;
                pad.start(px,py,image.visibleWidth,image.visibleHeight,now);
                break;
            case MotionEvent.ACTION_MOVE: pad.move(px,py,now); break;
            case MotionEvent.ACTION_UP: pad.end(px,py,now); break;
            default: cancel();return;
        }
        update();
    }

    @Override protected void onDraw(Canvas canvas){
        if(image==null || !app.controlling)return;
        if(pad.direct() && !pad.dragging() && SystemClock.uptimeMillis()>=tapUntil)return;
        float px=image.left+(float)image.frameX(pad.x())*(image.width-1);
        float py=image.top+(float)image.frameY(pad.y())*(image.height-1);
        float radius=density*(pad.dragging()?12:9);
        int color=pad.dragging()?0xffffa186:MainActivity.MINT;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(4*density);
        paint.setColor(0xd7001013);
        canvas.drawCircle(px,py,radius,paint);
        paint.setStrokeWidth(2*density);
        paint.setColor(color);
        canvas.drawCircle(px,py,radius,paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xd7001013);
        canvas.drawCircle(px,py,3.2f*density,paint);
        paint.setColor(color);
        canvas.drawCircle(px,py,2*density,paint);
    }
}
