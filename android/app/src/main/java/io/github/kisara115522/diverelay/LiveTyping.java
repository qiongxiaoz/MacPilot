package io.github.kisara115522.diverelay;

import java.util.ArrayDeque;

/** One foreground keyboard. A successful reply authorizes exactly the next edit. */
final class LiveTyping {
    interface Wire { int send(String action,String token,String text); }
    private record Edit(String text,long when) {}
    private final ArrayDeque<Edit> queue=new ArrayDeque<>();
    private final Wire wire;
    final boolean window;
    private String token;
    private int pending;

    LiveTyping(String token,boolean window,Wire wire){
        this.token=token;
        this.window=window;
        this.wire=wire;
    }
    int pending(){return pending;}
    boolean type(String text,long now){
        if(text==null || text.isEmpty() || text.length()>512 || text.codePointCount(0,text.length())>256 ||
                text.codePoints().anyMatch(c->Character.isISOControl(c) || c==0x2028 || c==0x2029 ||
                        (c>=0xd800 && c<=0xdfff) || (c>=0xf700 && c<=0xf8ff)))return stop();
        return offer(new Edit(text,now));
    }
    boolean backspace(long now){return offer(new Edit(null,now));}
    private boolean offer(Edit edit){
        if(token==null || queue.size()>=16)return stop();
        queue.addLast(edit);
        return pending!=0 || next(edit.when);
    }
    private boolean next(long now){
        Edit edit=queue.poll();
        if(edit==null)return true;
        if(now-edit.when>1500)return stop();
        pending=wire.send(edit.text==null?"backspace":"type",token,edit.text);
        return pending>0 || stop();
    }
    boolean ack(String fresh,boolean window,long now){
        if(pending==0 || fresh==null || !fresh.matches("[0-9a-f]{32}") ||
                fresh.equals(token) || this.window!=window)return stop();
        pending=0;
        token=fresh;
        return next(now);
    }
    private boolean stop(){end();return false;}
    void end(){
        String old=token;
        token=null;
        pending=0;
        queue.clear();
        if(old!=null)wire.send("end",old,null);
    }
}
