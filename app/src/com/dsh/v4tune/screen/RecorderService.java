package com.dsh.v4tune.screen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 演奏模式的录屏（v26H1202）。
 *
 * <p>Android 10 起 MediaProjection 必须在「已在前台运行、且 foregroundServiceType=mediaProjection
 * 的服务」里取用，所以录屏不放在 Activity 里：授权 Intent 交回后由这个服务先
 * {@code startForeground}，再 {@code getMediaProjection}、建 VirtualDisplay、开 MediaRecorder。</p>
 *
 * <p>只录画面（不录系统声音）：内部音频要走 AudioPlaybackCapture，需要播放方显式允许被采集，
 * 这一版没有做，所以文件里是静音轨——按钮旁边也不会假装能录到声音。</p>
 *
 * <p>输出落在 {@code BriVoice_root/recordings/brivoice-yyyyMMdd-HHmmss.mp4}
 * （没有「所有文件访问」权限时 Storage.root 会退到应用自己的外部目录）。</p>
 */
public class RecorderService extends Service {

    public static final String ACTION_START = "com.bri.voice.rec.START";
    public static final String ACTION_STOP = "com.bri.voice.rec.STOP";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_DATA = "data";

    private static final String TAG = "BriVoice";
    private static final String CHANNEL = "brivoice_rec";
    private static final int NOTIF_ID = 0x5245;

    private static volatile boolean recording;
    private static volatile String lastPath = "";
    private static volatile String lastError = "";

    private MediaProjection projection;
    private MediaRecorder recorder;
    private VirtualDisplay display;
    private File outFile;

    public static boolean isRecording() { return recording; }
    public static String lastPath() { return lastPath == null ? "" : lastPath; }
    public static String lastError() { return lastError == null ? "" : lastError; }

    /** ask the running service to stop and finalize the file */
    public static void stop(Context c) {
        try {
            Intent i = new Intent(c, RecorderService.class);
            i.setAction(ACTION_STOP);
            c.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "recorder stop failed", t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopRecording();
            stopSelf();
            return START_NOT_STICKY;
        }
        int resultCode = intent == null ? 0 : intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = null;
        try {
            data = intent == null ? null : (Intent) intent.getParcelableExtra(EXTRA_DATA);
        } catch (Throwable ignored) { }
        startInForeground();
        if (resultCode == 0 || data == null) {
            lastError = "no screen-capture consent";
            Log.w(TAG, "recording: consent missing");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startRecording(resultCode, data);
        } catch (Throwable t) {
            lastError = msg(t);
            Log.e(TAG, "recording failed", t);
            stopRecording();
            stopSelf();
        }
        if (!recording) stopSelf();
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL,
                        "BriVoice recording", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("BriVoice")
                .setContentText(lastError.isEmpty() ? "screen recording" : lastError)
                .setOngoing(true);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
        }
    }

    private void startRecording(int resultCode, Intent data) throws Exception {
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) throw new IllegalStateException("no MediaProjection service");
        projection = mpm.getMediaProjection(resultCode, data);
        if (projection == null) throw new IllegalStateException("projection is null");
        // Android 14 (API 34) refuses createVirtualDisplay until a callback is registered
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                Log.i(TAG, "projection stopped by system");
                stopRecording();
            }
        }, new Handler(Looper.getMainLooper()));

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) throw new IllegalStateException("no window manager");
        wm.getDefaultDisplay().getRealMetrics(dm);
        int w = dm.widthPixels & ~1;                 // H.264 needs even dimensions
        int h = dm.heightPixels & ~1;
        if (w < 2 || h < 2) throw new IllegalStateException("bad display size " + w + "x" + h);
        int dpi = dm.densityDpi <= 0 ? 320 : dm.densityDpi;

        File dir = new File(com.dsh.v4tune.io.Storage.root(this), "recordings");
        if (!dir.exists()) dir.mkdirs();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        outFile = new File(dir, "brivoice-" + stamp + ".mp4");
        lastPath = outFile.getAbsolutePath();
        lastError = "";

        recorder = new MediaRecorder();
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        recorder.setVideoSize(w, h);
        recorder.setVideoFrameRate(30);
        recorder.setVideoEncodingBitRate(Math.max(4_000_000, w * h * 3));
        recorder.setOutputFile(outFile.getAbsolutePath());
        recorder.prepare();

        display = projection.createVirtualDisplay("brivoice-rec", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.getSurface(), null, null);
        recorder.start();
        recording = true;
        Log.i(TAG, "recording -> " + outFile.getAbsolutePath() + " " + w + "x" + h + " @" + dpi + "dpi");
    }

    private void stopRecording() {
        boolean was = recording;
        recording = false;
        if (recorder != null) {
            try { recorder.stop(); } catch (Throwable t) { lastError = msg(t); }
            try { recorder.release(); } catch (Throwable ignored) { }
            recorder = null;
        }
        if (display != null) {
            try { display.release(); } catch (Throwable ignored) { }
            display = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Throwable ignored) { }
            projection = null;
        }
        try { stopForeground(true); } catch (Throwable ignored) { }
        if (outFile != null) {
            if (outFile.exists() && outFile.length() > 0L) {
                lastPath = outFile.getAbsolutePath();
                Log.i(TAG, "recording saved " + lastPath + " bytes=" + outFile.length());
            } else if (lastError == null || lastError.isEmpty()) {
                lastError = "empty output file";
            }
        }
        if (was) Log.i(TAG, "recording stopped, err=" + lastError);
    }

    @Override
    public void onDestroy() {
        stopRecording();
        super.onDestroy();
    }

    private static String msg(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.toString() : m;
    }
}
