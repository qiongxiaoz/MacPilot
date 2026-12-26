package io.github.kisara115522.diverelay;

/** One uninterrupted finger stroke. A leftward swipe reveals the Space to the right. */
final class SpaceSwipe {
    enum Target { LEFT, RIGHT }

    private long startTime;
    private float startX, startY, threshold, vertical;
    private boolean tracking;

    void start(float x, float y, long time, int width, float density) {
        tracking = true;
        startX = x;
        startY = y;
        startTime = time;
        threshold = Math.max(56*density, Math.min(width*.18f, 128*density));
        vertical = 0;
    }

    void cancel() { tracking = false; }

    void move(float y) {
        if (tracking) vertical = Math.max(vertical, Math.abs(y-startY));
    }

    Target finish(float x, float y, long time) {
        if (!tracking) return null;
        move(y);
        cancel();
        float distance = x-startX;
        if (time < startTime || time-startTime > 900 || Math.abs(distance) < threshold ||
                Math.abs(distance) < 2*vertical) return null;
        return distance < 0 ? Target.RIGHT : Target.LEFT;
    }
}
