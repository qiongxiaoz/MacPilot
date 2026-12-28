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

/** One local draft bound to a single verified editor on a single desktop link. */
final class DesktopTextInput {
    private final MainActivity app;
    private Link owner;
    private int pending;
    private boolean automatic;
    private String token;
    Dialog dialog;
    private final Runnable probe=()->focus(true);
    private final Runnable timeout=this::timedOut;

    DesktopTextInput(MainActivity app){this.app=app;}
    boolean open(){return dialog!=null;}

    private boolean available(){
        return owner!=null && owner==app.link && app.textAllowed() && owner.canType();
    }
    void refresh(){
        if(owner!=null && !available())close();
    }
    void close(){
        app.ui.removeCallbacks(probe);
        app.ui.removeCallbacks(timeout);
        pending=0;
        owner=null;
        token=null;
        Dialog old=dialog;
        dialog=null;
        if(old!=null)old.dismiss();
    }
    void afterClick(){
        close();
        if(!app.textAllowed() || !app.link.canType())return;
        owner=app.link;
        // Let the posted mouse-up and Electron's focus event reach the Mac first.
        app.ui.postDelayed(probe,160);
    }
    void manual(){
        if(open() || !app.textAllowed())return;
        close();
        if(!app.link.canType()){
            app.toast(tr("请在 Mac 主机设置中允许向 Codex 输入文字。"));
            return;
        }
        owner=app.link;
        focus(false);
    }
    private void focus(boolean auto){
        if(!available() || !app.hasWindowFocus()){close();return;}
        automatic=auto;
        pending=owner.desktopText(auto,null,null);
        if(pending==0){timedOut();return;}
        app.ui.postDelayed(timeout,2600);
    }
    private void timedOut(){
        if(token!=null)app.toast(tr("未收到填入结果，请先检查 Mac 画面。"));
        else if(!automatic)app.toast(tr("请等画面稳定后再试。"));
        close();
    }
    void response(int id,boolean ok,String focus){
        if(id<=0 || id!=pending)return;
        app.ui.removeCallbacks(timeout);
        pending=0;
        if(!available()){close();return;}
        if(token!=null){
            if(!ok)app.toast(tr("未能填入，请重新点选 Codex 输入框。"));
            close();
        }else if(ok && focus.matches("[0-9a-f]{32}") && app.hasWindowFocus()){
            token=focus;
            compose();
        }else{
            if(!automatic)app.toast(tr("请先点选 Mac 上的 Codex 输入框。"));
            close();
        }
    }
    private void compose(){
        app.cancelPointer();
        Dialog sheet=new Dialog(app);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout row=app.box(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(app.dp(8),app.dp(6),app.dp(8),app.dp(6));
        row.setBackgroundColor(DARK);
        var cancel=app.button(tr("取消"),false,v->close());
        row.addView(cancel);
        EditText field=new EditText(app);
        field.setTag("desktop:draft");
        field.setHint(tr("输入到 Mac 上的 Codex"));
        field.setTextColor(WHITE);
        field.setHintTextColor(DIM);
        field.setTextSize(16);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|
                            EditorInfo.IME_FLAG_NO_FULLSCREEN|EditorInfo.IME_ACTION_DONE);
        row.addView(field,new LinearLayout.LayoutParams(0,app.dp(50),1));
        var fill=app.button(tr("填入"),true,v->{
            if(dialog!=sheet || pending!=0 || !field.hasWindowFocus())return;
            if(!available()){close();return;}
            String value=field.getText().toString();
            if(value.isBlank() || value.codePointCount(0,value.length())>256 ||
                    value.codePoints().anyMatch(c->Character.isISOControl(c) || c==0x2028 || c==0x2029 ||
                        (c>=0xd800 && c<=0xdfff))){
                field.setError(tr("请输入一行文字，最多 256 个字符。"));
                return;
            }
            pending=owner.desktopText(false,token,value);
            if(pending==0){app.toast(tr("请等画面稳定后再试。"));return;}
            v.setEnabled(false);
            field.setEnabled(false);
            app.ui.postDelayed(timeout,2600);
        });
        fill.setTag("desktop:insert");
        row.addView(fill);
        sheet.setContentView(row);
        Window window=sheet.getWindow();
        CaptureSettings.apply(window,false);
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        sheet.setOnDismissListener(d->{
            field.getText().clear();
            if(dialog==sheet){dialog=null;close();}
        });
        dialog=sheet;
        field.requestFocus();
        sheet.show();
        window.setLayout(Math.min(app.root.getWidth(),app.dp(720)),WRAP);
        field.post(()->{
            if(dialog==sheet)app.getSystemService(InputMethodManager.class).showSoftInput(field,0);
        });
    }
}
