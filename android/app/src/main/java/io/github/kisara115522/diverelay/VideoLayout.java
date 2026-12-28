package io.github.kisara115522.diverelay;

/** Frame bounds in player coordinates. Negative offsets crop the frame locally. */
final class VideoLayout {
    final int width, height, left, top, visibleWidth, visibleHeight;
    private VideoLayout(int width,int height,int left,int top,int viewWidth,int viewHeight){
        this.width=width;this.height=height;this.left=left;this.top=top;
        visibleWidth=Math.min(width,viewWidth);
        visibleHeight=Math.min(height,viewHeight);
    }

    // Keep touches outside the image out of bounds, including the letterbox above the mic.
    double visibleX(double px){return px-Math.max(0,left);}
    double visibleY(double py){return py-Math.max(0,top);}

    // Both input modes span the visible pixels. The Mac expects full-frame coordinates.
    double frameX(double x){
        return visibleWidth==width?x:(x*(visibleWidth-1)-left)/(width-1);
    }
    double frameY(double y){
        return visibleHeight==height?y:(y*(visibleHeight-1)-top)/(height-1);
    }

    boolean sameSize(VideoLayout other){
        return width==other.width && height==other.height &&
            visibleWidth==other.visibleWidth && visibleHeight==other.visibleHeight;
    }

    VideoLayout panBy(int dx,int dy){
        int x=width==visibleWidth?left:Math.max(visibleWidth-width,Math.min(0,left+dx));
        int y=height==visibleHeight?top:Math.max(visibleHeight-height,Math.min(0,top+dy));
        if(x==left && y==top)return this;
        return new VideoLayout(width,height,x,y,visibleWidth,visibleHeight);
    }

    static VideoLayout fit(int viewWidth,int viewHeight,int videoWidth,int videoHeight,int reserved){
        return calculate(viewWidth,viewHeight,videoWidth,videoHeight,reserved,false);
    }

    static VideoLayout fill(int viewWidth,int viewHeight,int videoWidth,int videoHeight){
        return calculate(viewWidth,viewHeight,videoWidth,videoHeight,0,true);
    }

    private static VideoLayout calculate(int viewWidth,int viewHeight,int videoWidth,int videoHeight,int reserved,boolean fill){
        if(Math.min(Math.min(viewWidth,viewHeight),Math.min(videoWidth,videoHeight))<1)
            throw new IllegalArgumentException("Invalid viewport");
        int limit=Math.max(1,viewHeight-Math.max(0,reserved));
        double sx=viewWidth/(double)videoWidth,sy=limit/(double)videoHeight;
        double scale=fill?Math.max(sx,sy):Math.min(sx,sy);
        int w=Math.max(1,(int)Math.round(videoWidth*scale));
        int h=Math.max(1,(int)Math.round(videoHeight*scale));
        int top=(viewHeight-h)/2;
        return new VideoLayout(w,h,(viewWidth-w)/2,fill?top:Math.min(top,limit-h),viewWidth,viewHeight);
    }
}
