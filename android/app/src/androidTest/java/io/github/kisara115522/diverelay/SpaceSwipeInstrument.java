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

    private static void swipe(MainActivity app,float start,float end,int lastAction) {
        if (!app.hasWindowFocus()) throw new AssertionError("Dismiss the emulator's full-screen tutorial first");
        float top=app.surface.getTop(), left=app.surface.getLeft();
        float y=top+app.surface.getHeight()*.5f, w=app.surface.getWidth();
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
