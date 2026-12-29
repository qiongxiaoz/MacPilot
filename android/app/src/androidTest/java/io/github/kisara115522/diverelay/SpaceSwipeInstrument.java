package io.github.kisara115522.diverelay;

import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import okhttp3.Request;

/** Exercises the actual gesture detector, WebSocket and synthetic relay without desktop input. */
final class SpaceSwipeInstrument {
    static void verify(Instrumentation test, MainActivity app) throws Exception {
        test.waitForIdleSync();
        test.runOnMainSync(() -> swipe(app, .78f, .22f, MotionEvent.ACTION_CANCEL));
        expect("");
        test.runOnMainSync(() -> swipe(app, .78f, .22f, MotionEvent.ACTION_UP));
        expect("right");
        // Wait for the host's duplicate suppression window before swiping back.
        SystemClock.sleep(620);
        test.runOnMainSync(() -> swipe(app, .22f, .78f, MotionEvent.ACTION_UP));
        expect("right,left");
        SystemClock.sleep(620);
        test.runOnMainSync(() -> {
            app.heldPress=17;
            try { swipe(app, .78f, .22f, MotionEvent.ACTION_UP); }
            finally { app.heldPress=0; }
            app.setControl(true);
            try { swipe(app, .78f, .22f, MotionEvent.ACTION_UP); }
            finally { app.setControl(false); }
            app.z=2;
            try { swipe(app, .22f, .78f, MotionEvent.ACTION_UP); }
            finally { app.setView(.5,.5,1); }
        });
        SystemClock.sleep(350);
        expect("right,left");
    }

    static void verifyFill(Instrumentation test, MainActivity app, String expected) throws Exception {
        test.runOnMainSync(()->swipe(app,.75f,.25f,MotionEvent.ACTION_UP));
        expect(expected);
    }

    // Drag along the cropped axis with slight jitter. A zero direction spreads the fingers.
    static void twoFingers(Instrumentation test,MainActivity app,int direction) throws Exception {
        test.runOnMainSync(()->{
            int w=app.root.getWidth(),h=app.root.getHeight();
            long start=SystemClock.uptimeMillis()-120;
            var ids=new MotionEvent.PointerProperties[2];
            var points=new MotionEvent.PointerCoords[2];
            for(int i=0;i<2;i++){
                ids[i]=new MotionEvent.PointerProperties();
                ids[i].id=i;
                ids[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
                points[i]=new MotionEvent.PointerCoords();
            }
            for(int i=0;i<=8;i++){
                int action=switch(i){
                    case 0 -> MotionEvent.ACTION_DOWN;
                    case 1 -> MotionEvent.ACTION_POINTER_DOWN | (1<<MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                    case 7 -> MotionEvent.ACTION_POINTER_UP | (1<<MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                    case 8 -> MotionEvent.ACTION_UP;
                    default -> MotionEvent.ACTION_MOVE;
                };
                int step=Math.max(1,Math.min(6,i))-1;
                float fraction=.5f+direction*.09f*(step-2.5f);
                float spread=direction==0?.08f+.016f*step:.08f;
                float centerX=app.surface.getWidth()>w?fraction:.5f;
                points[0].x=w*(centerX-spread);
                points[1].x=w*(centerX+spread)+(i%2);
                points[0].y=points[1].y=h*(app.surface.getHeight()>h?fraction:.5f);
                var event=MotionEvent.obtain(start,start+i*15,action,i==0 || i==8?1:2,ids,points,
                    0,0,1,1,0,0,android.view.InputDevice.SOURCE_TOUCHSCREEN,0);
                try { app.root.dispatchTouchEvent(event); }
                finally { event.recycle(); }
            }
        });
        test.waitForIdleSync();
    }

    static void tap(Instrumentation test,MainActivity app,float x,float y) {
        test.runOnMainSync(()->{
            long now=SystemClock.uptimeMillis();
            for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}){
                var e=MotionEvent.obtain(now,now,action,x,y,0);
                try {app.root.dispatchTouchEvent(e);} finally {e.recycle();}
            }
        });
    }

    static void tapGap(Instrumentation test,MainActivity app,float x,float y) throws Exception {
        tap(test,app,x,y);
        SystemClock.sleep(200);
        expectPointer("");
    }

    static void scroll(Instrumentation test,MainActivity app) throws Exception {
        var video=app.surface;
        float x=Math.max(0,video.getLeft())+.5f*Math.min(video.getWidth(),app.root.getWidth());
        float y=Math.max(0,video.getTop())+.5f*Math.min(video.getHeight(),app.root.getHeight());
        test.runOnMainSync(()->{
            long now=SystemClock.uptimeMillis();
            for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP}){
                float py=action==MotionEvent.ACTION_DOWN?y:y-video.getHeight()*.15f;
                var e=MotionEvent.obtain(now,now,action,x,py,0);
                try {app.root.dispatchTouchEvent(e);} finally {e.recycle();}
            }
        });
        SystemClock.sleep(250);
        var event=expectPointer("scroll");
        if(!(event.getDouble("dy")<0 && event.getDouble("dy")>=-.15) ||
           Math.abs(video.getLeft()+event.getDouble("x")*(video.getWidth()-1)-x)>1 ||
           Math.abs(video.getTop()+event.getDouble("y")*(video.getHeight()-1)-y)>1 ||
           app.desktopText.open())throw new AssertionError("Scroll lost anchor or opened keyboard");
    }

    static void startDrag(Instrumentation test,MainActivity app) throws Exception {
        // The preceding pinch or control tap must not click. Then target an
        // off-centre pixel on both the fitted and the panned, cropped desktop.
        test.waitForIdleSync();
        expectPointer("");
        scroll(test,app);
        var video=app.surface;
        float tx=Math.max(0,video.getLeft())+.36f*Math.min(video.getWidth(),app.root.getWidth());
        float ty=Math.max(0,video.getTop())+.63f*Math.min(video.getHeight(),app.root.getHeight());
        tap(test,app,tx,ty);
        var clicked=expectPointer("click");
        if(Math.abs(video.getLeft()+clicked.getDouble("x")*(video.getWidth()-1)-tx)>1 ||
           Math.abs(video.getTop()+clicked.getDouble("y")*(video.getHeight()-1)-ty)>1)
            throw new AssertionError("Direct tap missed the visible target");

        test.runOnMainSync(()->{
            long now=SystemClock.uptimeMillis();
            var event=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,app.root.getWidth()/2f,app.root.getHeight()/2f,0);
            try { app.root.dispatchTouchEvent(event); }
            finally { event.recycle(); }
        });
        var point=expectPointer("down");
        double px=app.surface.getLeft()+point.getDouble("x")*(app.surface.getWidth()-1);
        double py=app.surface.getTop()+point.getDouble("y")*(app.surface.getHeight()-1);
        if(Math.abs(px-app.root.getWidth()/2.)>1 || Math.abs(py-app.root.getHeight()/2.)>1)
            throw new AssertionError("Pointer missed visible crop");
    }

    static org.json.JSONObject expectPointer(String action) throws Exception {
        var request=new Request.Builder().url("http://127.0.0.1:18861/fixture").build();
        for(int i=0;i<30;i++){
            try(var response=Link.HTTP.newCall(request).execute()){
                var pointer=new org.json.JSONObject(response.header("X-Test-Pointer","{}"));
                if(action.equals(pointer.optString("action")))return pointer;
            }
            SystemClock.sleep(60);
        }
        throw new AssertionError("Missing pointer action "+action);
    }

    private static void swipe(MainActivity app,float start,float end,int lastAction) {
        if (!app.hasWindowFocus()) throw new AssertionError("Dismiss the emulator's full-screen tutorial first");
        float top=app.surface.getTop(), left=Math.max(0,app.surface.getLeft());
        float y=top+app.surface.getHeight()*.5f, w=Math.min(app.root.getWidth(),app.surface.getWidth());
        long startMs=SystemClock.uptimeMillis()-180;
        for (int i=0;i<=6;i++) {
            int action=i==0 ? MotionEvent.ACTION_DOWN : i==6 ? lastAction : MotionEvent.ACTION_MOVE;
            MotionEvent event=MotionEvent.obtain(startMs,startMs+i*30,action,left+w*(start+(end-start)*i/6),y,0);
            try { app.root.dispatchTouchEvent(event); }
            finally { event.recycle(); }
        }
    }

    private static void expect(String expected) throws Exception {
        Request request=new Request.Builder().url("http://127.0.0.1:18861/fixture").build();
        String actual=null;
        for (int i=0;i<25;i++) {
            try (var response=Link.HTTP.newCall(request).execute()) {
                actual=response.header("X-Test-Spaces");
                if (expected.equals(actual)) return;
            }
            SystemClock.sleep(80);
        }
        throw new AssertionError("Space swipes: expected "+expected+", got "+actual);
    }
}
