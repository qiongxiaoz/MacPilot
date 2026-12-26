package io.github.kisara115522.diverelay;

public final class SpaceSwipeTest {
    private static SpaceSwipe start() {
        SpaceSwipe gesture = new SpaceSwipe();
        gesture.start(500,300,1000,1000,2);
        return gesture;
    }
    public static void main(String[] args) {
        SpaceSwipe swipe=start();
        assert swipe.finish(210,320,1300)==SpaceSwipe.Target.RIGHT;
        assert swipe.finish(210,320,1301)==null;
        assert start().finish(800,245,1210)==SpaceSwipe.Target.LEFT;
        assert start().finish(390,300,1200)==null;
        assert start().finish(710,460,1230)==null;
        assert start().finish(710,300,2010)==null;
        assert start().finish(710,300,990)==null;
        swipe=start();
        swipe.move(700);
        assert swipe.finish(800,300,1500)==null;
        swipe=start();
        swipe.cancel();
        assert swipe.finish(840,300,1360)==null;
        swipe.start(310,100,0,360,1);
        assert swipe.finish(200,110,190)==SpaceSwipe.Target.RIGHT;
        swipe.start(600,500,0,2800,2);
        assert swipe.finish(900,450,230)==SpaceSwipe.Target.LEFT;
        System.out.println("PASS Space swipe direction, thresholds, duration, cancellation and single delivery");
    }
}
