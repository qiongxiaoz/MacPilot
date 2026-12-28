package io.github.kisara115522.diverelay;

/** Plain JVM tests for the video rectangle. All dimensions are pixels. */
public final class VideoLayoutTest {
    private static void directCoordinates(VideoLayout image) {
        int x=Math.max(0,image.left),y=Math.max(0,image.top);
        assert image.visibleX(x-1)<0 && image.visibleY(y-1)<0;
        assert image.visibleX(x+image.visibleWidth)==image.visibleWidth;
        assert image.visibleY(y+image.visibleHeight)==image.visibleHeight;
        for(double fraction:new double[]{0,.17,.5,.93,1}){
            double px=x+fraction*(image.visibleWidth-1);
            double py=y+fraction*(image.visibleHeight-1);
            double fx=image.frameX(image.visibleX(px)/(image.visibleWidth-1));
            double fy=image.frameY(image.visibleY(py)/(image.visibleHeight-1));
            assert Math.abs(image.left+fx*(image.width-1)-px)<.001;
            assert Math.abs(image.top+fy*(image.height-1)-py)<.001;
        }
    }

    public static void main(String[] args) {
        var tall=VideoLayout.fill(2400,1080,1920,1080);
        assert tall.left==0 && tall.top==-135 && tall.width==2400 && tall.height==1350;
        assert tall.visibleWidth==2400 && tall.visibleHeight==1080;
        assert tall.frameY(0)==135/1349. && tall.frameY(1)==1214/1349.;
        assert tall.frameX(.5)==.5 && tall.frameY(.5)==.5;
        var menu=tall.panBy(500,900);
        var dock=tall.panBy(-500,-900);
        assert menu.top==0 && menu.left==0 && menu.frameY(0)==0;
        assert dock.top==-270 && dock.left==0 && dock.frameY(1)==1;
        assert menu.panBy(0,1)==menu && menu.panBy(0,-135).top==tall.top;
        var wide=VideoLayout.fill(1920,1080,2560,1080);
        assert wide.left==-320 && wide.top==0 && wide.width==2560 && wide.height==1080;
        assert wide.frameX(0)==320/2559. && wide.frameX(1)==2239/2559.;
        assert wide.frameY(0)==0 && wide.frameY(1)==1;
        assert wide.panBy(5000,-50).frameX(0)==0;
        assert wide.panBy(-5000,50).frameX(1)==1;
        assert wide.panBy(80,12).left==-240 && wide.panBy(80,12).top==0;
        int count=0;
        for(int[] viewport:new int[][]{{2400,1080},{1080,2400},{1920,1080},{800,600},{1179,2556},{2556,1179},{1194,834},{800,800}}){
            int w=viewport[0], h=viewport[1];
            for(int[] source:new int[][]{{1920,1080},{3024,1964},{1200,1920},{3440,1440},{1024,768}}){
                int sw=source[0],sh=source[1];
                var filled=VideoLayout.fill(w,h,sw,sh);
                directCoordinates(filled);
                directCoordinates(filled.panBy(sw,sh));
                directCoordinates(filled.panBy(-sw,-sh));
                assert filled.width>=w && filled.height>=h;
                assert filled.width==w || filled.height==h;
                assert Math.abs(filled.width*sh-filled.height*sw)<=Math.max(sw,sh);
                assert Math.abs(2*filled.left+filled.width-w)<=1 && Math.abs(2*filled.top+filled.height-h)<=1;
                for(double n:new double[]{0,.25,.5,.75,1}){
                    assert Math.abs(filled.left+filled.frameX(n)*(filled.width-1)-n*(w-1))<.001;
                    assert Math.abs(filled.top+filled.frameY(n)*(filled.height-1)-n*(h-1))<.001;
                }
                for(int reserve:new int[]{0,64,110,196}){
                    var r=VideoLayout.fit(w,h,sw,sh,reserve);
                    directCoordinates(r);
                    assert r.panBy(50,-75)==r;
                    assert r.frameX(0)==0 && r.frameX(1)==1 && r.frameY(0)==0 && r.frameY(1)==1;
                    assert r.width>0 && r.height>0 && r.width<=w && r.top>=0;
                    assert r.top+r.height<=h-reserve;
                    assert Math.abs(r.width*sh-r.height*sw)<=Math.max(sw,sh);
                    assert r.height==h-reserve || r.width==w;
                    var full=VideoLayout.fit(w,h,sw,sh,0);
                    if(full.top+full.height<=h-reserve){
                        assert r.top==full.top && r.height==full.height && r.width==full.width;
                    }
                    count++;
                }
            }
        }
        System.out.println("PASS aspect fit, centered crop, letterboxing and portrait microphone clearance: "+count);
    }
}
