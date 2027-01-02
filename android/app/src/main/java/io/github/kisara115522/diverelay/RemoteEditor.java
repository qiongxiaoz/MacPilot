package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.os.Build;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;

/** An empty input client. Only the IME's composing span lives locally. */
final class RemoteEditor extends TextView {
    interface Events {
        boolean edit(String text); // null is a single backspace
        void done();
    }
    private final Events events;
    private boolean imeShown,active=true;
    private Connection current;

    RemoteEditor(MainActivity app,boolean window,Events events){
        super(app);
        this.events=events;
        setTag("desktop:live");
        setText(window?tr("当前窗口直输 · 请确认光标，勿输密码"):tr("远程键盘 · 回车收起"));
        setTextColor(window?0xffffcd85:MainActivity.MINT);
        setTextSize(13);
        setFocusableInTouchMode(true);
        setSaveEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        if(Build.VERSION.SDK_INT>=30)setOnApplyWindowInsetsListener((v,insets)->{
            boolean shown=insets.isVisible(WindowInsets.Type.ime());
            if(active && imeShown && !shown)events.done();
            imeShown=shown;
            return insets;
        });
    }
    @Override public boolean onCheckIsTextEditor(){return active;}
    @Override public InputConnection onCreateInputConnection(EditorInfo info){
        if(!active)return null;
        info.inputType=InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions=EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_FULLSCREEN|
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE;
        info.initialSelStart=info.initialSelEnd=0;
        if(current!=null)current.clear();
        return current=new Connection();
    }
    void stop(){
        active=false;
        if(current!=null)current.clear();
        current=null;
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(active && !focus)events.done();
    }
    @Override public boolean onKeyPreIme(int code,KeyEvent event){
        if(active && code==KeyEvent.KEYCODE_BACK){
            if(event.getAction()==KeyEvent.ACTION_UP)events.done();
            return true;
        }
        return super.onKeyPreIme(code,event);
    }
    @Override public boolean onKeyDown(int code,KeyEvent event){
        return current!=null && current.key(event) || super.onKeyDown(code,event);
    }
    private final class Connection extends BaseInputConnection {
        Connection(){super(RemoteEditor.this,true);}
        boolean ready(){return active && current==this && hasWindowFocus() && isFocused();}
        void clear(){getEditable().clear();getEditable().clearSpans();}
        @Override public void closeConnection(){
            clear();
            if(current==this)current=null;
            super.closeConnection();
        }
        @Override public boolean commitText(CharSequence value,int cursor){
            if(!ready() || value==null)return false;
            String text=value.toString();
            clear();
            if("\n".equals(text) || "\r".equals(text)){events.done();return true;}
            return text.isEmpty() || events.edit(text);
        }
        @Override public boolean finishComposingText(){
            // Called also on cancellation and IME switches. Never commit a partial candidate.
            clear();
            return true;
        }
        @Override public boolean deleteSurroundingText(int before,int after){
            if(!ready() || before!=1 || after!=0)return false;
            int n=getEditable().length();
            if(n==0)return events.edit(null);
            getEditable().delete(Character.offsetByCodePoints(getEditable(),n,-1),n);
            return true;
        }
        @Override public boolean deleteSurroundingTextInCodePoints(int before,int after){
            return deleteSurroundingText(before,after);
        }
        @Override public boolean performEditorAction(int action){
            if(!ready())return false;
            events.done();
            return true;
        }
        @Override public boolean sendKeyEvent(KeyEvent event){
            return event.getAction()==KeyEvent.ACTION_UP || key(event);
        }
        boolean key(KeyEvent event){
            if(!ready() || event.getAction()!=KeyEvent.ACTION_DOWN ||
                    event.isCtrlPressed() || event.isMetaPressed() || event.isAltPressed())return false;
            switch(event.getKeyCode()){
                case KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_NUMPAD_ENTER -> {events.done();return true;}
                case KeyEvent.KEYCODE_DEL -> {return deleteSurroundingText(1,0);}
                default -> {
                    int code=event.getUnicodeChar();
                    return code>=32 && Character.isValidCodePoint(code) &&
                        commitText(new String(Character.toChars(code)),1);
                }
            }
        }
    }
}
