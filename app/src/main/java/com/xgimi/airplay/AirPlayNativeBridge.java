package com.xgimi.airplay;

import android.util.Log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JNI bridge to the native UxPlay AirPlay/RAOP/FairPlay C library (libxgimi_airplay.so).
 *
 * <p>If the native library has not been compiled yet (e.g. during UI-only builds),
 * {@link #isNativeLoaded()} returns false so the app starts cleanly and informs the user.
 */
public final class AirPlayNativeBridge {

    private static final String TAG = "AirPlayNativeBridge";
    private static final boolean NATIVE_LOADED;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("xgimi_airplay");
            loaded = true;
            safeLog(false, "Loaded native libxgimi_airplay.so");
        } catch (UnsatisfiedLinkError e) {
            safeLog(true, "Native library libxgimi_airplay.so not bundled yet: " + e.getMessage());
        }
        NATIVE_LOADED = loaded;
    }

    private static void safeLog(boolean warn, String msg) {
        try {
            if (warn) {
                Log.w(TAG, msg);
            } else {
                Log.i(TAG, msg);
            }
        } catch (RuntimeException ignored) {
            // Host JVM android.jar Log stub
        }
    }

    public interface Callback {
        void onClientConnected(String clientName);
        void onClientDisconnected();
        void onVideoFrame(byte[] data, int length, long remoteNtpNs, int frameType, boolean isHevc);
        void onVideoFlush();
        void onVideoReportSize(int width, int height);
        void onAudioFrame(byte[] data, int length, long remoteNtpNs, int codecType);
        void onAudioFlush();
        void onAudioSetVolume(float volumeDb);
        void onAudioMetadata(String title, String artist, String album);
        void onAudioCoverArt(byte[] imageBytes);
    }

    private Callback callback;
    private long nativeHandle = 0L;

    public static boolean isNativeLoaded() {
        return NATIVE_LOADED;
    }

    public synchronized boolean start(
            String serverName,
            byte[] hwAddr,
            int width,
            int height,
            int refreshRate,
            boolean enableHevc,
            String keyFilePath,
            Callback callback
    ) {
        if (!NATIVE_LOADED) {
            return false;
        }
        stop();
        this.callback = callback;
        this.nativeHandle = nativeStart(
                serverName,
                hwAddr,
                width,
                height,
                refreshRate,
                enableHevc,
                keyFilePath
        );
        return this.nativeHandle != 0L;
    }

    public synchronized void stop() {
        if (NATIVE_LOADED && nativeHandle != 0L) {
            nativeStop(nativeHandle);
            nativeHandle = 0L;
        }
        this.callback = null;
    }

    public synchronized int getRaopPort() {
        return (NATIVE_LOADED && nativeHandle != 0L) ? nativeGetRaopPort(nativeHandle) : 7000;
    }

    public synchronized int getAirPlayPort() {
        return (NATIVE_LOADED && nativeHandle != 0L) ? nativeGetAirPlayPort(nativeHandle) : 7000;
    }

    public synchronized Map<String, String> getAirPlayTxtRecords() {
        String raw = (NATIVE_LOADED && nativeHandle != 0L)
                ? nativeGetAirPlayTxt(nativeHandle) : "";
        return parseTxtRecords(raw);
    }

    public synchronized Map<String, String> getRaopTxtRecords() {
        String raw = (NATIVE_LOADED && nativeHandle != 0L)
                ? nativeGetRaopTxt(nativeHandle) : "";
        return parseTxtRecords(raw);
    }

    /**
     * Parses newline-delimited "key=value" TXT records returned by the native UxPlay dnssd layer.
     */
    public static Map<String, String> parseTxtRecords(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return map;
        }
        String[] lines = raw.split("\n");
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                map.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return map;
    }

    // ---- Native JNI declarations ----
    private native long nativeStart(
            String serverName,
            byte[] hwAddr,
            int width,
            int height,
            int refreshRate,
            boolean enableHevc,
            String keyFilePath
    );

    private native void nativeStop(long handle);
    private native int nativeGetRaopPort(long handle);
    private native int nativeGetAirPlayPort(long handle);
    private native String nativeGetAirPlayTxt(long handle);
    private native String nativeGetRaopTxt(long handle);

    // ---- Callbacks invoked from native C threads ----
    @SuppressWarnings("unused")
    private void onNativeClientConnected(String clientName) {
        Callback cb = this.callback;
        if (cb != null) cb.onClientConnected(clientName);
    }

    @SuppressWarnings("unused")
    private void onNativeClientDisconnected() {
        Callback cb = this.callback;
        if (cb != null) cb.onClientDisconnected();
    }

    @SuppressWarnings("unused")
    private void onNativeVideoFrame(byte[] data, int length, long remoteNtpNs, int frameType, boolean isHevc) {
        Callback cb = this.callback;
        if (cb != null) cb.onVideoFrame(data, length, remoteNtpNs, frameType, isHevc);
    }

    @SuppressWarnings("unused")
    private void onNativeVideoFlush() {
        Callback cb = this.callback;
        if (cb != null) cb.onVideoFlush();
    }

    @SuppressWarnings("unused")
    private void onNativeVideoReportSize(int width, int height) {
        Callback cb = this.callback;
        if (cb != null) cb.onVideoReportSize(width, height);
    }

    @SuppressWarnings("unused")
    private void onNativeAudioFrame(byte[] data, int length, long remoteNtpNs, int codecType) {
        Callback cb = this.callback;
        if (cb != null) cb.onAudioFrame(data, length, remoteNtpNs, codecType);
    }

    @SuppressWarnings("unused")
    private void onNativeAudioFlush() {
        Callback cb = this.callback;
        if (cb != null) cb.onAudioFlush();
    }

    @SuppressWarnings("unused")
    private void onNativeAudioSetVolume(float volumeDb) {
        Callback cb = this.callback;
        if (cb != null) cb.onAudioSetVolume(volumeDb);
    }

    @SuppressWarnings("unused")
    private void onNativeAudioMetadata(String title, String artist, String album) {
        Callback cb = this.callback;
        if (cb != null) cb.onAudioMetadata(title, artist, album);
    }

    @SuppressWarnings("unused")
    private void onNativeAudioCoverArt(byte[] imageBytes) {
        Callback cb = this.callback;
        if (cb != null) cb.onAudioCoverArt(imageBytes);
    }
}
