package com.xgimi.airplay;

/**
 * NTP-aligned Audio/Video Lip-Sync clock tailored for AirPlay mirroring on Android projectors.
 *
 * <p>In AirPlay Mirroring, iOS sends AAC-ELD audio packets roughly 150-220 ms ahead of the
 * corresponding H.264/H.265 video frames (using shared remote NTP timestamps).
 * Instead of delaying video (which adds visual latency), this clock tracks the smoothed
 * arrival offset of video frames:
 *
 * <pre>
 *   videoArrivalOffsetNs = smoothed(localArrivalNs - videoRemoteNtpNs)
 *   audioTargetPlayNs    = audioRemoteNtpNs + videoArrivalOffsetNs + userOffsetNs
 * </pre>
 *
 * <p>For audio-only AirPlay sessions (no recent video frames in the last 5 seconds), audio falls
 * back to pacing smoothly relative to its own arrival clock with a small jitter buffer.
 */
public final class AvSyncClock {

    private static final long VIDEO_FRESH_WINDOW_NS = 5_000_000_000L; // 5 seconds
    private static final long DISCONTINUITY_THRESHOLD_NS = 50_000_000L; // 50 ms
    private static final long AUDIO_ONLY_JITTER_BUFFER_NS = 120_000_000L; // 120 ms

    private final Object lock = new Object();

    // Smoothed (localNowNs - videoRemoteNtpNs)
    private boolean hasVideoAnchor = false;
    private long smoothedVideoOffsetNs = 0L;
    private long lastVideoLocalArrivalNs = 0L;

    // Fallback anchor for audio-only sessions
    private boolean hasAudioOnlyAnchor = false;
    private long smoothedAudioOnlyOffsetNs = 0L;

    // User-adjustable A/V offset in nanoseconds (positive delays audio, negative advances audio)
    private volatile long userOffsetNs = 0L;

    // Telemetry
    private volatile long lastMeasuredDriftMs = 0L;

    public void reset() {
        synchronized (lock) {
            hasVideoAnchor = false;
            smoothedVideoOffsetNs = 0L;
            lastVideoLocalArrivalNs = 0L;
            hasAudioOnlyAnchor = false;
            smoothedAudioOnlyOffsetNs = 0L;
            lastMeasuredDriftMs = 0L;
        }
    }

    public void setUserOffsetMs(int offsetMs) {
        int clamped = Math.max(-500, Math.min(500, offsetMs));
        this.userOffsetNs = clamped * 1_000_000L;
    }

    public int getUserOffsetMs() {
        return (int) (this.userOffsetNs / 1_000_000L);
    }

    public long getLastMeasuredDriftMs() {
        return lastMeasuredDriftMs;
    }

    /**
     * Records arrival of a video frame carrying its remote NTP timestamp (in nanoseconds).
     */
    public void onVideoFrameArrived(long remoteNtpNs, long localArrivalNs) {
        if (remoteNtpNs <= 0L) {
            return;
        }
        synchronized (lock) {
            long sampleOffsetNs = localArrivalNs - remoteNtpNs;
            if (!hasVideoAnchor) {
                smoothedVideoOffsetNs = sampleOffsetNs;
                hasVideoAnchor = true;
            } else {
                long diff = sampleOffsetNs - smoothedVideoOffsetNs;
                if (diff > DISCONTINUITY_THRESHOLD_NS || diff < -DISCONTINUITY_THRESHOLD_NS) {
                    // Clock correction or new stream discontinuity: snap immediately.
                    smoothedVideoOffsetNs = sampleOffsetNs;
                } else {
                    // Exponential moving average (alpha = 1/32) to filter Wi-Fi jitter.
                    smoothedVideoOffsetNs += diff >> 5;
                }
            }
            lastVideoLocalArrivalNs = localArrivalNs;
        }
    }

    /**
     * Computes the local monotonic clock timestamp (in nanoseconds, matching System.nanoTime())
     * when the given audio packet should be written to AudioTrack for lip-sync.
     */
    public long computeAudioPlayoutTimeNs(long audioRemoteNtpNs, long localNowNs) {
        synchronized (lock) {
            boolean videoFresh = hasVideoAnchor
                    && (localNowNs - lastVideoLocalArrivalNs) < VIDEO_FRESH_WINDOW_NS;

            if (audioRemoteNtpNs <= 0L) {
                return localNowNs + 20_000_000L + userOffsetNs;
            }

            if (videoFresh) {
                hasAudioOnlyAnchor = false;
                long targetNs = audioRemoteNtpNs + smoothedVideoOffsetNs + userOffsetNs;
                lastMeasuredDriftMs = (targetNs - localNowNs) / 1_000_000L;
                return targetNs;
            }

            // Audio-only mode (music casting without mirroring video)
            long sampleOffset = localNowNs - audioRemoteNtpNs;
            if (!hasAudioOnlyAnchor) {
                smoothedAudioOnlyOffsetNs = sampleOffset;
                hasAudioOnlyAnchor = true;
            } else {
                long diff = sampleOffset - smoothedAudioOnlyOffsetNs;
                if (diff > 150_000_000L || diff < -150_000_000L) {
                    smoothedAudioOnlyOffsetNs = sampleOffset;
                } else {
                    smoothedAudioOnlyOffsetNs += diff >> 5;
                }
            }
            long targetNs = audioRemoteNtpNs + smoothedAudioOnlyOffsetNs
                    + AUDIO_ONLY_JITTER_BUFFER_NS + userOffsetNs;
            lastMeasuredDriftMs = (targetNs - localNowNs) / 1_000_000L;
            return targetNs;
        }
    }
}
