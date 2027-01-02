package io.github.kisara115522.diverelay;

import java.util.ArrayList;
import java.util.List;

public final class LiveTypingTest {
    public static void main(String[] args) {
        String first="a".repeat(32),second="b".repeat(32),third="c".repeat(32);
        var sent=new ArrayList<String>();
        LiveTyping.Wire wire=(action,token,text)->{
            sent.add(action+" "+token+" "+text);
            return sent.size();
        };
        var keys=new LiveTyping(first,false,wire);
        assert keys.type("你好 👋",1) && keys.backspace(2);
        assert sent.equals(List.of("type "+first+" 你好 👋"));
        assert keys.pending()==1;
        assert keys.ack(second,false,72) && keys.pending()==2;
        assert sent.get(1).equals("backspace "+second+" null");
        assert keys.ack(third,false,104) && keys.pending()==0;
        keys.end();
        assert sent.get(2).equals("end "+third+" null");
        assert !keys.type("stop",105) && sent.size()==3;
        for (String bad:new String[]{"\n","hello\r","\u2029","\u0080","\ud800","\uf700","a".repeat(257)}){
            sent.clear();
            keys=new LiveTyping(first,false,wire);
            assert !keys.type(bad,1);
            assert sent.stream().noneMatch(s->s.startsWith("type "));
        }
        for(int mode=0;mode<4;mode++){
            sent.clear();
            keys=new LiveTyping(first,true,wire);
            assert keys.type(" ",1) && keys.type("late",5);
            boolean accepted=switch(mode){
                case 0 -> keys.ack(first,true,100);
                case 1 -> keys.ack(second,false,100);
                case 2 -> keys.ack("",true,100);
                default -> keys.ack(second,true,3000);
            };
            assert !accepted;
            assert !keys.type("stopped",3100) && !keys.ack(third,true,3101);
            assert sent.stream().noneMatch(s->s.endsWith("late"));
        }
        sent.clear();
        keys=new LiveTyping(first,true,wire);
        for(int i=0;i<32;i++)if(!keys.backspace(i))break;
        assert !keys.backspace(33) && keys.pending()==0;
        assert sent.stream().filter(s->s.startsWith("backspace ")).count()==1;
    }
}
