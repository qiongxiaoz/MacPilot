package io.github.kisara115522.diverelay;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Runs only in the test APK. Only the opt-in loopback scenario connects to a local test service. */
public final class LoginInstrument extends Instrumentation {
    private final LinkedBlockingQueue<String> replies=new LinkedBlockingQueue<>();
    private LoginCanvas canvas;
    private MainActivity app;
    private boolean playback,player,previews,pilot,loopback,asr,fixtures,mic,vault;
    private boolean voiceProject,desktopVoice,duplex,desktopText,liveTyping,recovery,requireIme;
    @Override public void onCreate(Bundle b){super.onCreate(b);
        requireIme=b!=null && "true".equals(b.getString("requireIme"));
        vault=b!=null && "true".equals(b.getString("vault"));
        desktopVoice=b!=null && "true".equals(b.getString("desktopVoice"));
        recovery=b!=null && "true".equals(b.getString("recovery"));
        duplex=recovery || (b!=null && "true".equals(b.getString("duplex")));
        desktopText=b!=null && "true".equals(b.getString("desktopText"));
        liveTyping=b!=null && "true".equals(b.getString("liveTyping"));
        voiceProject=b!=null && "true".equals(b.getString("voiceProject"));
        playback=b!=null && "true".equals(b.getString("playback"));
        mic=b!=null && "true".equals(b.getString("mic"));
        asr=b!=null && "true".equals(b.getString("asr"));
        fixtures=b!=null && "true".equals(b.getString("fixtures"));
        loopback=b!=null && "true".equals(b.getString("loopback"));pilot=b!=null && "true".equals(b.getString("pilot"));previews=b!=null && "true".equals(b.getString("previews"));player=b!=null && "true".equals(b.getString("player"));start();}
    private void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private void send(String raw){runOnMainSync(()->canvas.deliver(raw));}
    private void send(byte[] bytes){send("data:"+Base64.encodeToString(bytes,Base64.NO_WRAP));}
    private String read() throws Exception {
        String value=replies.poll(8,TimeUnit.SECONDS);
        check(value!=null,"message timeout");
        return value;
    }
    private String eval(String js) throws Exception {
        LinkedBlockingQueue<String> result=new LinkedBlockingQueue<>();
        runOnMainSync(()->canvas.evaluateJavascript(js,result::add));
        return result.poll(4,TimeUnit.SECONDS);
    }
    private void load(String version) throws Exception {
        load(version,false);
    }
    private void load(String version,boolean direct) throws Exception {
        load(version,direct,null);
    }
    private void load(String version,boolean direct,String memory) throws Exception {
        replies.clear();
        runOnMainSync(()->{
            canvas=new LoginCanvas(app,replies::add);
            app.root.addView(canvas,-1,-1);
            canvas.setWebChromeClient(new android.webkit.WebChromeClient(){
                @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage msg){
                    if (msg.messageLevel()==android.webkit.ConsoleMessage.MessageLevel.ERROR){
                        String code="other";
                        for(String category:new String[]{"ResizeObserver","preventDefault","passive","cancelable",
                            "TypeError","ReferenceError","SecurityError","RangeError","InvalidStateError",
                            "Content Security Policy","Intervention","DOMException","SyntaxError","touch"})
                            if(msg.message().contains(category)){code=category;break;}
                        replies.add("ERROR "+msg.lineNumber()+" "+code);
                    }
                    return true;
                }
            });
            try {canvas.load();} catch(Exception ignored){replies.add("loadError");}
        });
        String boot=read();
        check("ready".equals(boot),"offline bootstrap");
        check("true".equals(eval("window.isSecureContext && !!crypto.subtle")),"WebCrypto unavailable");
        String expected=Language.english()?"Sign In":"登录 Mac";
        check("true".equals(eval("document.getElementById('submit').textContent==='"+expected+"'")),"localized sign-in");
        if(direct)send("direct-keys");
        if(memory!=null){
            send("status:{\"locked\":true}");
            send("memory:"+memory);
        }
        send("open");
        check("next".equals(read()),"initial receive");
        send(version.getBytes(StandardCharsets.US_ASCII));
        check(read().equals("data:UkZCIDAwMy4wMDgK"),"version response");
        check("next".equals(read()),"read security list");
    }
    private void dispose(){
        runOnMainSync(()->{
            if(canvas!=null) {app.root.removeView(canvas);canvas.dispose();canvas=null;}
        });
    }
    private void waitFor(String kind) throws Exception {
        for(int i=0;i<24;i++){
            String value=read();
            if(value.equals(kind))return;
            check(value.startsWith("data:") || value.equals("next"),"unexpected viewer transition");
        }
        throw new AssertionError("expected "+kind);
    }

    private void expectKeys(int... symbols) throws Exception {
        // RFB KeyEvent down and up, whether coalesced or delivered separately.
        var packets=java.nio.ByteBuffer.allocate(16*symbols.length);
        for(int symbol:symbols)packets.putInt(0x04010000).putInt(symbol).putInt(0x04000000).putInt(symbol);
        byte[] expected=packets.array();
        int offset=0;
        while(offset<expected.length){
            String frame=read();
            check(frame.startsWith("data:"),"missing key frame");
            byte[] bytes=Base64.decode(frame.substring(5),Base64.NO_WRAP);
            check(bytes.length>0 && offset+bytes.length<=expected.length,"extra key data");
            for(byte b:bytes)check(b==expected[offset++],"unexpected key event");
        }
        check(replies.poll(150,TimeUnit.MILLISECONDS)==null,"duplicate key or automatic return");
    }
    private void tapViewer(String selector) throws Exception {
        // Wait until Chromium has committed the new canvas and its touch
        // handlers before the first tap, including right after auto sign-in.
        var drawn=new java.util.concurrent.CountDownLatch(1);
        runOnMainSync(()->canvas.postVisualStateCallback(0,new android.webkit.WebView.VisualStateCallback(){
            @Override public void onComplete(long requestId){drawn.countDown();}
        }));
        check(drawn.await(3,TimeUnit.SECONDS),"viewer not rendered");
        String location=eval("(()=>{const r=document.querySelector('"+selector+"').getBoundingClientRect();"+
            "return [(r.left+r.width/2)/innerWidth,(r.top+r.height/2)/innerHeight];})()");
        var coordinates=new org.json.JSONArray(location);
        float x=(float)coordinates.getDouble(0), y=(float)coordinates.getDouble(1);
        check(x>0 && x<1 && y>0 && y<1,"target outside viewer");
        long down=android.os.SystemClock.uptimeMillis();
        for(int action:new int[]{android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP}){
            runOnMainSync(()->{
                long now=android.os.SystemClock.uptimeMillis();
                var event=android.view.MotionEvent.obtain(down,now,action,x*canvas.getWidth(),y*canvas.getHeight(),0);
                event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                try {canvas.dispatchTouchEvent(event);} finally {event.recycle();}
            });
            Thread.sleep(60);
        }
    }
    private void expectPointer(String mode) throws Exception {
        boolean click=false;
        for(String item;(item=replies.poll(220,TimeUnit.MILLISECONDS))!=null;){
            check(item.startsWith("data:"),mode+" unexpected tap event "+
                (item.matches("failure|closed|next|resume|ERROR [0-9]+ [A-Za-z ]+") ? item : "other"));
            byte[] frame=Base64.decode(item.substring(5),Base64.NO_WRAP);
            check(frame.length==6 && frame[0]==5,"tap must only move or click the pointer");
            if(frame[1]==1)click=true;
        }
        check(click,"input took focus before Mac click");
    }
    private void verifyDirectKeys() throws Exception {
        check("true".equals(eval("document.getElementById('keybox').hidden")),"keys before lock status");
        send("status:{\"locked\":true}");
        for(int n=0;n<30 && !"true".equals(eval("!document.getElementById('keybox').hidden"));n++)Thread.sleep(30);
        check("true".equals(eval("document.getElementById('keyboard').hidden && document.getElementById('resume').hidden && "+
            "document.querySelector('#keys[type=password][autocomplete=off]').offsetWidth>0 && "+
            "document.getElementById('keys').value===''")),"missing secure direct input");
        check(replies.poll(150,TimeUnit.MILLISECONDS)==null,"unexpected automatic input");
        // Tap the middle of the simulated framebuffer, never the native host.
        tapViewer("#display canvas");
        String focused="document.activeElement===document.getElementById('keys')";
        for(int n=0;n<30 && !"true".equals(eval(focused));n++)Thread.sleep(40);
        check("true".equals(eval(focused)),"tap failed to focus the secure input");
        if(requireIme && android.os.Build.VERSION.SDK_INT>=30){
            awaitUi(()->canvas.getRootWindowInsets().isVisible(android.view.WindowInsets.Type.ime()),
                    "secure keyboard not visible");
        }
        expectPointer("manual");
        // A late Wake Display refresh must not dismiss the keyboard.
        send("show");
        check(read().startsWith("data:"),"missing wake refresh");
        check("true".equals(eval(focused)),"wake refresh dismissed keyboard");
        if(requireIme){
            // Exercise WebView's real IME connection as well as DOM events.
            runOnMainSync(()->{
                var info=new android.view.inputmethod.EditorInfo();
                var connection=canvas.onCreateInputConnection(info);
                check(connection!=null,"no keyboard input connection");
                Runnable enter=()->connection.performEditorAction(
                        info.imeOptions & android.view.inputmethod.EditorInfo.IME_MASK_ACTION);
                var handler=connection.getHandler();
                if(handler!=null)handler.post(enter);else enter.run();
            });
            expectKeys(0xff0d);
        }
        check("true".equals(eval("(()=>{const k=document.getElementById('keys');k.value='x';"+
            "k.dispatchEvent(new Event('input',{bubbles:true}));return k.value==='';})()")),"key text retained");
        expectKeys('x');
        eval("document.getElementById('backspace').click()");
        expectKeys(0xff08);
        eval("document.getElementById('enter').click()");
        expectKeys(0xff0d);
        eval("document.getElementById('keys').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter'}))");
        expectKeys(0xff0d);
        eval("document.getElementById('keys').value='x'");
    }
    private void verifyKeysClosed() throws Exception {
        check("true".equals(eval("document.getElementById('keys').offsetWidth===0 && "+
            "document.getElementById('keys').value===''")),"key field still open or not cleared");
        eval("document.getElementById('enter').click();document.getElementById('backspace').click()");
        check(replies.poll(150,TimeUnit.MILLISECONDS)==null,"accepted keys after handoff or close");
    }
    private void sendChallenge() throws Exception {
        // Memory-only test fixture. The peer discards all output, there is no
        // network connection, real account, or password validation.
        java.security.KeyPairGenerator g=java.security.KeyPairGenerator.getInstance("DH");
        g.initialize(1024);
        var pub=(javax.crypto.interfaces.DHPublicKey)g.generateKeyPair().getPublic();
        var params=pub.getParams();
        java.nio.ByteBuffer fixture=java.nio.ByteBuffer.allocate(260);
        fixture.putShort(params.getG().shortValue()).putShort((short)128);
        for(var n:new java.math.BigInteger[]{params.getP(),pub.getY()}){
            byte[] b=n.toByteArray();
            int size=Math.min(128,b.length);
            fixture.position(fixture.position()+128-size);
            fixture.put(b,b.length-size,size);
        }
        send(fixture.array());
        waitFor("next");
    }
    private void syntheticDesktop(boolean direct) throws Exception {
        sendChallenge();
        check("true".equals(eval("document.getElementById('account').value='sample';"+
            "document.getElementById('pass').value='test-only';"+
            "document.getElementById('submit').click(); document.getElementById('pass').value===''")),
            "form was not cleared");
        completeAuthentication(direct);
        if(direct)verifyDirectKeys();
        verifyDesktop(direct);
    }
    private void completeAuthentication(boolean direct) throws Exception {
        check(read().startsWith("data:"),"expected library output");
        send(new byte[4]);
        waitFor("next");
        byte[] name="Synthetic".getBytes(StandardCharsets.US_ASCII);
        java.nio.ByteBuffer init=java.nio.ByteBuffer.allocate(24+name.length);
        init.putShort((short)16).putShort((short)16).putInt(0x20180001);
        init.putShort((short)255).putShort((short)255).putShort((short)255);
        init.put(new byte[]{16,8,0,0,0,0}).putInt(name.length).put(name);
        send("status:{"+(direct?"":"\"locked\":true,")+"\"displays\":[[8,0,8,16],[0,0,8,16]]}");
        send(init.array());
        waitFor("authenticated");
        waitFor("next");
        check("true".equals(eval("!document.getElementById('desktop').hidden")),"desktop not visible");
    }
    private void verifyDesktop(boolean direct) throws Exception {
        if(!direct)check("true".equals(eval("document.getElementById('keybox').hidden && "+
            "document.getElementById('keyboard').offsetWidth>0 && document.getElementById('resume').offsetWidth>0")),
            "legacy keyboard and HD controls");
        check("8".equals(eval("document.querySelector('#display canvas').width")),"selected monitor width");
        eval("document.getElementById('screen').click();document.getElementById('screen').click()");
        check("16".equals(eval("document.querySelector('#display canvas').width")),"full desktop");
        for(int width:new int[]{8,16}){
            String refresh=read();
            check(refresh.startsWith("data:"),"missing selected-monitor refresh");
            byte[] request=Base64.decode(refresh.substring(5),Base64.NO_WRAP);
            check(java.util.Arrays.equals(request,new byte[]{3,0,0,0,0,0,0,(byte)width,0,16}),"refresh bounds");
        }
        check(replies.poll(1450,TimeUnit.MILLISECONDS)==null,"HD check before unlock");
        send("status:{\"locked\":false}");
        waitFor("resume");
        if(direct){
            verifyKeysClosed();
            send("show");
            verifyKeysClosed();
        }
        send("status:{\"locked\":false}");
        check(replies.poll(200,TimeUnit.MILLISECONDS)==null,"duplicate automatic handoff");
        if(direct)return;
        send("show");
        check(read().startsWith("data:"),"no repaint after failed handoff");
        eval("document.getElementById('resume').click()");
        waitFor("resume");
        send("hide");
    }
    private void verify() throws Exception {
        for (byte type:new byte[]{1,2}) {
            load("RFB 003.008\n");
            send(new byte[]{1,type});
            check("unsupported".equals(read()),"weak security was accepted");
            dispose();
        }
        load("RFB 003.008\n");
        send(new byte[]{3,1,2,30});
        check("data:Hg==".equals(read()),"Apple authentication not selected after legacy offers");
        dispose();
        verifyLogin(false);
        verifyLogin(true);
        verifyMemory();
    }
    private void verifyMemory() throws Exception {
        var empty="{\"account\":\"\",\"password\":\"\"}";
        var account="{\"account\":\"sample\",\"password\":\"\"}";
        var saved="{\"account\":\"sample\",\"password\":\"xy\"}";
        memoryLogin(empty);
        check("true".equals(eval("document.querySelector('#rememberAccount')?.offsetWidth>0 && "+
            "!document.querySelector('#rememberAccount').checked && !document.querySelector('#savePassword').checked")),
            "direct login must offer opt-in storage");
        eval("document.getElementById('account').value='sample';document.getElementById('pass').value='xy';"+
             "document.getElementById('savePassword').click()");
        check("true".equals(eval("document.getElementById('rememberAccount').checked")),"password requires account");
        tapViewer("#submit");
        check(("remember:"+saved).equals(read()),"explicit local save missing");
        send("close");
        waitFor("closed");
        dispose();

        memoryLogin(account);
        check("true".equals(eval("document.getElementById('account').value==='sample' && "+
            "document.getElementById('rememberAccount').checked && document.getElementById('pass').value===''")),
            "saved account not prefilled");
        eval("document.getElementById('pass').value='xy'");
        tapViewer("#submit");
        check(("remember:"+account).equals(read()),"account-only choice leaked password");
        send("close");
        waitFor("closed");
        dispose();

        memoryLogin(account);
        eval("document.getElementById('rememberAccount').click();document.getElementById('pass').value='xy'");
        tapViewer("#submit");
        check("forgetMemory".equals(read()),"account opt-out ignored");
        send("close");
        waitFor("closed");
        dispose();

        memoryLogin(saved);
        check("true".equals(eval("document.getElementById('login').hidden && "+
                "document.getElementById('account').value==='' && document.getElementById('pass').value===''")),
                "stored credentials must bypass the form");
        sendChallenge();
        completeAuthentication(true);
        String armed="document.getElementById('fillStored').offsetWidth>0 && !document.getElementById('fillStored').disabled";
        check("false".equals(eval(armed)),"fill before tap");
        tapViewer("#display canvas");
        expectPointer("saved");
        check("true".equals(eval(armed)),"tap did not offer saved unlock");
        eval("document.getElementById('fillStored').click()");
        check(replies.poll(150,TimeUnit.MILLISECONDS)==null,"scripted submission");
        tapViewer("#fillStored");
        expectKeys('x','y',0xff0d);
        check("false".equals(eval(armed)),"stored password remained armed");
        send("status:{\"locked\":false}");
        waitFor("resume");
        verifyKeysClosed();
        dispose();

        for(String action:new String[]{"screen","hide"}){
            memoryLogin(saved);
            sendChallenge();
            completeAuthentication(true);
            tapViewer("#display canvas");
            expectPointer("saved");
            check("true".equals(eval(armed)),"missing confirmation action");
            if(action.equals("screen")){
                eval("document.getElementById('screen').click()");
                check(read().startsWith("data:"),"missing display change");
            }else{
                send("hide");
                verifyKeysClosed();
            }
            check("false".equals(eval(armed)),"stored fill remained active after "+action);
            send("close");
            waitFor("closed");
            dispose();
        }

        memoryLogin(saved);
        sendChallenge();
        check(read().startsWith("data:"),"expected automatic authentication");
        send(new byte[]{0,0,0,1,0,0,0,0});
        check("rejectMemory".equals(read()) && "failure".equals(read()),"saved rejection not reported");
        check(replies.poll(200,TimeUnit.MILLISECONDS)==null,"automatic retry after rejection");
        check("true".equals(eval("typeof window.SkyVNC==='undefined'")),"global Android command entry");
        dispose();

        memoryLogin(saved);
        sendChallenge();
        completeAuthentication(true);
        eval("document.querySelector('#display canvas').dispatchEvent(new CustomEvent('gesturestart',"+
            "{detail:{type:'onetap',clientX:80,clientY:80}}))");
        check("false".equals(eval(armed)),"synthetic remote gesture armed password");
        send("close");
        waitFor("closed");
        dispose();
    }
    private void memoryLogin(String message) throws Exception {
        load("RFB 003.889\n",true,message);
        send(new byte[]{1,30});
        waitFor("next");
    }
    private void verifyLogin(boolean direct) throws Exception {
        load("RFB 003.889\n",direct);
        check("true".equals(eval("document.getElementById('memory').hidden")),"storage without opt in");
        send(new byte[]{4,30,33,36,35});
        check("data:Hg==".equals(read()),"Apple authentication not selected");
        check("next".equals(read()),"client stopped");
        check("true".equals(eval("!document.getElementById('login').hidden && document.getElementById('pass').type==='password'")),
            "missing local account prompt");
        check(replies.poll(250,TimeUnit.MILLISECONDS)==null,"sent without confirmation");
        if(direct)check("true".equals(eval("document.getElementById('keybox').hidden")),"keys before authentication");
        syntheticDesktop(direct);
        send("close");
        check("closed".equals(read()),"explicit close");
        if(direct)verifyKeysClosed();
        dispose();
    }
    private void awaitUi(java.util.function.BooleanSupplier done,String message) throws Exception {
        for(int n=0;n<100;n++){
            boolean[] passed={false};
            runOnMainSync(()->passed[0]=done.getAsBoolean());
            if(passed[0])return;
            Thread.sleep(100);
        }
        throw new AssertionError(message);
    }
    // Test-only loopback fixture, in a disposable emulator with no user pairing.
    private boolean secure(){
        return (app.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE)!=0;
    }
    private void takePreview(String name)throws Exception{
        if(!previews)return;
        android.graphics.Bitmap bmp=getUiAutomation().takeScreenshot();
        try(var output=app.openFileOutput(name+".png",0)){
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output);
        }finally{bmp.recycle();}
    }
    private void startInPortrait() throws Exception {
        // The system may already have rotated when the player unlocked orientation.
        waitForIdleSync();
        runOnMainSync(()->{
            if(app.wide()){
                app.bars(true,false);
                app.rotate.performClick();
            }
        });
        awaitUi(()->!app.wide() && !app.floating && app.talk.isShown() && !app.fill.isShown(),"portrait setup");
    }
    private void awaitRotationFocus() throws Exception {
        // The new layout can appear before the rotation animation briefly drops
        // focus. A real press would be cancelled during that transition.
        long[] focusedSince={0};
        awaitUi(()->{
            long now=android.os.SystemClock.uptimeMillis();
            if(!app.hasWindowFocus() || !app.foreground)focusedSince[0]=0;
            else if(focusedSince[0]==0)focusedSince[0]=now;
            return focusedSince[0]!=0 && now-focusedSince[0]>=600;
        },"rotation not settled");
    }
    private boolean landscapeFit(android.view.View controls) {
        int w=app.root.getWidth(), h=app.root.getHeight();
        var video=app.surface;
        return w>h && video.getWidth()<=w && video.getHeight()<=h &&
            (video.getHeight()==h || video.getWidth()==w) &&
            Math.abs(video.getTop()+video.getBottom()-h)<=1 &&
            Math.abs(video.getLeft()+video.getRight()-w)<=1 &&
            controls.isShown() && controls.getWidth()>=app.dp(44) && controls.getLeft()>w/2 &&
            controls.getRight()<=w-app.dp(8) && controls.getTop()>0 && controls.getBottom()<h;
    }
    private void verifyFill(android.view.View controls,boolean inCall) throws Exception {
        runOnMainSync(()->app.bars(true,false));
        waitForIdleSync();
        var fill=app.root.findViewWithTag("desktop:fill");
        check(fill!=null && fill.isShown() && app.fit.isShown(),"missing landscape view options");
        var original=app.surface;
        var link=app.link;
        runOnMainSync(()->fill.performClick());
        awaitUi(()->fill.isSelected() && app.surface.getWidth()>=app.root.getWidth() &&
            app.surface.getHeight()>=app.root.getHeight(),"desktop did not fill the screen");
        check(app.surface==original && app.link==link && app.z==1,"fill changed the stream or remote zoom");
        check(Math.abs(original.getLeft()+original.getRight()-app.root.getWidth())<=1 &&
            Math.abs(original.getTop()+original.getBottom()-app.root.getHeight())<=1,"off-center crop");
        waitForIdleSync();
        check(controls.isShown() && controls.getBottom()<app.operate.getTop(),"floating controls cover toolbar");
        takePreview(inCall?"callFill":"fill");
        SpaceSwipeInstrument.twoFingers(this,app,1);
        // Panning changes LayoutParams. Read the bounds after the next layout pass.
        awaitUi(()->original.getLeft()==0 && original.getTop()==0 && app.z==1,"two fingers could not reveal menu");
        var side=app.root.findViewWithTag("desktop:voiceSide");
        check(side!=null && side.isShown() && app.bottom.getRight()<app.operate.getLeft(),"missing voice swap");
        runOnMainSync(()->side.performClick());
        awaitUi(()->controls.isShown() && controls.getLeft()>=app.dp(8) && controls.getRight()<app.root.getWidth()/2,
            "voice controls did not move left");
        check(original.getLeft()==0 && original.getTop()==0 && app.heldPress==0,"swap moved video or started microphone");
        if(previews)Thread.sleep(200); // Let the new control position reach the display compositor.
        takePreview(inCall?"callLeft":"micLeft");
        if(!inCall)runOnMainSync(()->side.performClick());
        SpaceSwipeInstrument.verifyFill(this,app,inCall?"right":"right,left,right");
        runOnMainSync(()->app.operate.performClick());
        awaitUi(()->app.controlling && !app.chrome,"could not enter pointer control");
        if(inCall){
            runOnMainSync(()->app.root.findViewWithTag("voice:expand").performLongClick());
            awaitUi(()->controls.isShown() && controls.getLeft()>app.root.getWidth()/2 && app.controlling,
                "could not move call while controlling");
            var mute=app.root.findViewWithTag("voice:mute");
            var hangup=app.root.findViewWithTag("voice:hangup");
            if(hangup.getTop()>mute.getBottom()){
                float px=controls.getLeft()+controls.getWidth()*.5f;
                float py=controls.getTop()+(mute.getBottom()+hangup.getTop())*.5f;
                SpaceSwipeInstrument.tapGap(this,app,px,py);
                check(app.link==link && controls.isShown() &&
                    ((android.widget.TextView)mute).getText().equals(Language.tr("恢复麦克风")),
                    "gap tap changed the call");
            }
        }
        SpaceSwipeInstrument.twoFingers(this,app,-1);
        awaitUi(()->original.getBottom()==app.root.getHeight() && original.getRight()==app.root.getWidth()
            && app.z==1 && app.controlling,"two fingers could not reveal lower edge in control");
        SpaceSwipeInstrument.startDrag(this,app);
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        awaitUi(()->!app.controlling && app.chrome && app.live && app.link==link &&
            controls.isShown() && fill.isSelected(),"back should only exit control");
        SpaceSwipeInstrument.expectPointer("cancel");
        runOnMainSync(()->fill.performClick());
        awaitUi(()->Math.abs(original.getLeft()+original.getRight()-app.root.getWidth())<=1 &&
            Math.abs(original.getTop()+original.getBottom()-app.root.getHeight())<=1,"fill did not recenter");
        SpaceSwipeInstrument.twoFingers(this,app,0);
        awaitUi(()->app.z>1.5,"pinch no longer zooms after panning");
        runOnMainSync(()->app.bars(true,false));
        runOnMainSync(()->app.fit.performClick());
        awaitUi(()->app.z==1 && app.fit.isSelected() && !fill.isSelected() && landscapeFit(controls),"fit did not restore the desktop");
    }
    private int micPackets(String origin) throws Exception {
        var request=new okhttp3.Request.Builder().url(origin+"/fixture").build();
        try(var response=Link.HTTP.newCall(request).execute()){
            return Integer.parseInt(response.header("X-Test-Uplink","-1"));
        }
    }
    private void verifyDesktopText() throws Exception {
        check("ranchu".equals(android.os.Build.HARDWARE),"disposable emulator only");
        String origin="http://127.0.0.1:18861";
        if(origin.equals(Pairing.saved(app)))runOnMainSync(()->Pairing.forget(app));
        check(Pairing.saved(app).isEmpty(),"requires empty test pairing");
        runOnMainSync(()->app.connect(origin+"/#"+"T".repeat(32)));
        awaitUi(()->app.live && app.link.canType() && app.hasWindowFocus(),"text capability");
        startInPortrait();
        var link=app.link;
        var surface=app.surface;
        var mode=app.root.findViewWithTag("desktop:touchMode");
        var keyboard=app.root.findViewWithTag("desktop:keyboard");
        runOnMainSync(()->{app.bars(true,false);app.operate.performClick();});
        awaitUi(()->app.controlling && mode.isShown() && keyboard.isShown(),"input tools");
        Thread.sleep(400);
        SpaceSwipeInstrument.scroll(this,app);
        SpaceSwipeInstrument.tap(this,app,surface.getLeft()+surface.getWidth()*.64f,
            surface.getTop()+surface.getHeight()*.48f);
        SpaceSwipeInstrument.expectPointer("click");
        awaitUi(()->app.desktopText.open() && app.desktopText.dialog.getWindow().getDecorView().hasWindowFocus(),
            "field did not open keyboard");
        runOnMainSync(()->{
            var window=app.desktopText.dialog.getWindow();
            check((window.getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE)!=0,"draft exposed");
            var draft=(android.widget.EditText)window.getDecorView().findViewWithTag("desktop:draft");
            var insert=window.getDecorView().findViewWithTag("desktop:insert");
            check(draft.isFocused(),"draft not focused");
            app.startVoice();
            check(app.heldPress==0 && app.desktopText.open(),"voice opened during typing");
            draft.setText("x".repeat(257));
            insert.performClick();
            check(draft.getError()!=null && insert.isEnabled(),"overlong draft");
            draft.setText("你好 Mac 👋");
            insert.performClick();
        });
        SpaceSwipeInstrument.expectPointer("insert");
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus() && app.controlling,"draft not closed");
        check(app.link==link && app.surface==surface && micPackets(origin)==0,"typing changed stream");
        runOnMainSync(mode::performClick);
        Thread.sleep(200);
        SpaceSwipeInstrument.tap(this,app,app.root.getWidth()/2f,app.root.getHeight()/2f);
        SpaceSwipeInstrument.expectPointer("click");
        Thread.sleep(400);
        check(!app.desktopText.open(),"trackpad triggered automatic keyboard");
        runOnMainSync(()->{
            keyboard.performClick();
            check(app.desktopText.open(),"manual keyboard waited for Mac focus");
        });
        awaitUi(()->draftAction("选位置"),"no local draft without focus");
        runOnMainSync(()->{
            draftField().setText("本地草稿");
            draftButton().performClick();
        });
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus(),"cannot reselect");
        Thread.sleep(200);
        SpaceSwipeInstrument.tap(this,app,app.root.getWidth()/2f,app.root.getHeight()/2f);
        SpaceSwipeInstrument.expectPointer("click");
        Thread.sleep(300);
        runOnMainSync(keyboard::performClick);
        awaitUi(()->draftAction("填入"),"new target");
        runOnMainSync(()->{
            check(draftField().getText().toString().equals("本地草稿"),"lost unbound draft");
            draftButton().performClick(); // fixture rejects this edit
        });
        awaitUi(()->draftAction("选位置"),"unconfirmed edit was retried or dismissed");
        runOnMainSync(()->{
            check(draftField().getText().toString().equals("本地草稿"),"lost rejected draft");
            draftButton().performClick();
        });
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus(),"reselect after rejection");
        Thread.sleep(300);
        runOnMainSync(keyboard::performClick);
        awaitUi(()->draftAction("填入"),"manual keyboard");
        runOnMainSync(()->{
            check(draftField().getText().toString().equals("本地草稿"),"lost draft on reselect");
            draftField().setText("你好 Mac 👋");
            draftButton().performClick();
            draftButton().performClick();
        });
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus(),"manual insert not confirmed");
        Thread.sleep(300);
        check(SpaceSwipeInstrument.expectPointer("insert").getInt("count")==2,"duplicate insert");
        runOnMainSync(keyboard::performClick);
        awaitUi(()->draftAction("填入") && draftField().length()==0,"confirmed draft retained");
        runOnMainSync(()->link.fail("test"));
        awaitUi(()->!app.desktopText.open() && !app.controlling,"disconnect retained draft");
    }
    private void verifyDirectTyping() throws Exception {
        check("ranchu".equals(android.os.Build.HARDWARE),"disposable emulator only");
        check(Pairing.saved(app).isEmpty() || Pairing.saved(app).equals("http://127.0.0.1:18861"),
            "requires empty test pairing");
        runOnMainSync(()->{
            if(!Pairing.saved(app).isEmpty())Pairing.forget(app);
            app.connect("http://127.0.0.1:18861/#"+"K".repeat(32));
        });
        awaitUi(()->app.live && app.link.canType() && app.hasWindowFocus(),"live type capability");
        startInPortrait();
        runOnMainSync(()->{app.bars(true,false);app.operate.performClick();});
        awaitUi(()->app.controlling,"control mode");
        Thread.sleep(400);
        var surface=app.surface;
        float y=surface.getTop()+surface.getHeight()*.48f;
        SpaceSwipeInstrument.tap(this,app,surface.getLeft()+surface.getWidth()*.64f,y);
        awaitUi(()->liveEditor()!=null && liveEditor().hasWindowFocus(),"verified focus did not start live typing");
        if(requireIme && android.os.Build.VERSION.SDK_INT>=30){
            awaitUi(()->liveEditor()!=null && liveEditor().getRootWindowInsets()
                .isVisible(android.view.WindowInsets.Type.ime()),"remote IME not visible");
        }
        var connection=new java.util.concurrent.atomic.AtomicReference<android.view.inputmethod.InputConnection>();
        runOnMainSync(()->{
            var e=liveEditor();
            check(e.isFocused(),"missing IME focus");
            check((app.desktopText.dialog.getWindow().getAttributes().flags &
                    android.view.WindowManager.LayoutParams.FLAG_SECURE)!=0,"unprotected live input");
            app.startVoice();
            check(app.heldPress==0,"voice opened during live typing");
            connection.set(e.onCreateInputConnection(new android.view.inputmethod.EditorInfo()));
            connection.get().setComposingText("nihao",1);
        });
        Thread.sleep(180);
        SpaceSwipeInstrument.expectPointer("click");
        runOnMainSync(()->{
            connection.get().commitText("你好 👋",1);
            connection.get().deleteSurroundingText(1,0);
        });
        Thread.sleep(350);
        check(SpaceSwipeInstrument.expectPointer("backspace").getInt("count")==2,"composition or duplicate delivery");
        runOnMainSync(()->connection.get().performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE));
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus(),"done did not dismiss");
        runOnMainSync(()->connection.get().commitText("你好 👋",1));
        Thread.sleep(240);
        check(SpaceSwipeInstrument.expectPointer("backspace").getInt("count")==2,"late IME callback typed");
        SpaceSwipeInstrument.tap(this,app,surface.getLeft()+surface.getWidth()*.41f,y);
        SpaceSwipeInstrument.expectPointer("hint");
        Thread.sleep(200);
        check(!app.desktopText.open(),"a blink authorized direct typing");
        runOnMainSync(()->app.root.findViewWithTag("desktop:keyboard").performClick());
        awaitUi(()->liveEditor()!=null && liveEditor().hasWindowFocus(),"manual window keyboard");
        runOnMainSync(()->{
            var editor=(android.widget.TextView)liveEditor();
            check(Language.tr("当前窗口直输 · 请确认光标，勿输密码").contentEquals(editor.getText()),
                "no window-only warning");
            var input=editor.onCreateInputConnection(new android.view.inputmethod.EditorInfo());
            input.commitText("你好 👋",1);
            input.commitText("reject",1);
            input.commitText("你好 👋",1);
        });
        awaitUi(()->!app.desktopText.open() && app.hasWindowFocus(),"rejection did not close keyboard");
        Thread.sleep(240);
        check(SpaceSwipeInstrument.expectPointer("invalid").getInt("count")==4,"continued after rejection");
        runOnMainSync(()->app.link.fail("test"));
    }
    private android.view.View liveEditor(){
        return !app.desktopText.open()?null:
            app.desktopText.dialog.getWindow().getDecorView().findViewWithTag("desktop:live");
    }
    private android.widget.EditText draftField(){
        return app.desktopText.dialog.getWindow().getDecorView().findViewWithTag("desktop:draft");
    }
    private android.widget.TextView draftButton(){
        return app.desktopText.dialog.getWindow().getDecorView().findViewWithTag("desktop:insert");
    }
    private boolean draftAction(String label){
        return app.desktopText.open() && draftField().hasWindowFocus() && draftButton().isEnabled()
            && draftButton().getText().toString().equals(Language.tr(label));
    }
    private boolean dockedExit(android.view.View bar,boolean exitOnLeft) {
        var exit=app.operate;
        int w=app.root.getWidth(),h=app.root.getHeight();
        return app.controlling && !app.chrome && exit.isShown() && bar.isShown() &&
            exit.getWidth()>=app.dp(44) && exit.getHeight()>=app.dp(44) &&
            Math.abs(exit.getTop()+exit.getBottom()-h)<=app.dp(32) &&
            (exitOnLeft ? exit.getLeft()>=app.dp(8) && exit.getRight()<w/2 && bar.getLeft()>w/2
                        : exit.getRight()<=w-app.dp(8) && exit.getLeft()>w/2 && bar.getRight()<w/2);
    }
    private void interruptTicks(String origin,String scenario) throws Exception {
        var request=new okhttp3.Request.Builder().url(origin+"/fixture/gap/"+scenario)
                .post(okhttp3.RequestBody.create(new byte[0])).build();
        try(var response=Link.HTTP.newCall(request).execute()){
            check(response.code()==204,"recovery fixture");
        }
    }
    private boolean stallVisible(){
        var matches=new java.util.ArrayList<android.view.View>();
        app.root.findViewsWithText(matches,Language.tr("连接中断，正在等待 Mac 响应"),
            android.view.View.FIND_VIEWS_WITH_TEXT);
        return !matches.isEmpty();
    }
    private void verifyRecovery(String origin,Link first,int press,android.view.View mute) throws Exception {
        check(micPackets(origin)>=3,"initial silent microphone");
        interruptTicks(origin,"brief");
        Thread.sleep(800);
        int before=micPackets(origin);
        runOnMainSync(()->check(!stallVisible() && app.link==first && app.heldPress==press,"notice for brief hiccup"));
        interruptTicks(origin,"pause");
        awaitUi(this::stallVisible,"missing heartbeat warning");
        awaitUi(()->!stallVisible() && app.link==first && app.heldPress==press,"original press lost");
        for(int i=0;i<20 && micPackets(origin)<=before+5;i++)Thread.sleep(100);
        check(micPackets(origin)>before+5,"microphone did not resume");
        runOnMainSync(mute::performClick);
        interruptTicks(origin,"disconnect");
        awaitUi(this::stallVisible,"no warning before outage");
        awaitUi(()->app.live && app.link!=first && app.heldPress!=0 &&
                app.root.findViewWithTag("duplex:mute").isEnabled(),"no duplex after reconnect");
        var restored=(android.widget.TextView)app.root.findViewWithTag("duplex:mute");
        runOnMainSync(()->check(restored.getText().equals(Language.tr("开麦")),"mute not preserved"));
        check(micPackets(origin)==0,"muted audio transmitted");
        runOnMainSync(restored::performClick);
        for(int i=0;i<25 && micPackets(origin)<3;i++)Thread.sleep(100);
        check(micPackets(origin)>=3,"unmute after reconnect");
        Link second=app.link;
        interruptTicks(origin,"disconnect");
        awaitUi(()->app.live && app.link!=second && app.heldPress!=0,"active duplex did not rejoin");
        for(int i=0;i<25 && micPackets(origin)<3;i++)Thread.sleep(100);
        check(micPackets(origin)>=3,"active microphone did not resume");
        runOnMainSync(()->app.root.findViewWithTag("duplex:stop").performClick());
        Link third=app.link;
        interruptTicks(origin,"disconnect");
        awaitUi(()->app.live && app.link!=third && app.link.canDuplex(),"video did not rejoin");
        Thread.sleep(500);
        check(app.guideWindow==null && app.heldPress==0 && micPackets(origin)==0,"stop or guide regression");
        runOnMainSync(()->{app.disconnect("test");Pairing.forget(app);});
    }
    private void verifyDuplex() throws Exception {
        check("ranchu".equals(android.os.Build.HARDWARE),"disposable emulator only");
        String origin="http://127.0.0.1:18861";
        if(origin.equals(Pairing.saved(app)))runOnMainSync(()->Pairing.forget(app));
        check(Pairing.saved(app).isEmpty(),"requires empty test pairing");
        runOnMainSync(()->app.connect(origin+"/#"+(recovery?"H":"B").repeat(32)));
        awaitUi(()->app.live && app.talk.isEnabled() && app.link.canDuplex(),"missing duplex capability");
        startInPortrait();
        var link=app.link;
        var surface=app.surface;
        var bar=app.root.findViewWithTag("duplex:bar");
        var mute=(android.widget.TextView)app.root.findViewWithTag("duplex:mute");
        runOnMainSync(()->{
            if(previews)CaptureSettings.apply(app.getWindow(),true);
            app.voiceMode.performClick();
        });
        // Wait for the picker to own focus first. Otherwise the previous activity focus
        // can look like a successful return even before the focus-loss message arrives.
        awaitUi(()->app.voicePicker!=null && app.voicePicker.getListView().hasWindowFocus() &&
            !app.hasWindowFocus() && app.voicePicker.getListView().getChildCount()==3,"voice menu");
        runOnMainSync(()->{
            var choices=app.voicePicker.getListView();
            check(choices.getItemAtPosition(2).equals(Language.tr("双向语音 · Codex")),"duplex choice");
            choices.performItemClick(choices.getChildAt(2),2,choices.getItemIdAtPosition(2));
        });
        awaitUi(()->app.voicePicker==null && app.liveMic && app.hasWindowFocus(),"mode selection failed");
        check(app.heldPress==0 && !bar.isShown() && micPackets(origin)==0,"mode selection opened the mic");
        runOnMainSync(()->app.talk.performClick());
        awaitUi(()->bar.isShown() && mute.isEnabled() && !app.talk.isShown(),"duplex not ready");
        int press=app.heldPress;
        for(int i=0;i<30 && micPackets(origin)<3;i++)Thread.sleep(100);
        if(recovery){verifyRecovery(origin,link,press,mute);return;}
        runOnMainSync(mute::performClick);
        awaitUi(()->mute.getText().equals(Language.tr("开麦")),"mute did not take effect");
        Thread.sleep(150);
        int before=micPackets(origin);
        check(before>=3,"no microphone packets");
        runOnMainSync(()->{app.bars(true,false);app.rotate.performClick();});
        awaitUi(()->app.floating && app.root.getWidth()>app.root.getHeight(),"failed to rotate");
        awaitUi(()->app.hasWindowFocus() && landscapeFit(bar),"landscape duplex layout");
        awaitRotationFocus();
        Thread.sleep(550);
        check(app.heldPress==press && bar.isShown() && mute.getText().equals(Language.tr("开麦")) && micPackets(origin)==before,
            "mute did not retain session");
        runOnMainSync(mute::performClick);
        awaitUi(()->mute.getText().equals(Language.tr("静音")),"could not resume");
        for(int i=0;i<30 && micPackets(origin)==before;i++)Thread.sleep(100);
        check(micPackets(origin)>before,"no microphone packets after resume");
        SpaceSwipeInstrument.verifyFill(this,app,"right");
        runOnMainSync(()->{app.bars(true,false);app.operate.performClick();});
        awaitUi(()->dockedExit(bar,true),"exit should float opposite duplex");
        check(!app.root.findViewWithTag("desktop:keyboard").isShown() && !app.textAllowed(),
            "keyboard must be unavailable during duplex");
        var swap=app.root.findViewWithTag("duplex:state");
        runOnMainSync(swap::performClick);
        awaitUi(()->dockedExit(bar,false) && app.heldPress==press,"exit did not follow duplex swap");
        SpaceSwipeInstrument.tapGap(this,app,app.operate.getX()+app.operate.getWidth()/2f,
            app.operate.getY()+app.operate.getHeight()/2f);
        awaitUi(()->!app.controlling && app.chrome && app.bottom.isShown() && app.operate.isShown() &&
            app.operate.getTop()>bar.getBottom() && app.heldPress==press,"exit did not restore toolbar");
        runOnMainSync(()->{swap.performClick();app.operate.performClick();});
        awaitUi(()->app.controlling && app.heldPress==press,"pointer stopped duplex");
        SpaceSwipeInstrument.startDrag(this,app);
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        awaitUi(()->!app.controlling && bar.isShown() && app.heldPress==press,"lost audio exiting pointer");
        takePreview("duplex");
        runOnMainSync(()->app.root.findViewWithTag("duplex:stop").performClick());
        awaitUi(()->app.heldPress==0 && !bar.isShown() && app.talk.isShown() && app.link==link
            && app.surface==surface,"stopping audio dropped desktop");
        Thread.sleep(350);
        runOnMainSync(()->app.talk.performClick());
        awaitUi(()->app.heldPress>press && bar.isShown() && mute.isEnabled(),"duplex reconnect");
        runOnMainSync(()->link.fail("test"));
        awaitUi(()->app.offline!=null && app.heldPress==0 && !bar.isShown(),"disconnect leaked duplex");
        runOnMainSync(()->{app.returnHome.performClick();Pairing.forget(app);});
    }
    private void verifyDesktopVoice() throws Exception {
        check("ranchu".equals(android.os.Build.HARDWARE),"disposable emulator only");
        String origin="http://127.0.0.1:18861";
        if(origin.equals(Pairing.saved(app)))runOnMainSync(()->Pairing.forget(app));
        check(Pairing.saved(app).isEmpty(),"requires empty test pairing");
        runOnMainSync(()->app.connect(origin+"/#"+"P".repeat(32)));
        awaitUi(()->app.live && app.talk.isEnabled(),"no desktop frame");
        startInPortrait();
        Link link=app.link;
        var surface=app.surface;
        runOnMainSync(()->{
            app.capture.save(false,true,false);
            CaptureSettings.apply(app.getWindow(),true);
            app.root.findViewWithTag("desktop:codex").performClick();
            app.root.findViewWithTag("voice:project").performClick();
        });
        awaitUi(()->secure() && app.root.findViewWithTag("voice:history").isShown(),"project privacy");
        runOnMainSync(()->app.root.findViewWithTag("voice:collapse").performClick());
        awaitUi(()->!secure() && app.talk.isShown(),"desktop not restored");
        for(int attempt=0;attempt<2;attempt++){
            runOnMainSync(()->{
                app.root.findViewWithTag("desktop:codex").performClick();
                app.root.findViewWithTag("voice:dial").performClick();
            });
            awaitUi(()->app.root.findViewWithTag("voice:mute")!=null &&
                app.root.findViewWithTag("voice:collapse").isShown() &&
                app.root.findViewWithTag("voice:liveMute").isEnabled(),"call not ready");
            runOnMainSync(()->app.root.findViewWithTag("voice:collapse").performClick());
            awaitUi(()->app.root.findViewWithTag("voice:bar").isShown() && !app.talk.isShown(),"missing minimized controls");
            runOnMainSync(()->{
                app.startVoice();
                app.root.findViewWithTag("voice:mute").performClick();
            });
            Thread.sleep(750);
            awaitUi(()->app.heldPress==0 && app.live && app.link==link && app.surface==surface &&
                surface.isShown() && !app.voiceMode.isEnabled() &&
                ((android.widget.TextView)app.root.findViewWithTag("voice:mute")).getText()
                    .equals(Language.tr("恢复麦克风")),"lost desktop or overlapping microphones");
            runOnMainSync(()->app.root.findViewWithTag("voice:expand").performClick());
            awaitUi(()->app.root.findViewWithTag("voice:panel").isShown() &&
                !app.root.findViewWithTag("voice:bar").isShown(),"expand failed");
            runOnMainSync(()->app.root.findViewWithTag("voice:collapse").performClick());
            if(attempt==0){
                runOnMainSync(()->app.root.findViewWithTag("voice:hangup").performClick());
                awaitUi(()->app.link==link && app.live && app.talk.isShown() && app.voiceMode.isEnabled()
                    && app.root.findViewWithTag("voice:panel")==null,"hangup disconnected desktop");
            }
        }
        runOnMainSync(()->app.rotate.performClick());
        var bar=app.root.findViewWithTag("voice:bar");
        awaitUi(()->app.floating && app.link==link && landscapeFit(bar),"landscape call controls should float at the edge");
        awaitRotationFocus();
        waitForIdleSync();
        takePreview("call");
        runOnMainSync(()->app.bars(true,false));
        waitForIdleSync();
        check(bar.getTop()>app.top.getBottom() && bar.getBottom()<app.operate.getTop(),"call controls cover toolbar");
        verifyFill(bar,true);
        runOnMainSync(()->app.root.findViewWithTag("voice:mute").performClick());
        awaitUi(()->app.link==link && bar.isShown() && ((android.widget.TextView)app.root.findViewWithTag("voice:mute"))
            .getText().equals(Language.tr("静音")),"could not unmute after fitting");
        runOnMainSync(()->app.root.findViewWithTag("desktop:fill").performClick());
        awaitUi(()->surface.getWidth()>=app.root.getWidth() && surface.getHeight()>=app.root.getHeight(),"call fill");
        runOnMainSync(()->app.rotate.performClick());
        awaitUi(()->!app.wide() && !app.fill.isShown() && app.link==link && app.surface==surface &&
            bar.isShown() && bar.getWidth()>bar.getHeight() && surface.getBottom()<bar.getTop() &&
            surface.getLeft()>=0 && surface.getRight()<=app.root.getWidth(),"portrait call did not restore uncropped video");
        runOnMainSync(()->link.fail("test"));
        awaitUi(()->app.offline!=null && app.root.findViewWithTag("voice:bar")==null &&
            app.root.findViewWithTag("voice:panel")==null,"desktop loss left call active");
        runOnMainSync(()->{app.returnHome.performClick();Pairing.forget(app);app.capture.save(false,false,false);});
    }

    private void verifyPlayer() throws Exception {
        check("ranchu".equals(android.os.Build.HARDWARE) || android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"),"emulator only");
        if("http://127.0.0.1:18861".equals(Pairing.saved(app)))
            runOnMainSync(()->{Pairing.forget(app);app.showHome("");});
        check(Pairing.saved(app).isEmpty(),"use a fresh emulator without a saved host");
        try(var file=app.getAssets().open("guide/steps.json");
            var scanner=new java.util.Scanner(file,"UTF-8")){
            var steps=new org.json.JSONArray(scanner.useDelimiter("\\A").next());
            check(steps.length()==9,"offline guide");
            for(int i=0;i<steps.length();i++){
                String name=steps.getJSONObject(i).getString("image");
                try(var image=app.getAssets().open("guide/"+name+".png")){
                    var bounds=new android.graphics.BitmapFactory.Options();
                    bounds.inJustDecodeBounds=true;
                    android.graphics.BitmapFactory.decodeStream(image,null,bounds);
                    check(bounds.outWidth>0 && bounds.outHeight>0,"guide picture "+name);
                }
            }
        }
        runOnMainSync(()->app.capture.save(false,true,false));
        CaptureSettings saved=new CaptureSettings(app);
        check(saved.allowed(CaptureSettings.Page.DESKTOP) && !saved.allowed(CaptureSettings.Page.HOME)
            && !saved.allowed(CaptureSettings.Page.LOGIN),"independent capture preferences");
        String code="/#"+"P".repeat(32);
        android.view.View landing=app.landing;
        runOnMainSync(()->app.connect("http://127.0.0.1:18862"+code));
        awaitUi(()->!app.connecting && app.link==null,"offline timeout");
        check(app.landing==landing && landing.isShown() && !app.live,"offline player flash");
        runOnMainSync(()->app.connect("http://127.0.0.1:18861"+code));
        awaitUi(()->app.live && app.talk.isEnabled(),"no decoded frame");
        startInPortrait();
        check(!secure(),"desktop capture permission");
        awaitUi(()->app.surface.getHeight()>0 && app.surface.getBottom()<app.talk.getTop(),"mic covered portrait desktop");
        awaitUi(()->app.talk.isShown() && app.talk.getWidth()>0,"voice button in portrait");
        check(Math.abs(app.talk.getX()+app.talk.getWidth()/2f-app.root.getWidth()/2f)<3,"portrait center");
        runOnMainSync(()->{
            app.selectVoiceMode(1);
            check(!app.liveMic && app.heldPress==0,"meter cannot start live audio");
            app.clearIssue();
            app.audio="blackhole";app.selectVoiceMode(1);
            check(app.liveMic && app.heldPress==0,"select live mode muted");
            app.selectVoiceMode(0);app.audio="meter";app.styleTalk();
            check(!app.liveMic && app.heldPress==0,"switch back muted");
        });
        takePreview("portrait");
        SpaceSwipeInstrument.verify(this, app);
        runOnMainSync(()->app.rotate.performClick());
        awaitUi(()->app.floating && !app.chrome && app.talk.isShown() && !app.top.isShown()
            && !app.bottom.isShown() && app.talk.getWidth()>0,"landscape controls");
        awaitUi(()->landscapeFit(app.talk),"landscape microphone must float without reserving a row");
        waitForIdleSync();
        awaitRotationFocus();
        final int videoHeight=app.surface.getHeight();
        runOnMainSync(()->{
            app.heldPress=17;
            app.styleTalk();
            check(landscapeFit(app.talk),"active mic shrank video");
            app.new Listener(app.screenId).status("meter",30,16384,true);
        });
        awaitUi(()->app.talk.getText().toString().contains("%"),"level missing from meter button");
        runOnMainSync(()->{
            app.release();
            check(app.surface.getHeight()==videoHeight,"video moved on mute");
        });
        runOnMainSync(()->app.bars(true,false));
        awaitUi(()->app.bottom.isShown() && app.bottom.getRight()<app.operate.getLeft()
            && app.talk.getBottom()<app.operate.getTop(),"toolbar covers talk");
        runOnMainSync(()->app.bars(false,false));
        awaitUi(()->app.talk.isShown() && !app.chrome,"talk hidden with HUD");
        runOnMainSync(()->app.bars(true,false));
        waitForIdleSync();
        takePreview("wide");
        verifyFill(app.talk,false);
        var original=app.surface;
        runOnMainSync(()->app.link.fail("网络超时"));
        awaitUi(()->app.offline!=null && app.reconnectButton.isShown(),"missing reconnect");
        check(!app.liveMic && app.heldPress==0,"no mic left open");
        check(!secure(),"pause keeps desktop preference");
        runOnMainSync(()->app.connectionIssue.performClick());
        awaitUi(()->app.guideWindow!=null && app.guideWindow.isShowing() &&
            app.guideWindow.getWindow().getDecorView().findViewWithTag("guide:offline")!=null,
            "connection error did not open offline help");
        runOnMainSync(()->app.guideWindow.dismiss());
        awaitUi(()->app.guideWindow==null && app.offline!=null && app.surface==original,"help lost paused desktop");
        check(app.wide() && app.link==null && app.heldPress==0 && !app.controlling
            && app.surface==original && original.isShown() && !app.landing.isShown(),"player lost on interruption");
        runOnMainSync(()->app.reconnectButton.performClick());
        awaitUi(()->app.offline==null && app.live && app.talk.isEnabled(),"in-place resume");
        check(app.wide() && app.surface==original && app.floating,"landscape lost after retry");
        runOnMainSync(()->app.link.fail("网络超时"));
        awaitUi(()->app.offline!=null && app.returnHome.isShown(),"second interruption");
        runOnMainSync(()->app.returnHome.performClick());
        awaitUi(()->!app.live && !app.wide() && app.landing.isShown(),"exit frozen player");
        check(secure(),"protect paired home");
        runOnMainSync(()->{app.capture.save(true,false,false);app.connect(null);});
        awaitUi(()->app.live,"resume from home");
        check(secure(),"protect desktop independently");
        runOnMainSync(()->app.disconnect("test"));
        awaitUi(()->!app.live && !app.wide() && app.landing.isShown(),"portrait after disconnect");
        check(!secure(),"allow paired home");
        runOnMainSync(()->app.capture.save(false,false,false));
        runOnMainSync(()->{Pairing.forget(app);app.showHome("");});
        check(Pairing.prefs(app).edit().commit(),"wait for test pairing cleanup");
    }
    private void verifyDirectPairing(){
        String token="x".repeat(32);
        String pin="a1".repeat(32);
        for(String addr:new String[]{"100.64.0.1","100.127.255.254"}){
            String link="https://"+addr+":8443/#"+token;
            Pairing direct=new Pairing(app,link+"."+pin);
            check(direct.headscale() && direct.pin.equals(pin),"direct pin");
            check(RemoteLogin.host(direct.origin,true)==null,"direct login stays disabled");
            try {new Pairing(app,link);throw new AssertionError("missing fingerprint");}
            catch(IllegalArgumentException expected){}
        }
        for(String addr:new String[]{"100.63.255.255","100.128.0.1","100.064.0.2","203.0.113.10","127.0.0.1"}){
            check(!LanIdentity.isPrivateHost(addr),"invalid pinned address");
        }
        check(!new Pairing(app,"https://192.168.0.2:8443/#"+token+"."+pin).headscale(),"LAN mode");
    }
    @Override public void onStart(){
        Bundle result=new Bundle();
        try {
            if(voiceProject){
                VoiceProjectInstrument.verify(this);
                result.putString("voiceProject","PASS default read-only, project consent, progress, malformed input and cancellation");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(playback){
                result.putString("playback",VoicePlaybackInstrument.run());
                finish(Activity.RESULT_OK,result);
                return;
            }
            Intent start=new Intent(getTargetContext(),MainActivity.class);
            start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app=(MainActivity)startActivitySync(start);
            if(vault){
                LoginVaultInstrument.verify(this,app);
                result.putString("login","PASS biometric signature, encrypted login, account only, clear and unpair");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(liveTyping){
                verifyDirectTyping();
                result.putString("typing","PASS composition, live type, delete, done, hint, window warning and rejection");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(desktopText){
                verifyDesktopText();
                result.putString("desktopText","PASS scroll, manual draft, reselect, rejected and confirmed insert, trackpad, voice exclusion and disconnect");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(duplex){
                verifyDuplex();
                if(recovery)result.putString("recovery","PASS short gap, warning, voice resume, reconnect, mute and stop");
                else result.putString("duplex","PASS two-way audio, rotate, mute, resume, space, vertical scroll, pointer, stop, reconnect, disconnect");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(desktopVoice){
                verifyDesktopVoice();
                result.putString("desktopVoice","PASS desktop preserved, secure projects, mute, hangup, landscape fit/fill, swipe during call, disconnect");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(mic){
                OfflineSpeechTest.verifyButton(this,app);
                result.putString("mic","PASS offline voice button, start, cancel, page change and silence timeout");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(asr){
                result.putString("asr",OfflineSpeechTest.verify(app,fixtures));
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(loopback){
                ToolsLoopback.verify(this,app);
                result.putString("loopback","PASS enrollment, status, processes, resume, shared folder and byte-checked file transfer");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if(pilot){
                PilotInstrument.verify(this, app);
                result.putString("pilot","PASS desktop and standalone tools, processes, clipboard, shortcuts, Chinese commands, stale replies");
                finish(Activity.RESULT_OK,result);
                return;
            }
            verifyDirectPairing();
            if(player){
                verifyPlayer();
                result.putString("player","PASS capture preferences, direct pairing, desktop swipes, floating voice, mode switch, freeze, reconnect, exit");
                finish(Activity.RESULT_OK,result);
                return;
            }
            String initial=Language.selection(app);
            try {
                for(String language:new String[]{"en","zh"}){
                    runOnMainSync(()->Language.select(app,language));
                    String label=language.equals("en")?"Scan QR Code":"扫描配对码";
                    check(label.equals(Language.tr("扫描配对码")),"native locale");
                    check("pair".equals(Language.guideTopic(Language.tr("无效的配对链接"),null)),"pair lookup");
                    check("sound".equals(Language.guideTopic(Language.tr("语音已暂停，请检查连接和麦克风权限。"),null)),"mic lookup");
                    runOnMainSync(()->{
                        app.confirmHost("invalid");
                        app.help.performClick();
                    });
                    awaitUi(()->app.guideWindow!=null && app.guideWindow.getWindow().getDecorView()
                        .findViewWithTag("guide:pair")!=null,"pairing guide not focused");
                    runOnMainSync(()->app.guideWindow.dismiss());
                    awaitUi(()->app.guideWindow==null,"guide did not dismiss");
                    verify();
                }
            } finally {runOnMainSync(()->Language.select(app,initial));}
            result.putString("login","PASS both languages, ARD-only, simulated desktop, direct input, return, handoff, teardown"+
                (requireIme && android.os.Build.VERSION.SDK_INT>=30 ? ", visible keyboard" : ""));
            finish(Activity.RESULT_OK,result);
        }catch(Throwable t){
            if(t instanceof java.util.concurrent.ExecutionException && t.getCause()!=null)t=t.getCause();
            dispose();
            String detail=t instanceof AssertionError?t.getMessage():t.getClass().getSimpleName();
            if(vault)for(var frame:t.getStackTrace()){
                if(frame.getClassName().contains(".LoginVault")){
                    detail+=" "+frame.getFileName()+"#"+frame.getLineNumber();
                    break;
                }
            }
            result.putString("login","FAIL "+detail);
            finish(Activity.RESULT_CANCELED,result);
        }
    }
}
