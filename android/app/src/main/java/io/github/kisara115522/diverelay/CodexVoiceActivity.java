package io.github.kisara115522.diverelay;

import android.app.Activity;
import android.os.Bundle;

/** Standalone entry from the paired home page. */
public final class CodexVoiceActivity extends Activity {
    private CodexVoicePanel panel;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        panel=new CodexVoicePanel(this,null);
        setContentView(panel.view);
    }

    @Override protected void onStart(){super.onStart();panel.visible=true;}
    @Override protected void onStop(){panel.stop();super.onStop();}
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(code,permissions,grants);
        if(code==CodexVoicePanel.MIC_PERMISSION)panel.permissionResult(grants);
    }
}
