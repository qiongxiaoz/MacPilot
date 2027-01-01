package lab.macpilot;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.Comparator;

/** Local camera frames only. Release the preview before showing Connect. */
@SuppressWarnings("deprecation")
final class Scan implements TextureView.SurfaceTextureListener {
    private final Lab app;
    private final TextureView preview;
    private final TextView note;
    private Camera camera;

    Scan(Lab app) {
        this.app = app;
        FrameLayout root = new FrameLayout(app);
        root.setBackgroundColor(0xff0c1821);
        preview = new TextureView(app);
        root.addView(preview,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
        preview.setSurfaceTextureListener(this);
        note = new TextView(app);
        note.setText("对准 Mac 上的 P2P Lab 二维码");
        note.setTextSize(18);
        note.setGravity(Gravity.CENTER);
        note.setPadding(8,36,8,36);
        note.setTextColor(0xffffffff);
        note.setBackgroundColor(0xcc0c1821);
        root.addView(note,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        app.setContentView(root);
    }

    void close() {
        if (camera!=null) {
            camera.setPreviewCallback(null);
            camera.release();
            camera=null;
        }
    }

    public void onSurfaceTextureAvailable(SurfaceTexture surface,int width,int height) {
        try {
            camera = Camera.open();
            Camera.Parameters p = camera.getParameters();
            Camera.Size size = p.getSupportedPreviewSizes().stream()
                    .min(Comparator.comparingInt(s -> Math.abs(s.width-1280)+Math.abs(s.height-720))).get();
            p.setPreviewSize(size.width,size.height);
            if (p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(p);
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(0,info);
            int rotation = (info.orientation+360-90*app.getWindowManager().getDefaultDisplay().getRotation())%360;
            camera.setDisplayOrientation(rotation);
            float aspect = rotation%180==0 ? (float)size.width/size.height : (float)size.height/size.width;
            int w = Math.min(width,(int)(height*aspect));
            preview.setLayoutParams(new FrameLayout.LayoutParams(w,(int)(w/aspect),Gravity.CENTER));
            camera.setPreviewTexture(surface);
            camera.startPreview();
            camera.setOneShotPreviewCallback(this::frame);
        } catch (Exception failed) {
            close();
            app.scanFailed("无法启动相机，请检查相机权限后重试");
        }
    }

    private void frame(byte[] data, Camera source) {
        if (camera!=source) return;
        Camera.Size s = source.getParameters().getPreviewSize();
        try {
            PlanarYUVLuminanceSource image = new PlanarYUVLuminanceSource(
                    data,s.width,s.height,0,0,s.width,s.height,false);
            String code = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(image))).getText();
            Pairing pair = new Pairing(code);
            close();
            app.paired(pair);
            return;
        } catch (IllegalArgumentException invalid) {
            note.setText("请扫描 Mac 上的 Lab 0.7 配对码");
        } catch (ReaderException ignored) {
            // Wait for the next frame.
        }
        preview.postDelayed(()->{
            if (camera==source) camera.setOneShotPreviewCallback(this::frame);
        },120);
    }

    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) { close(); return true; }
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}
}
