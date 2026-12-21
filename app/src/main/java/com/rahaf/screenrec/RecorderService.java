package com.rahaf.screenrec;

import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.*;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.View;
import android.view.Gravity;
import android.view.MotionEvent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class RecorderService extends Service {
    public static volatile boolean running = false;
    static final String CH = "rec";
    static final int SR = 44100;

    MediaProjection mp;
    VirtualDisplay vd;
    MediaCodec vEnc, aEnc;
    MediaMuxer muxer;
    AudioRecord ar;
    Surface inSurf;
    Thread vT, aT;
    volatile boolean stopReq, aborted, stopping, paused;
    long pausedTotal, pauseStart;
    View overlay; WindowManager wm; WindowManager.LayoutParams olp;
    TextView tvTimer, bPause, bStop, bMin; boolean collapsed;
    final Object lock = new Object();
    int vTrack = -1, aTrack = -1;
    boolean muxStarted, hasAudio;
    long baseUs, lastV = -1, lastA = -1;
    ParcelFileDescriptor pfd;
    Uri uri;
    Handler main = new Handler(Looper.getMainLooper());

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null) return START_NOT_STICKY;
        if ("STOP".equals(intent.getAction())) { stopRec(); return START_NOT_STICKY; }
        if ("PAUSE".equals(intent.getAction())) { togglePause(); return START_NOT_STICKY; }
        if ("SHOWIDLE".equals(intent.getAction())) {
            if (!running && Settings.canDrawOverlays(this)) main.post(this::showOverlay);
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        resetState();
        running = true;
        try { begin(intent); } catch (Throwable t) { fail(t); }
        return START_NOT_STICKY;
    }

    void toast(String s) { main.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show()); }

    void fail(Throwable t) {
        toast("فشل التسجيل: " + t);
        aborted = true;
        stopRec();
    }

    Notification notif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Recording", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getService(this, 0, new Intent(this, RecorderService.class).setAction("STOP"),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("جاري التسجيل")
                .setContentText("اضغط للإيقاف والحفظ")
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), paused ? "استئناف" : "إيقاف مؤقت",
                        PendingIntent.getService(this, 1, new Intent(this, RecorderService.class).setAction("PAUSE"), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_save), "إيقاف وحفظ", pi).build())
                .setOngoing(true).build();
    }

    @SuppressLint("MissingPermission")
    void begin(Intent in) throws Exception {
        int mode = in.getIntExtra("audio", 0); // 0 internal, 1 mic, 2 none
        hasAudio = mode != 2;
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        if (mode == 1) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        startForeground(1, notif(), type);

        MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        Intent data = in.getParcelableExtra("data");
        mp = m.getMediaProjection(in.getIntExtra("code", 0), data);
        mp.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopRec(); }
        }, main);

        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        int w = dm.widthPixels, h = dm.heightPixels;
        if (in.getBooleanExtra("land", false) != (w > h)) { int t = w; w = h; h = t; }
        int cap = in.getIntExtra("cap", 0), ss = Math.min(w, h);
        if (cap > 0 && ss > cap) { float s = (float) cap / ss; w = (int) (w * s); h = (int) (h * s); }
        w &= ~15; h &= ~15;
        int fps = in.getIntExtra("fps", 60), br = in.getIntExtra("br", 24);

        MediaFormat vf = MediaFormat.createVideoFormat("video/avc", w, h);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, br * 1_000_000);
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        vf.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        vf.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel52);
        vEnc = MediaCodec.createEncoderByType("video/avc");
        vEnc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inSurf = vEnc.createInputSurface();
        vEnc.start();

        if (hasAudio) {
            AudioFormat af = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord.Builder b = new AudioRecord.Builder().setAudioFormat(af).setBufferSizeInBytes(min * 4);
            if (mode == 0) {
                b.setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(mp)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build());
            } else b.setAudioSource(MediaRecorder.AudioSource.MIC);
            ar = b.build();
            MediaFormat af2 = MediaFormat.createAudioFormat("audio/mp4a-latm", SR, 2);
            af2.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af2.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
            af2.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            aEnc = MediaCodec.createEncoderByType("audio/mp4a-latm");
            aEnc.configure(af2, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aEnc.start();
        }

        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, "Rec_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4");
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RahafRec");
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        pfd = getContentResolver().openFileDescriptor(uri, "rw");
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        baseUs = System.nanoTime() / 1000;
        vT = new Thread(this::videoLoop); vT.start();
        if (hasAudio) { aT = new Thread(this::audioLoop); aT.start(); }
        vd = mp.createVirtualDisplay("rahafrec", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC, inSurf, null, main_cb());
        if (in.getBooleanExtra("overlay", true) && Settings.canDrawOverlays(this)) main.post(this::showOverlay); else main.post(this::updateMode);
    }

    Handler main_cb() { return null; }

    void startMux() { // call with lock held
        if (!muxStarted && vTrack >= 0 && (!hasAudio || aTrack >= 0)) {
            muxer.start(); muxStarted = true; lock.notifyAll();
        }
    }

    void write(int track, ByteBuffer buf, MediaCodec.BufferInfo bi, boolean video) {
        synchronized (lock) {
            while (!muxStarted && !aborted) { try { lock.wait(200); } catch (InterruptedException e) { return; } }
            if (aborted || !muxStarted || paused) return;
            long pts = Math.max(0, bi.presentationTimeUs - baseUs - pausedTotal);
            if (video) { if (pts <= lastV) pts = lastV + 1; lastV = pts; }
            else { if (pts <= lastA) pts = lastA + 1; lastA = pts; }
            bi.presentationTimeUs = pts;
            buf.position(bi.offset); buf.limit(bi.offset + bi.size);
            muxer.writeSampleData(track, buf, bi);
        }
    }

    // returns true when EOS reached
    boolean drain(MediaCodec c, boolean video, long timeout) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (true) {
            int i = c.dequeueOutputBuffer(bi, timeout);
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized (lock) {
                    int t = muxer.addTrack(c.getOutputFormat());
                    if (video) vTrack = t; else aTrack = t;
                    startMux();
                }
            } else if (i >= 0) {
                ByteBuffer buf = c.getOutputBuffer(i);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bi.size = 0;
                if (bi.size > 0) write(video ? vTrack : aTrack, buf, bi, video);
                c.releaseOutputBuffer(i, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
            if (aborted) return true;
        }
    }

    void videoLoop() {
        try {
            boolean eos = false;
            while (!aborted) {
                if (stopReq && !eos) { vEnc.signalEndOfInputStream(); eos = true; }
                if (drain(vEnc, true, 10_000)) break;
            }
        } catch (Throwable t) { fail(t); }
    }

    void audioLoop() {
        try {
            ar.startRecording();
            boolean eos = false;
            while (!aborted) {
                if (!eos) {
                    int ii = aEnc.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer ib = aEnc.getInputBuffer(ii);
                        ib.clear();
                        long now = System.nanoTime() / 1000;
                        if (stopReq) {
                            aEnc.queueInputBuffer(ii, 0, 0, now, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eos = true;
                        } else {
                            int n = ar.read(ib, Math.min(4096, ib.capacity()));
                            now = System.nanoTime() / 1000;
                            if (n > 0) aEnc.queueInputBuffer(ii, 0, n, now - (n / 4) * 1_000_000L / SR, 0);
                            else aEnc.queueInputBuffer(ii, 0, 0, now, 0);
                        }
                    }
                }
                if (drain(aEnc, false, 0)) break;
            }
        } catch (Throwable t) { fail(t); }
    }

    void togglePause() {
        if (!running || stopping) return;
        synchronized (lock) {
            long now = System.nanoTime() / 1000;
            if (!paused) { paused = true; pauseStart = now; }
            else {
                pausedTotal += now - pauseStart; paused = false;
                try { Bundle b = new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0); vEnc.setParameters(b); } catch (Throwable ignored) {}
            }
        }
        main.post(() -> {
            if (bPause != null) bPause.setText(paused ? "▶" : "⏸");
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1, notif());
        });
    }

    TextView btn(String t, int sp) {
        TextView v = new TextView(this);
        v.setText(t); v.setTextSize(sp); v.setTextColor(0xFFFFFFFF); v.setPadding(22, 6, 22, 6);
        return v;
    }

    TextView bRec, bClose;

    void showOverlay() {
        if (overlay != null) { updateMode(); return; }
        try {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            LinearLayout l = new LinearLayout(this);
            l.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xCC14141C); bg.setCornerRadius(90);
            l.setBackground(bg); l.setPadding(24, 8, 24, 8);
            tvTimer = btn("00:00", 14);
            bPause = btn("⏸", 22);
            bStop = btn("⏹", 22);
            bRec = btn("⏺", 22); bRec.setTextColor(0xFFFF4D5E);
            bClose = btn("✕", 18);
            bMin = btn("–", 22);
            l.addView(tvTimer); l.addView(bPause); l.addView(bStop); l.addView(bRec); l.addView(bClose); l.addView(bMin);
            bPause.setOnClickListener(v -> togglePause());
            bStop.setOnClickListener(v -> stopRec());
            bRec.setOnClickListener(v -> startActivity(new Intent(this, CaptureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
            bClose.setOnClickListener(v -> { removeOverlay(); stopSelf(); });
            bMin.setOnClickListener(v -> { collapsed = !collapsed; updateMode(); });
            olp = new WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            olp.gravity = Gravity.TOP | Gravity.START; olp.x = 40; olp.y = 220;
            View.OnTouchListener drag = new View.OnTouchListener() {
                float dx, dy; int sx, sy;
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_DOWN) { dx = e.getRawX(); dy = e.getRawY(); sx = olp.x; sy = olp.y; }
                    else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                        olp.x = sx + (int) (e.getRawX() - dx); olp.y = sy + (int) (e.getRawY() - dy);
                        wm.updateViewLayout(overlay, olp);
                    }
                    return true;
                }
            };
            tvTimer.setOnTouchListener(drag);
            overlay = l;
            wm.addView(l, olp);
            updateMode();
            overlayTick();
        } catch (Throwable t) { overlay = null; toast("تعذر عرض الأزرار العائمة"); }
    }

    void updateMode() {
        if (overlay == null) return;
        boolean rec = running && !stopping;
        int v = collapsed ? View.GONE : View.VISIBLE;
        tvTimer.setVisibility(rec ? v : View.GONE);
        bPause.setVisibility(rec ? v : View.GONE);
        bStop.setVisibility(rec ? v : View.GONE);
        bRec.setVisibility(rec ? View.GONE : v);
        bClose.setVisibility(rec ? View.GONE : v);
        bMin.setText(collapsed ? "●" : "–");
        bPause.setText(paused ? "▶" : "⏸");
    }

    boolean tickOn;
    void overlayTick() {
        if (tickOn) return;
        tickOn = true;
        main.post(new Runnable() { @Override public void run() {
            if (overlay == null) { tickOn = false; return; }
            if (running && !stopping) {
                long now = System.nanoTime() / 1000;
                long el = (now - baseUs - pausedTotal - (paused ? now - pauseStart : 0)) / 1_000_000;
                if (el < 0) el = 0;
                tvTimer.setText(String.format(Locale.US, "%02d:%02d", el / 60, el % 60));
            }
            main.postDelayed(this, 500);
        }});
    }

    void removeOverlay() {
        try { if (overlay != null && wm != null) wm.removeView(overlay); } catch (Throwable ignored) {}
        overlay = null;
    }

    void resetState() {
        stopReq = aborted = stopping = paused = false;
        pausedTotal = 0; vTrack = aTrack = -1; muxStarted = false; lastV = lastA = -1;
        vT = aT = null; vd = null; vEnc = aEnc = null; ar = null; muxer = null; pfd = null; uri = null; mp = null;
    }

    void stopRec() {
        if (!running || stopping) return;
        stopping = true;
        main.post(this::updateMode);
        try { if (vd != null) vd.release(); } catch (Throwable ignored) {}
        stopReq = true;
        new Thread(() -> {
            try { if (vT != null) vT.join(5000); if (aT != null) aT.join(5000); } catch (InterruptedException ignored) {}
            finish();
        }).start();
    }

    void finish() {
        try { if (ar != null) { ar.stop(); ar.release(); } } catch (Throwable ignored) {}
        try { if (vEnc != null) { vEnc.stop(); vEnc.release(); } } catch (Throwable ignored) {}
        try { if (aEnc != null) { aEnc.stop(); aEnc.release(); } } catch (Throwable ignored) {}
        boolean ok = muxStarted && !aborted;
        try { if (muxer != null) { if (muxStarted) muxer.stop(); muxer.release(); } } catch (Throwable t) { ok = false; }
        try { if (pfd != null) pfd.close(); } catch (Throwable ignored) {}
        try {
            if (uri != null) {
                if (ok) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(uri, cv, null, null);
                } else getContentResolver().delete(uri, null, null);
            }
        } catch (Throwable ignored) {}
        try { if (mp != null) mp.stop(); } catch (Throwable ignored) {}
        if (ok) toast("تم الحفظ ✔ Movies/RahafRec");
        running = false;
        stopForeground(true);
        main.post(this::updateMode);
        if (overlay == null) stopSelf();
    }
}
