package com.xgimi.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.util.Map;

/**
 * Foreground Service that owns the AirPlay protocol stack, Wi-Fi MulticastLock, mDNS discovery,
 * hardware VideoDecoder, jitter-buffered AudioSyncPlayer, and AvSyncClock.
 *
 * <p>Stays resident on the XGIMI projector even when another app is in front, and automatically
 * wakes {@link MainActivity} when an iPhone starts Screen Mirroring or AirPlay Audio.
 */
public final class AirPlayService extends Service implements AirPlayNativeBridge.Callback {

    private static final String TAG = "AirPlayService";
    private static final String CHANNEL_ID = "xgimi_airplay_channel";
    private static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_RESTART = "com.xgimi.airplay.ACTION_RESTART";

    public enum ReceiverState {
        STARTING,
        READY,
        CONNECTED_VIDEO,
        CONNECTED_AUDIO_ONLY,
        NATIVE_MISSING
    }

    public interface UiListener {
        void onStateChanged(ReceiverState state, String detail);
        void onVideoSizeChanged(int width, int height);
        void onStatsUpdated(String hudText);
        void onAudioMetadata(String title, String artist, String album);
        void onAudioCoverArt(byte[] imageBytes);
    }

    public final class LocalBinder extends Binder {
        public AirPlayService getService() {
            return AirPlayService.this;
        }
    }

    private final IBinder binder = new LocalBinder();

    private PrefsManager prefs;
    private AvSyncClock avSyncClock;
    private VideoDecoder videoDecoder;
    private AudioSyncPlayer audioPlayer;
    private AirPlayNativeBridge nativeBridge;
    private MdnsAdvertiser mdnsAdvertiser;

    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;

    private volatile UiListener uiListener;
    private volatile ReceiverState currentState = ReceiverState.STARTING;
    private volatile String currentDetail = "";
    private volatile boolean receivedVideoInSession = false;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new PrefsManager(this);
        avSyncClock = new AvSyncClock();
        avSyncClock.setUserOffsetMs(prefs.getAvOffsetMs());

        videoDecoder = new VideoDecoder();
        videoDecoder.setListener(new VideoDecoder.VideoEventListener() {
            @Override
            public void onVideoSizeChanged(int width, int height) {
                UiListener l = uiListener;
                if (l != null) {
                    l.onVideoSizeChanged(width, height);
                }
            }

            @Override
            public void onVideoStatsUpdated(int fps, int width, int height, String codecName) {
                UiListener l = uiListener;
                if (l != null) {
                    String hud = String.format(
                            "VIDEO  %dx%d @ %d fps (%s)\n"
                                    + "AUDIO  %s · Q=%d · Drop=%d · UR=%d\n"
                                    + "SYNC   Offset=%+d ms · Drift=%+d ms",
                            width, height, fps, codecName,
                            audioPlayer.getActiveFormatLabel(),
                            audioPlayer.getQueueDepth(),
                            audioPlayer.getDroppedLatePackets(),
                            audioPlayer.getUnderrunCount(),
                            avSyncClock.getUserOffsetMs(),
                            avSyncClock.getLastMeasuredDriftMs()
                    );
                    l.onStatsUpdated(hud);
                }
            }
        });

        audioPlayer = new AudioSyncPlayer(avSyncClock);
        nativeBridge = new AirPlayNativeBridge();
        mdnsAdvertiser = new MdnsAdvertiser(this);

        startInForeground(getString(R.string.notif_running));
        acquireLocks();
        startReceiverStack();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            restartReceiverStack();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopReceiverStack();
        releaseLocks();
        super.onDestroy();
    }

    public void setUiListener(UiListener listener) {
        this.uiListener = listener;
        if (listener != null) {
            listener.onStateChanged(currentState, currentDetail);
        }
    }

    public void attachVideoSurface(Surface surface) {
        if (videoDecoder != null) {
            videoDecoder.setSurface(surface);
        }
    }

    public void setAvOffsetMs(int offsetMs) {
        prefs.setAvOffsetMs(offsetMs);
        if (avSyncClock != null) {
            avSyncClock.setUserOffsetMs(offsetMs);
        }
    }

    public int getAvOffsetMs() {
        return avSyncClock != null ? avSyncClock.getUserOffsetMs() : prefs.getAvOffsetMs();
    }

    public ReceiverState getCurrentState() {
        return currentState;
    }

    public synchronized void restartReceiverStack() {
        stopReceiverStack();
        startReceiverStack();
    }

    private synchronized void startReceiverStack() {
        if (!AirPlayNativeBridge.isNativeLoaded()) {
            updateState(ReceiverState.NATIVE_MISSING, getString(R.string.status_native_missing));
            return;
        }

        updateState(ReceiverState.STARTING, getString(R.string.status_starting));

        String receiverName = prefs.getReceiverName();
        byte[] hwAddr = prefs.getOrCreateHardwareAddress();
        int width = prefs.getTargetWidth();
        int height = prefs.getTargetHeight();
        boolean hevc = prefs.isHevcEnabled();
        String keyFile = new File(getFilesDir(), "airplay_key.pem").getAbsolutePath();

        boolean started = nativeBridge.start(
                receiverName,
                hwAddr,
                width,
                height,
                60,
                hevc,
                keyFile,
                this
        );

        if (!started) {
            Log.e(TAG, "Native UxPlay stack failed to start");
            updateState(ReceiverState.NATIVE_MISSING, "AirPlay 原生服務啟動失敗，請查看 logcat");
            return;
        }

        int airplayPort = nativeBridge.getAirPlayPort();
        int raopPort = nativeBridge.getRaopPort();
        Map<String, String> airplayTxt = nativeBridge.getAirPlayTxtRecords();
        Map<String, String> raopTxt = nativeBridge.getRaopTxtRecords();

        mdnsAdvertiser.registerServices(
                receiverName,
                PrefsManager.formatHardwareAddress(hwAddr, false),
                airplayPort,
                raopPort,
                airplayTxt,
                raopTxt
        );

        updateState(ReceiverState.READY, getString(R.string.status_ready));
        Log.i(TAG, "AirPlay receiver ready: name=" + receiverName
                + " airplayPort=" + airplayPort + " raopPort=" + raopPort);
    }

    private synchronized void stopReceiverStack() {
        if (mdnsAdvertiser != null) {
            mdnsAdvertiser.unregisterAll();
        }
        if (nativeBridge != null) {
            nativeBridge.stop();
        }
        if (videoDecoder != null) {
            videoDecoder.stop();
        }
        if (audioPlayer != null) {
            audioPlayer.stop();
        }
        if (avSyncClock != null) {
            avSyncClock.reset();
        }
    }

    // ---- AirPlayNativeBridge.Callback ----

    @Override
    public void onClientConnected(String clientName) {
        Log.i(TAG, "AirPlay client connected: " + clientName);
        receivedVideoInSession = false;
        avSyncClock.reset();
        avSyncClock.setUserOffsetMs(prefs.getAvOffsetMs());
        videoDecoder.start(prefs.getTargetWidth(), prefs.getTargetHeight());
        audioPlayer.start();

        updateState(ReceiverState.CONNECTED_AUDIO_ONLY,
                clientName != null && !clientName.isEmpty() ? clientName : "iPhone");
        updateNotification(getString(R.string.notif_streaming));
        bringMirrorActivityToFront();
    }

    @Override
    public void onClientDisconnected() {
        Log.i(TAG, "AirPlay client disconnected");
        receivedVideoInSession = false;
        videoDecoder.stop();
        audioPlayer.stop();
        avSyncClock.reset();
        updateState(ReceiverState.READY, getString(R.string.status_ready));
        updateNotification(getString(R.string.notif_running));
    }

    @Override
    public void onVideoFrame(byte[] data, int length, long remoteNtpNs, int frameType, boolean isHevc) {
        long arrivalNs = System.nanoTime();
        avSyncClock.onVideoFrameArrived(remoteNtpNs, arrivalNs);

        if (!receivedVideoInSession) {
            receivedVideoInSession = true;
            updateState(ReceiverState.CONNECTED_VIDEO, currentDetail);
        }
        long ptsUs = remoteNtpNs > 0L ? (remoteNtpNs / 1000L) : (arrivalNs / 1000L);
        videoDecoder.submitFrame(data, length, ptsUs, isHevc);
    }

    @Override
    public void onVideoFlush() {
        videoDecoder.flush();
    }

    @Override
    public void onVideoReportSize(int width, int height) {
        UiListener l = uiListener;
        if (l != null && width > 0 && height > 0) {
            l.onVideoSizeChanged(width, height);
        }
    }

    @Override
    public void onAudioFrame(byte[] data, int length, long remoteNtpNs, int codecType) {
        audioPlayer.submitAudioPacket(data, length, remoteNtpNs, codecType);
    }

    @Override
    public void onAudioFlush() {
        audioPlayer.flush();
    }

    @Override
    public void onAudioSetVolume(float volumeDb) {
        audioPlayer.setAirPlayVolumeDb(volumeDb);
    }

    @Override
    public void onAudioMetadata(String title, String artist, String album) {
        UiListener l = uiListener;
        if (l != null) {
            l.onAudioMetadata(title, artist, album);
        }
    }

    @Override
    public void onAudioCoverArt(byte[] imageBytes) {
        UiListener l = uiListener;
        if (l != null) {
            l.onAudioCoverArt(imageBytes);
        }
    }

    // ---- Helpers ----

    private void updateState(ReceiverState state, String detail) {
        this.currentState = state;
        this.currentDetail = detail != null ? detail : "";
        UiListener l = uiListener;
        if (l != null) {
            l.onStateChanged(state, this.currentDetail);
        }
    }

    private void bringMirrorActivityToFront() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to auto-wake MainActivity from background "
                    + "(grant SYSTEM_ALERT_WINDOW via ADB if needed)", e);
        }
    }

    private void acquireLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("XgimiAirPlayMdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
                Log.i(TAG, "Wi-Fi MulticastLock acquired");
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire Wi-Fi MulticastLock", e);
        }

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XgimiAirPlay:WakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire WakeLock", e);
        }
    }

    private void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (Exception ignored) {
            }
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void startInForeground(String text) {
        Notification notification = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            nm.createNotificationChannel(channel);
        }

        Intent launchIntent = new Intent(this, MainActivity.class);
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }
}
