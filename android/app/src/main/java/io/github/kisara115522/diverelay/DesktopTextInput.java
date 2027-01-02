package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import static io.github.kisara115522.diverelay.MainActivity.*;

import android.app.Dialog;
import android.graphics.Color;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The draft can outlive a rejected target, never the current control session. */
final class DesktopTextInput {
    private final MainActivity app;
    private Link owner;
    private int pending;
    private boolean autoProbe;
    private LiveTyping live;
    private RemoteEditor editor;
    private String token;
    private String draft="";
    private EditText field;
    private TextView fill,notice;
    Dialog dialog;
    private final Runnable probe=()->focus(true);
    private final Runnable timeout=this::timedOut;

    DesktopTextInput(MainActivity app){this.app=app;}
    boolean open(){return dialog!=null;}

    private boolean available(){
        return owner!=null && owner==app.link && app.textAllowed() && owner.canType();
    }
    void refresh(){
        if(owner!=null && (!available() || (live!=null && !owner.liveTyping())))close();
    }
    void close(){
        draft="";
        resetTarget();
    }
    // A tap or scroll while choosing a new caret invalidates only the probe.
    void cancelProbe(){
        if(!open())resetTarget();
    }
    private void resetTarget(){
        if(editor!=null)editor.stop();
        editor=null;
        if(live!=null)live.end();
        live=null;
        app.ui.removeCallbacks(probe);
        app.ui.removeCallbacks(timeout);
        pending=0;
        if(draft.isEmpty())owner=null;
        token=null;
        Dialog old=dialog;
        dialog=null;
        field=null;
        fill=notice=null;
        if(old!=null)old.dismiss();
    }
    void afterClick(){
        cancelProbe();
        if(!app.textAllowed() || !app.link.canType())return;
        owner=app.link;
        // Let the posted mouse-up and Electron's focus event reach the Mac first.
        app.ui.postDelayed(probe,160);
    }
    void manual(){
        if(open() || !app.textAllowed() || !app.hasWindowFocus())return;
        // A direct tap may still be waiting for focus. The Mac accepts only
        // one outstanding probe. Open now and bind its answer to this sheet.
        if(pending!=0 && available() && !owner.liveTyping()){compose();return;}
        cancelProbe();
        if(!app.link.canType()){
            app.toast(tr("请先停止语音，并在 MacPilot 的 Mac 端设置中开启「允许远程键盘输入」。"));
            return;
        }
        owner=app.link;
        focus(false);
    }
    private void focus(boolean auto){
        if(!available()){close();return;}
        if(!app.hasWindowFocus()){cancelProbe();return;}
        autoProbe=auto;
        pending=owner.focusText(auto);
        if(!auto && !owner.liveTyping())compose();
        if(pending==0){timedOut();return;}
        app.ui.postDelayed(timeout,2600);
    }
    private void timedOut(){
        if(live!=null){interrupted();return;}
        pending=0;
        if(!autoProbe && !open())app.toast(tr("请等画面稳定后再试。"));
        if(open())unbound(token!=null);
        else cancelProbe();
    }
    private void unbound(boolean attempted){
        token=null;
        field.setEnabled(true);
        fill.setText(tr("选位置"));
        fill.setEnabled(true);
        fill.setAlpha(1);
        notice.setText(attempted?tr("未确认填入，请先检查 Mac 画面，避免重复。"):
            tr("未识别到光标。可先打字，再点「选位置」选择 Mac 上的普通输入框。"));
        notice.setVisibility(View.VISIBLE);
    }
    void response(Link.TextReply reply){
        if(reply.id()<=0 || reply.id()!=pending)return;
        app.ui.removeCallbacks(timeout);
        pending=0;
        if(!available()){close();return;}
        String focus=reply.token();
        if(live!=null){
            if(!reply.ok() || !reply.live() || editor==null || !editor.hasWindowFocus() ||
                    !live.ack(focus,reply.window(),Link.now())){interrupted();return;}
            trackEdit();
        }else if(token!=null){
            if(reply.ok() && !reply.live())close();
            else unbound(true);
        }else if(reply.live()){
            if(!reply.ok() || !owner.liveTyping() || !owner.currentFrame() || open() || !app.hasWindowFocus() ||
                    !focus.matches("[0-9a-f]{32}") || (autoProbe && reply.window())){close();return;}
            live=new LiveTyping(focus,reply.window(),owner::editText);
            liveSheet();
        }else if(reply.ok() && focus.matches("[0-9a-f]{32}") && (open() || app.hasWindowFocus())){
            token=focus;
            if(!open())compose();
            fill.setEnabled(true);
            fill.setAlpha(1);
        }else if(open())unbound(false);
        else {
            if(app.hasWindowFocus() && owner.currentFrame()){
                if(autoProbe && reply.hint())app.toast(tr("检测到光标，确认位置后点「远程键盘」"));
                if(!autoProbe)app.toast(tr("请先点 Mac 普通输入框，确认光标后再点「远程键盘」。"));
            }
            cancelProbe();
        }
    }
    private void trackEdit(){
        int next=live.pending();
        if(next!=0 && next!=pending)app.ui.postDelayed(timeout,2600);
        pending=next;
    }
    private void interrupted(){
        close();
        app.toast(tr("直输已停止，请检查 Mac 画面后再试。"));
    }
    private void liveSheet(){
        app.cancelPointer();
        Dialog sheet=new Dialog(app);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout row=app.box(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(DARK);
        row.setPadding(app.dp(12),0,app.dp(6),0);
        editor=new RemoteEditor(app,live.window,new RemoteEditor.Events(){
            public boolean edit(String text){
                if(dialog!=sheet || live==null)return false;
                if(!available() || !owner.liveTyping() ||
                        !(text==null?live.backspace(Link.now()):live.type(text,Link.now()))){
                    interrupted();
                    return false;
                }
                trackEdit();
                return true;
            }
            public void done(){if(dialog==sheet)close();}
        });
        row.addView(editor,new LinearLayout.LayoutParams(0,WRAP,1));
        row.addView(app.button(tr("收起键盘"),false,v->close()),new LinearLayout.LayoutParams(WRAP,app.dp(46)));
        sheet.setContentView(row);
        sheet.setOnDismissListener(d->{if(dialog==sheet){dialog=null;close();}});
        showKeyboard(sheet,editor);
    }
    private void compose(){
        app.cancelPointer();
        Dialog sheet=new Dialog(app);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout content=app.box(true);
        content.setBackgroundColor(DARK);
        notice=app.text("",13,WHITE,false);
        notice.setPadding(app.dp(12),app.dp(8),app.dp(12),0);
        notice.setVisibility(View.GONE);
        content.addView(notice);
        LinearLayout row=app.box(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(app.dp(8),app.dp(6),app.dp(8),app.dp(6));
        row.setBackgroundColor(DARK);
        var cancel=app.button(tr("取消"),false,v->close());
        row.addView(cancel);
        EditText editor=new EditText(app);
        field=editor;
        field.setTag("desktop:draft");
        field.setHint(tr("输入到 Mac"));
        field.setTextColor(WHITE);
        field.setHintTextColor(DIM);
        field.setTextSize(16);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT);
        field.setText(draft);
        field.setSelection(field.length());
        draft="";
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|
                            EditorInfo.IME_FLAG_NO_FULLSCREEN|EditorInfo.IME_ACTION_DONE);
        row.addView(field,new LinearLayout.LayoutParams(0,app.dp(50),1));
        fill=app.button(tr("填入"),true,v->{
            if(dialog!=sheet || pending!=0 || !field.hasWindowFocus())return;
            if(!available()){close();return;}
            if(token==null){
                draft=field.getText().toString();
                resetTarget();
                app.toast(tr("点选 Mac 输入框，必要时再点「远程键盘」。"));
                return;
            }
            String value=field.getText().toString();
            if(value.isBlank() || value.codePointCount(0,value.length())>256 ||
                    value.codePoints().anyMatch(c->Character.isISOControl(c) || c==0x2028 || c==0x2029 ||
                        (c>=0xd800 && c<=0xdfff))){
                field.setError(tr("请输入一行文字，最多 256 个字符。"));
                return;
            }
            pending=owner.editText("insert",token,value);
            if(pending==0){app.toast(tr("请等画面稳定后再试。"));return;}
            v.setEnabled(false);
            field.setEnabled(false);
            app.ui.postDelayed(timeout,2600);
        });
        fill.setTag("desktop:insert");
        fill.setEnabled(token!=null);
        fill.setAlpha(token==null?.5f:1);
        row.addView(fill);
        content.addView(row,new LinearLayout.LayoutParams(MATCH,WRAP));
        sheet.setContentView(content);
        sheet.setOnDismissListener(d->{
            editor.getText().clear();
            if(dialog==sheet){dialog=null;close();}
        });
        showKeyboard(sheet,editor);
    }
    private void showKeyboard(Dialog sheet,View editor){
        Window window=sheet.getWindow();
        CaptureSettings.apply(window,false);
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog=sheet;
        editor.requestFocus();
        sheet.show();
        window.setLayout(Math.min(app.root.getWidth(),app.dp(720)),WRAP);
        editor.post(()->{
            if(dialog==sheet)app.getSystemService(InputMethodManager.class).showSoftInput(editor,0);
        });
    }
}
