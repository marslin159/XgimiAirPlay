package com.xgimi.airplay;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hardware-accelerated H.264 (AVC) and H.265 (HEVC) video decoder using Android MediaCodec,
 * rendering zero-copy directly onto a SurfaceView Surface.
 *
 * <p>Designed for XGIMI projector SoCs (MTK / Amlogic / MStar):
 * - Automatically detects SPS/PPS/VPS config headers and caches them for clean recovery
 * - Reconfigures smoothly if the stream switches between H.264 and H.265 or Surface recreates
 * - Reports decoded video width/height changes so the projector UI maintains exact aspect ratio
 */
public final class VideoDecoder {

    private static final String TAG = "VideoDecoder";
    private static final int MAX_PENDING_PACKETS = 64;
    private static final long DEQUEUE_TIMEOUT_US = 10_000L;

    public interface VideoEventListener {
        void onVideoSizeChanged(int width, int height);
        void onVideoStatsUpdated(int fps, int width, int height, String codecName);
    }

    private static final class VideoPacket {
        final byte[] data;
        final int length;
        final long ptsUs;
        final boolean isHevc;
        final boolean isConfig;
        final boolean isKeyFrame;

        VideoPacket(byte[] data, int length, long ptsUs, boolean isHevc,
                    boolean isConfig, boolean isKeyFrame) {
            this.data = data;
            this.length = length;
            this.ptsUs = ptsUs;
            this.isHevc = isHevc;
            this.isConfig = isConfig;
            this.isKeyFrame = isKeyFrame;
        }
    }

    private final Object codecLock = new Object();
    private final ArrayBlockingQueue<VideoPacket> queue = new ArrayBlockingQueue<>(MAX_PENDING_PACKETS);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger droppedFrames = new AtomicInteger(0);

    private volatile Surface outputSurface;
    private volatile VideoEventListener listener;

    private MediaCodec codec;
    private boolean currentIsHevc = false;
    private int configuredWidth = 1920;
    private int configuredHeight = 1080;
    private byte[] cachedCsd;
    private boolean waitingForKeyFrame = true;

    private Thread feederThread;
    private Thread drainThread;

    // Telemetry
    private int framesRenderedInWindow = 0;
    private long lastStatsTsMs = 0L;
    private volatile int currentWidth = 0;
    private volatile int currentHeight = 0;
    private volatile int currentFps = 0;

    public void setListener(VideoEventListener listener) {
        this.listener = listener;
    }

    public void setSurface(Surface surface) {
        synchronized (codecLock) {
            if (this.outputSurface == surface) {
                return;
            }
            this.outputSurface = surface;
            if (surface == null) {
                releaseCodecLocked();
            } else if (running.get()) {
                // Re-init on new surface with cached SPS/PPS if available
                releaseCodecLocked();
                waitingForKeyFrame = true;
            }
        }
    }

    public void start(int initialWidth, int initialHeight) {
        if (running.getAndSet(true)) {
            return;
        }
        this.configuredWidth = initialWidth > 0 ? initialWidth : 1920;
        this.configuredHeight = initialHeight > 0 ? initialHeight : 1080;
        this.waitingForKeyFrame = true;
        this.droppedFrames.set(0);
        this.queue.clear();

        feederThread = new Thread(this::feedLoop, "XgimiVideoFeeder");
        feederThread.setPriority(Thread.MAX_PRIORITY);
        feederThread.start();

        drainThread = new Thread(this::drainLoop, "XgimiVideoDrain");
        drainThread.setPriority(Thread.MAX_PRIORITY);
        drainThread.start();
    }

    public void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        queue.clear();
        if (feederThread != null) {
            feederThread.interrupt();
            feederThread = null;
        }
        if (drainThread != null) {
            drainThread.interrupt();
            drainThread = null;
        }
        synchronized (codecLock) {
            releaseCodecLocked();
            cachedCsd = null;
        }
    }

    public void flush() {
        queue.clear();
        synchronized (codecLock) {
            if (codec != null) {
                try {
                    codec.flush();
                    waitingForKeyFrame = true;
                } catch (IllegalStateException e) {
                    Log.w(TAG, "Codec flush failed, releasing", e);
                    releaseCodecLocked();
                }
            }
        }
    }

    public void submitFrame(byte[] data, int length, long ptsUs, boolean isHevc) {
        if (!running.get() || data == null || length <= 0) {
            return;
        }
        boolean isConfig = NalUnitParser.isCodecConfig(data, length, isHevc);
        boolean isKeyFrame = NalUnitParser.isKeyFrame(data, length, isHevc);

        // Make a defensive copy because the native JNI buffer may be reused on return
        byte[] copy = new byte[length];
        System.arraycopy(data, 0, copy, 0, length);

        if (isConfig) {
            synchronized (codecLock) {
                cachedCsd = copy;
            }
        }

        VideoPacket packet = new VideoPacket(copy, length, ptsUs, isHevc, isConfig, isKeyFrame);
        if (!queue.offer(packet)) {
            // Drop oldest non-config frame if queue backs up under heavy Wi-Fi burst
            VideoPacket evicted = queue.poll();
            if (evicted != null) {
                droppedFrames.incrementAndGet();
            }
            queue.offer(packet);
        }
    }

    public int getDroppedFrames() {
        return droppedFrames.get();
    }

    public int getCurrentFps() {
        return currentFps;
    }

    private void feedLoop() {
        while (running.get()) {
            VideoPacket packet;
            try {
                packet = queue.take();
            } catch (InterruptedException e) {
                break;
            }

            synchronized (codecLock) {
                Surface surface = outputSurface;
                if (surface == null || !surface.isValid()) {
                    continue;
                }

                if (codec == null || currentIsHevc != packet.isHevc) {
                    if (!initCodecLocked(surface, packet.isHevc)) {
                        continue;
                    }
                    // If we already have cached SPS/PPS and this packet is not config, feed CSD first
                    if (!packet.isConfig && cachedCsd != null) {
                        queueBufferLocked(cachedCsd, cachedCsd.length, 0L,
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                    }
                }

                if (waitingForKeyFrame && !packet.isConfig && !packet.isKeyFrame) {
                    // Wait until an IDR frame arrives after flush/init to avoid green artifacts
                    continue;
                }
                if (packet.isKeyFrame) {
                    waitingForKeyFrame = false;
                }

                int flags = 0;
                if (packet.isConfig) {
                    flags |= MediaCodec.BUFFER_FLAG_CODEC_CONFIG;
                }
                if (packet.isKeyFrame) {
                    flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                }
                queueBufferLocked(packet.data, packet.length, packet.ptsUs, flags);
            }
        }
    }

    private void queueBufferLocked(byte[] data, int length, long ptsUs, int flags) {
        if (codec == null) {
            return;
        }
        try {
            int inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US);
            if (inputIndex >= 0) {
                ByteBuffer inputBuffer = codec.getInputBuffer(inputIndex);
                if (inputBuffer != null) {
                    inputBuffer.clear();
                    if (inputBuffer.capacity() < length) {
                        Log.w(TAG, "Input buffer too small (" + inputBuffer.capacity() + " < " + length + ")");
                        codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0);
                        return;
                    }
                    inputBuffer.put(data, 0, length);
                    codec.queueInputBuffer(inputIndex, 0, length, ptsUs, flags);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error queueing video frame", e);
            releaseCodecLocked();
            waitingForKeyFrame = true;
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        lastStatsTsMs = System.currentTimeMillis();

        while (running.get()) {
            MediaCodec activeCodec;
            synchronized (codecLock) {
                activeCodec = codec;
            }
            if (activeCodec == null) {
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }

            try {
                int outIndex = activeCodec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US);
                if (outIndex >= 0) {
                    // Render immediately to Surface; AvSyncClock paces audio to match video arrival
                    activeCodec.releaseOutputBuffer(outIndex, true);
                    recordFrameRendered();
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat format = activeCodec.getOutputFormat();
                    int w = format.getInteger(MediaFormat.KEY_WIDTH);
                    int h = format.getInteger(MediaFormat.KEY_HEIGHT);
                    if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
                        w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
                    }
                    if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
                        h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
                    }
                    currentWidth = w;
                    currentHeight = h;
                    Log.i(TAG, "Decoded video size changed: " + w + "x" + h);
                    VideoEventListener cb = listener;
                    if (cb != null) {
                        cb.onVideoSizeChanged(w, h);
                    }
                }
            } catch (IllegalStateException e) {
                // Codec may have been reset or released by feeder thread
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    private void recordFrameRendered() {
        framesRenderedInWindow++;
        long nowMs = System.currentTimeMillis();
        long elapsedMs = nowMs - lastStatsTsMs;
        if (elapsedMs >= 1000L) {
            currentFps = (int) ((framesRenderedInWindow * 1000L) / elapsedMs);
            framesRenderedInWindow = 0;
            lastStatsTsMs = nowMs;
            VideoEventListener cb = listener;
            if (cb != null) {
                cb.onVideoStatsUpdated(
                        currentFps,
                        currentWidth > 0 ? currentWidth : configuredWidth,
                        currentHeight > 0 ? currentHeight : configuredHeight,
                        currentIsHevc ? "HEVC (H.265)" : "AVC (H.264)"
                );
            }
        }
    }

    private boolean initCodecLocked(Surface surface, boolean isHevc) {
        releaseCodecLocked();
        String mime = isHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        try {
            MediaCodec newCodec = MediaCodec.createDecoderByType(mime);
            MediaFormat format = MediaFormat.createVideoFormat(mime, configuredWidth, configuredHeight);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
            // Request low-latency hardware decoding where supported by projector SoC
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }

            try {
                newCodec.configure(format, surface, null, 0);
            } catch (Exception fallbackEx) {
                // Some older MTK/MStar TV decoders reject optional keys; retry with minimal format
                Log.w(TAG, "Retrying MediaCodec configure with minimal format", fallbackEx);
                MediaFormat minimal = MediaFormat.createVideoFormat(mime, configuredWidth, configuredHeight);
                newCodec.configure(minimal, surface, null, 0);
            }

            newCodec.start();
            codec = newCodec;
            currentIsHevc = isHevc;
            waitingForKeyFrame = true;
            Log.i(TAG, "Hardware VideoDecoder started (" + mime + " " + configuredWidth + "x" + configuredHeight + ")");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize VideoDecoder for " + mime, e);
            releaseCodecLocked();
            return false;
        }
    }

    private void releaseCodecLocked() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = null;
        }
    }
}
