package io.github.kisara115522.diverelay;

import java.util.ArrayList;
import java.util.List;

/** Exercise direct and relative touch gestures without a device or network. */
public final class TrackpadTest {
    private static void directTouch(){
        List<String> sent=new ArrayList<>();
        Trackpad pad=new Trackpad(6,2,450,(type,x,y,dy)->{
            assert x>=0 && x<=1 && y>=0 && y<=1;
            sent.add(type);
            return true;
        });
        assert pad.direct();
        pad.start(160,375,801,501,0);
        pad.end(161,376,50);
        assert sent.equals(List.of("click"));
        assert pad.x()==.2 && pad.y()==.75; // Use the original contact despite release jitter.
        pad.start(800.9,500.5,801,501,80);
        pad.end(800.9,500.5,100);
        assert pad.x()==1 && pad.y()==1;
        assert sent.equals(List.of("click","click"));

        sent.clear();
        // Starts on a letterbox, releases beyond it, slides and pinches never click.
        pad.start(-1,100,801,501,200);
        pad.end(1,100,220);
        pad.start(800,499,801,501,230);
        pad.end(800,501,260);
        pad.start(100,100,801,501,300);
        pad.move(140,100,320);pad.end(100,100,340);
        pad.start(100,100,801,501,400);
        pad.cancel();pad.end(100,100,410);
        pad.pulse(950);
        assert sent.isEmpty() && pad.nextDelay(950)==-1;

        pad.start(200,50,801,501,1000);
        pad.pulse(1450);
        assert pad.dragging() && pad.x()==.25 && pad.y()==.1;
        pad.move(680,450,1500);
        assert pad.x()==.85 && pad.y()==.9;
        pad.end(810,-5,1505);
        assert pad.x()==1 && pad.y()==0;
        assert sent.equals(List.of("down","drag","up"));
        assert pad.nextDelay(1600)==-1;

        sent.clear();
        pad.start(0,0,801,501,2000);
        pad.pulse(2450);
        pad.setDirect(false);
        pad.end(0,0,2500);
        assert sent.equals(List.of("down","cancel"));
        assert !pad.direct() && !pad.dragging();
        pad.start(300,300,801,501,2550);
        pad.setDirect(true);
        pad.end(300,300,2600);
        assert sent.equals(List.of("down","cancel"));
    }

    private static void scrolling(){
        List<Double> deltas=new ArrayList<>();
        Trackpad pad=new Trackpad(6,2,450,(type,x,y,dy)->{
            assert type.equals("scroll") && x==.25 && y==.5;
            deltas.add(dy);
            return true;
        });
        pad.start(200,250,801,501,0);
        pad.move(201,246,5);
        assert deltas.isEmpty();
        pad.move(202,230,10);
        pad.move(210,220,15);
        pad.move(212,218,20);
        assert pad.nextDelay(20)==7;
        pad.pulse(27);
        pad.pulse(500);
        assert !pad.dragging() && pad.nextDelay(500)==-1;
        pad.move(212,235,510);
        pad.end(216,240,514);
        pad.pulse(527);
        assert deltas.equals(List.of(-14.,-12.,17.,5.));

        deltas.clear();
        pad.start(200,250,801,501,600);
        pad.move(215,251,610);
        pad.end(215,350,620);
        assert deltas.isEmpty();
        pad.start(200,250,801,501,700);
        pad.move(200,265,710);
        pad.move(200,280,717);
        pad.cancel(); // second finger, lost focus or rotation
        pad.pulse(780);
        pad.end(200,300,820);
        assert deltas.equals(List.of(9.));
        pad.start(200,250,801,501,900);
        pad.end(200,205,930);
        assert deltas.equals(List.of(9.,-39.));
        pad.start(200,250,801,501,1000);
        for(int i=1;i<=180;i++)pad.move(200,250+i,1000+i);
        pad.end(200,430,1181);
        pad.pulse(1200);
        assert deltas.size()<=15 && deltas.stream().mapToDouble(d->d).sum()==144.;
    }

    public static void main(String[] args) {
        directTouch();
        scrolling();
        List<String> sent=new ArrayList<>();
        Trackpad pad=new Trackpad(6,2,450,(type,x,y,dy)->{
            assert x>=0 && x<=1 && y>=0 && y<=1;
            sent.add(type);
            return true;
        });
        pad.setDirect(false);
        pad.start(790,47,800,500,0);
        pad.end(791,45,100);
        assert sent.equals(List.of("click"));
        assert pad.x()==.5 && pad.y()==.5; // Tapping the corner never warps the cursor there.

        sent.clear();
        pad.start(500,10,800,500,500);
        pad.move(540,10,566);
        pad.move(546,10,574);
        assert pad.nextDelay(574)==9;
        pad.end(547,10,580);
        assert sent.equals(List.of("move"));
        pad.pulse(583);
        assert sent.equals(List.of("move","move"));
        double first=pad.x();
        assert first>.5 && pad.y()==.5 && pad.nextDelay(1000)==-1;
        pad.start(40,120,800,500,1200);
        assert pad.x()==first;
        pad.end(40,120,1280);
        assert sent.equals(List.of("move","move","click"));
        assert pad.x()==first && pad.y()==.5;
        pad.start(20,20,800,500,1400);
        pad.move(1050,-550,1410);
        assert pad.x()==1 && pad.y()==0;
        pad.move(1040,-540,1430);
        assert pad.x()<1 && pad.y()>0;
        pad.cancel();

        sent.clear();
        pad.start(80,80,800,500,1700);
        pad.pulse(2149);
        assert sent.isEmpty();
        pad.pulse(2150);
        assert pad.dragging() && sent.equals(List.of("down"));
        pad.pulse(2294);
        assert pad.nextDelay(2294)==1;
        pad.pulse(2295);
        pad.move(50,120,2315);
        pad.end(48,123,2320);
        assert sent.equals(List.of("down","drag","drag","up"));
        assert !pad.dragging() && pad.nextDelay(2560)==-1;

        // Cancel is shared by multitouch, voice, orientation, lost focus and exit.
        sent.clear();
        pad.start(400,100,800,500,2500);
        pad.pulse(2950);
        pad.cancel();pad.cancel();
        pad.pulse(3300);pad.end(100,200,3350);
        assert sent.equals(List.of("down","cancel"));
        pad.start(480,100,800,500,3400);
        pad.cancel();pad.end(480,100,3500);
        assert sent.equals(List.of("down","cancel"));

        // A denied press cannot turn into a click or resume dragging.
        sent.clear();
        Trackpad offline=new Trackpad(6,2,450,(type,x,y,dy)->{sent.add(type);return false;});
        offline.setDirect(false);
        offline.start(10,10,100,100,0);
        offline.pulse(450);
        offline.move(40,40,490);
        offline.end(50,50,500);
        assert !offline.dragging() && sent.equals(List.of("down"));

        // A delayed long-press timeout is ignored. A blocked UI cancels an existing drag.
        sent.clear();
        pad.start(10,10,400,400,4000);
        pad.pulse(4800);
        assert sent.isEmpty() && pad.nextDelay(4800)==-1;
        pad.start(10,10,400,400,5000);
        pad.pulse(5450);pad.pulse(5850);
        assert sent.equals(List.of("down","cancel")) && !pad.dragging();

        // Never send more than one move per 17 ms, even at high touch sampling rates.
        sent.clear();
        pad.start(100,100,800,500,6000);
        for(int i=0;i<1000;i++)pad.move(110+i,100,6000+i);
        assert sent.size()<=60 && !sent.contains("down") && !sent.contains("click");
        pad.cancel();
        System.out.println("PASS direct and relative motion, click target, edges, hold and drag, release, cancellation, denied input and throttling");
    }
}
