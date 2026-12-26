package io.github.kisara115522.diverelay;

import android.app.Instrumentation;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Random;
import android.os.SystemClock;
import android.view.View;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import static io.github.kisara115522.diverelay.Language.tr;

/** Opt in on an unpaired emulator with tests/android_tools_loopback.py running. */
final class ToolsLoopback {
    private static View find(String label) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            ArrayList<View> matches=new ArrayList<>();
            root.findViewsWithText(matches,label,View.FIND_VIEWS_WITH_TEXT);
            for (View view : matches) {
                if (view.isShown() && view instanceof TextView text && label.contentEquals(text.getText())) return view;
            }
        }
        return null;
    }

    private static void until(Instrumentation test, String stage, BooleanSupplier condition) throws Exception {
        long end=SystemClock.elapsedRealtime()+10000;
        while(SystemClock.elapsedRealtime()<end) {
            FutureTask<Boolean> check=new FutureTask<>(condition::getAsBoolean);
            test.runOnMainSync(check);
            if(check.get())return;
            SystemClock.sleep(80);
        }
        throw new AssertionError("timeout at "+stage);
    }

    // Replace only the system picker. Exercise the production content resolver and file channel.
    private static void pick(Instrumentation test, String action, Uri uri, Runnable click) throws Exception {
        IntentFilter filter=new IntentFilter(action);
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        filter.addDataType("*/*");
        Instrumentation.ActivityMonitor picker=test.addMonitor(filter,
            new Instrumentation.ActivityResult(Activity.RESULT_OK,new Intent().setData(uri)),true);
        try {
            test.runOnMainSync(click);
            if(picker.getHits()!=1)throw new AssertionError("missing document request");
        } finally {
            test.removeMonitor(picker);
        }
    }

    private static Uri newDocument(ContentResolver resolver,String name) {
        ContentValues values=new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        values.put(MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream");
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri created=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
        if(created==null)throw new AssertionError("cannot create test document");
        return created;
    }

    private static void roundTrip(Instrumentation test,ContentResolver resolver) throws Exception {
        String name="pilot-"+SystemClock.elapsedRealtime()+".bin";
        Uri src=newDocument(resolver,name);
        Uri dest=null;
        try {
            dest=newDocument(resolver,"copy-"+name);
            byte[] data=new byte[524341];
            new Random(1234).nextBytes(data);
            try(OutputStream out=resolver.openOutputStream(src)) {out.write(data);}
            pick(test,Intent.ACTION_OPEN_DOCUMENT,src,()->find(tr("上传到当前文件夹")).performClick());
            until(test,"upload",()->find(name)!=null);
            pick(test,Intent.ACTION_CREATE_DOCUMENT,dest,()->((View)find(name).getParent()).performClick());
            until(test,"download",()->find(tr("已保存到手机"))!=null);
            try(InputStream in=resolver.openInputStream(dest)) {
                if(!Arrays.equals(data,in.readAllBytes()))throw new AssertionError("file differs");
            }
        } finally {
            resolver.delete(src,null,null);
            if(dest!=null)resolver.delete(dest,null,null);
        }
    }

    static void verify(Instrumentation test, MainActivity host) throws Exception {
        String origin="http://127.0.0.1:18864";
        String previous=Pairing.saved(host);
        if (!"ranchu".equals(android.os.Build.HARDWARE) || (!previous.isEmpty() && !origin.equals(previous))) {
            throw new AssertionError("requires an unpaired Android emulator");
        }
        try {
            test.runOnMainSync(()->host.connectTools(origin+"/#xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"));
            until(test,"status",()->find("LoopbackEditor")!=null);
            test.runOnMainSync(()->find(tr("进程")).performClick());
            until(test,"processes",()->find("LoopbackWorker")!=null);
            test.runOnMainSync(()->find(tr("断开")).performClick());
            until(test,"paired home",()->host.link==null && find(tr("工具面板"))!=null);
            test.runOnMainSync(()->find(tr("工具面板")).performClick());
            until(test,"resume",()->find("LoopbackEditor")!=null);
            test.runOnMainSync(()->find(tr("断开")).performClick());
            until(test,"file entry",()->host.link==null && find(tr("文件收发"))!=null);
            test.runOnMainSync(()->find(tr("文件收发")).performClick());
            until(test,"shared folder",()->find("transfer-test.txt")!=null);
            roundTrip(test,host.getContentResolver());
        } finally {
            test.runOnMainSync(()->{
                if(host.link!=null)host.link.fail("");
                if(origin.equals(Pairing.saved(host))) {
                    Pairing.forget(host);
                    Pairing.prefs(host).edit().clear().commit(); // Flush before instrumentation exits.
                }
            });
        }
    }
}
