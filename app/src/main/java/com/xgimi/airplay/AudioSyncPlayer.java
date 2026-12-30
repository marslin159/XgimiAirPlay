package com.xgimi.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Timestamp-paced AirPlay audio decoder & player with jitter buffering and volume sync.
 *
 * <p>Supports:
 * - AAC-ELD (compression type ct=8): primary AirPlay Screen Mirroring audio (44.1 kHz, stereo, 480 samples)
 * - AAC-LC  (compression type ct=4): AirPlay secondary / web video audio (44.1 kHz, stereo)
 * - PCM     (compression type ct=1): uncompressed PCM passthrough
 *
 * <p>Each packet is ordered and paced by {@link AvSyncClock} so audio lands synchronously with
 * hardware-decoded video frames on the projector screen, absorbing Wi-Fi jitter without crackles.
 */
public final class AudioSyncPlayer {

    private static final String TAG = "AudioSyncPlayer";

    public static final int CT_PCM = 1;
    public static final int CT_ALAC = 2;
    public static final int CT_AAC_LC = 4;
    public static final int CT_AAC_ELD = 8;

    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL_COUNT = 2;
    private static final int MAX_QUEUE_PACKETS = 180; // ~2 seconds of AAC-ELD frames
    private static final long MAX_LATE_DROP_NS = 120_000_000L; // Drop packets >120ms behind
    private static final long MAX_EARLY_WAIT_NS = 1_500_000_000L; // Clamp bogus future timestamps

    private static final class AudioPacket implements Comparable<AudioPacket> {
        final byte[] data;
        final int length;
        final int codecType;
        final long targetPlayTimeNs;
        final long sequence;

        AudioPacket(byte[] data, int length, int codecType, long targetPlayTimeNs, long sequence) {
            this.data = data;
            this.length = length;
            this.codecType = codecType;
            this.targetPlayTimeNs = targetPlayTimeNs;
            this.sequence = sequence;
        }

        @Override
        public int compareTo(AudioPacket other) {
            int cmp = Long.compare(this.targetPlayTimeNs, other.targetPlayTimeNs);
            return cmp != 0 ? cmp : Long.compare(this.sequence, other.sequence);
        }
    }

    private final AvSyncClock syncClock;
    private final PriorityBlockingQueue<AudioPacket> queue = new PriorityBlockingQueue<>(MAX_QUEUE_PACKETS);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger droppedLatePackets = new AtomicInteger(0);
    private final AtomicInteger underrunCount = new AtomicInteger(0);
    private final Object decoderLock = new Object();

    private MediaCodec aacDecoder;
    private int currentCodecType = -1;
    private AudioTrack audioTrack;
    private Thread playoutThread;

    private long packetSequence = 0L;
    private volatile float linearGain = 1.0f;
    private volatile String activeFormatLabel = "Idle";

    public AudioSyncPlayer(AvSyncClock syncClock) {
        this.syncClock = syncClock;
    }

    public void start() {
        if (running.getAndSet(true)) {
            return;
        }
        queue.clear();
        droppedLatePackets.set(0);
        underrunCount.set(0);
        initAudioTrack();

        playoutThread = new Thread(this::playoutLoop, "XgimiAudioPlayout");
        playoutThread.setPriority(Thread.MAX_PRIORITY);
        playoutThread.start();
    }

    public void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        queue.clear();
        if (playoutThread != null) {
            playoutThread.interrupt();
            playoutThread = null;
        }
        synchronized (decoderLock) {
            releaseDecoderLocked();
        }
        releaseAudioTrack();
        activeFormatLabel = "Idle";
    }

    /**
     * Immediately drops stale buffered packets (called on AirPlay FLUSH during pause/seek).
     */
    public void flush() {
        queue.clear();
        synchronized (decoderLock) {
            if (aacDecoder != null) {
                try {
                    aacDecoder.flush();
                } catch (Exception e) {
                    Log.w(TAG, "AAC decoder flush failed, recreating", e);
                    releaseDecoderLocked();
                }
            }
        }
        AudioTrack track = audioTrack;
        if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
            try {
                track.pause();
                track.flush();
                track.play();
            } catch (IllegalStateException ignored) {
            }
        }
    }

    /**
     * Maps AirPlay volume in decibels (-30.0 .. 0.0 dB, or -144.0 for mute) to linear AudioTrack gain.
     */
    public void setAirPlayVolumeDb(float volumeDb) {
        float gain = airPlayDbToLinearGain(volumeDb);
        this.linearGain = gain;
        AudioTrack track = audioTrack;
        if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
            try {
                track.setVolume(gain);
            } catch (IllegalStateException ignored) {
            }
        }
    }

    public static float airPlayDbToLinearGain(float volumeDb) {
        if (volumeDb <= -144.0f) {
            return 0.0f;
        }
        if (volumeDb >= 0.0f) {
            return 1.0f;
        }
        // Standard decibel-to-amplitude conversion: 10^(dB / 20)
        float gain = (float) Math.pow(10.0, volumeDb / 20.0);
        return Math.max(0.0f, Math.min(1.0f, gain));
    }

    /**
     * Builds the exact ISO 14496-3 AudioSpecificConfig (CSD-0) needed by Android MediaCodec
     * for AirPlay AAC-ELD (44.1kHz, 2ch, 480 samples) or AAC-LC (44.1kHz, 2ch, 1024 samples).
     */
    public static byte[] buildAacCsd0(int codecType) {
        if (codecType == CT_AAC_ELD) {
            // AudioObjectType=39 (ER AAC ELD), 44100 Hz (index=4), 2ch, frameLengthFlag=1 (480 samples)
            return new byte[]{(byte) 0xF8, (byte) 0xE8, (byte) 0x50, (byte) 0x00};
        }
        // AAC-LC: AudioObjectType=2, 44100 Hz (index=4), 2ch
        return new byte[]{(byte) 0x12, (byte) 0x10};
    }

    public void submitAudioPacket(byte[] data, int length, long remoteNtpNs, int codecType) {
        if (!running.get() || data == null || length <= 0) {
            return;
        }
        if (codecType == CT_ALAC) {
            // Native ALAC-to-PCM decoding can be wired via libavcodec/alac; avoid feeding ALAC to AAC decoder
            activeFormatLabel = "ALAC (需原生解碼)";
            return;
        }

        long nowNs = System.nanoTime();
        long targetPlayNs = syncClock.computeAudioPlayoutTimeNs(remoteNtpNs, nowNs);

        byte[] copy = new byte[length];
        System.arraycopy(data, 0, copy, 0, length);

        if (queue.size() >= MAX_QUEUE_PACKETS) {
            queue.poll();
            droppedLatePackets.incrementAndGet();
        }
        queue.offer(new AudioPacket(copy, length, codecType, targetPlayNs, ++packetSequence));
    }

    public int getQueueDepth() {
        return queue.size();
    }

    public int getDroppedLatePackets() {
        return droppedLatePackets.get();
    }

    public int getUnderrunCount() {
        AudioTrack track = audioTrack;
        if (track != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                return track.getUnderrunCount();
            } catch (IllegalStateException ignored) {
            }
        }
        return underrunCount.get();
    }

    public String getActiveFormatLabel() {
        return activeFormatLabel;
    }

    private void playoutLoop() {
        MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
        byte[] pcmScratch = new byte[16384];

        while (running.get()) {
            AudioPacket packet;
            try {
                packet = queue.take();
            } catch (InterruptedException e) {
                break;
            }

            long nowNs = System.nanoTime();
            long waitNs = packet.targetPlayTimeNs - nowNs;

            if (waitNs < -MAX_LATE_DROP_NS) {
                // Packet arrived too late; drop to catch up with video lip-sync
                droppedLatePackets.incrementAndGet();
                continue;
            }

            if (waitNs > 2_000_000L) {
                long clampedWaitNs = Math.min(waitNs, MAX_EARLY_WAIT_NS);
                long sleepMs = clampedWaitNs / 1_000_000L;
                int sleepNs = (int) (clampedWaitNs % 1_000_000L);
                try {
                    Thread.sleep(sleepMs, sleepNs);
                } catch (InterruptedException e) {
                    break;
                }
            }

            if (packet.codecType == CT_PCM) {
                activeFormatLabel = "PCM 44.1kHz";
                writePcmToTrack(packet.data, packet.length);
                continue;
            }

            synchronized (decoderLock) {
                if (aacDecoder == null || currentCodecType != packet.codecType) {
                    if (!initAacDecoderLocked(packet.codecType)) {
                        continue;
                    }
                }
                decodeAndPlayAacLocked(packet.data, packet.length, outInfo, pcmScratch);
            }
        }
    }

    private void decodeAndPlayAacLocked(byte[] data, int length,
                                        MediaCodec.BufferInfo outInfo, byte[] pcmScratch) {
        if (aacDecoder == null) {
            return;
        }
        try {
            int inIdx = aacDecoder.dequeueInputBuffer(5_000L);
            if (inIdx >= 0) {
                ByteBuffer inBuf = aacDecoder.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    int toCopy = Math.min(length, inBuf.capacity());
                    inBuf.put(data, 0, toCopy);
                    aacDecoder.queueInputBuffer(inIdx, 0, toCopy, 0L, 0);
                }
            }

            int outIdx;
            while ((outIdx = aacDecoder.dequeueOutputBuffer(outInfo, 2_000L)) >= 0) {
                ByteBuffer outBuf = aacDecoder.getOutputBuffer(outIdx);
                if (outBuf != null && outInfo.size > 0) {
                    outBuf.position(outInfo.offset);
                    outBuf.limit(outInfo.offset + outInfo.size);
                    byte[] pcm = outInfo.size <= pcmScratch.length
                            ? pcmScratch
                            : new byte[outInfo.size];
                    outBuf.get(pcm, 0, outInfo.size);
                    writePcmToTrack(pcm, outInfo.size);
                }
                aacDecoder.releaseOutputBuffer(outIdx, false);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error decoding AAC packet", e);
            releaseDecoderLocked();
        }
    }

    private void writePcmToTrack(byte[] pcm, int length) {
        AudioTrack track = audioTrack;
        if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
            return;
        }
        try {
            int written = track.write(pcm, 0, length, AudioTrack.WRITE_BLOCKING);
            if (written < 0) {
                Log.w(TAG, "AudioTrack write error: " + written);
            }
        } catch (IllegalStateException ignored) {
        }
    }

    private void initAudioTrack() {
        releaseAudioTrack();
        int minBufSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        // Use 4x min buffer for smooth jitter resilience on Wi-Fi projectors
        int bufferSize = Math.max(minBufSize * 4, 32768);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build();

        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();

        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

        audioTrack.setVolume(linearGain);
        audioTrack.play();
        Log.i(TAG, "AudioTrack initialized (44.1kHz stereo, buffer=" + bufferSize + " bytes)");
    }

    private void releaseAudioTrack() {
        if (audioTrack != null) {
            try {
                audioTrack.stop();
            } catch (Exception ignored) {
            }
            try {
                audioTrack.release();
            } catch (Exception ignored) {
            }
            audioTrack = null;
        }
    }

    private boolean initAacDecoderLocked(int codecType) {
        releaseDecoderLocked();
        try {
            MediaCodec decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT);
            format.setInteger(MediaFormat.KEY_IS_ADTS, 0);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    codecType == CT_AAC_ELD
                            ? MediaCodecInfo.CodecProfileLevel.AACObjectELD
                            : MediaCodecInfo.CodecProfileLevel.AACObjectLC);

            byte[] csd0 = buildAacCsd0(codecType);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));

            decoder.configure(format, null, null, 0);
            decoder.start();
            aacDecoder = decoder;
            currentCodecType = codecType;
            activeFormatLabel = (codecType == CT_AAC_ELD) ? "AAC-ELD 44.1kHz" : "AAC-LC 44.1kHz";
            Log.i(TAG, "MediaCodec audio decoder started: " + activeFormatLabel);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to start AAC MediaCodec for codecType=" + codecType, e);
            releaseDecoderLocked();
            return false;
        }
    }

    private void releaseDecoderLocked() {
        if (aacDecoder != null) {
            try {
                aacDecoder.stop();
            } catch (Exception ignored) {
            }
            try {
                aacDecoder.release();
            } catch (Exception ignored) {
            }
            aacDecoder = null;
            currentCodecType = -1;
        }
    }
}
