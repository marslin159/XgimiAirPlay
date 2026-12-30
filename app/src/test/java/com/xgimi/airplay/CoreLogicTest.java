package com.xgimi.airplay;

import java.util.Map;

/**
 * Pure-Java unit tests verifying A/V lip-sync math, H.264/H.265 NAL unit parsing,
 * AirPlay dB volume conversion, AAC-ELD AudioSpecificConfig, and mDNS TXT parsing.
 */
public final class CoreLogicTest {

    private static int passed = 0;

    private static void assertTrue(String label, boolean condition) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        passed++;
    }

    private static void assertEquals(String label, long expected, long actual) {
        if (expected != actual) {
            throw new AssertionError("FAILED: " + label + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) {
        testAvSyncClockMirroringAndOffset();
        testAvSyncClockDiscontinuityAndAudioOnly();
        testNalUnitParserH264AndH265();
        testAirPlayVolumeDbMapping();
        testAacCsd0Headers();
        testTxtRecordParsingAndMacFormat();
        System.out.println("All " + passed + " unit assertions PASSED.");
    }

    private static void testAvSyncClockMirroringAndOffset() {
        AvSyncClock clock = new AvSyncClock();
        // Suppose remote NTP is 10_000 ms, and video arrives at local 10_200 ms (offset = +200 ms)
        long videoRemoteNs = 10_000_000_000L;
        long videoLocalNs  = 10_200_000_000L;
        clock.onVideoFrameArrived(videoRemoteNs, videoLocalNs);

        // iOS sends matching audio packet (remote NTP 10_000 ms) ~180 ms earlier, at local 10_020 ms
        long audioLocalNowNs = 10_020_000_000L;
        long playTimeNs = clock.computeAudioPlayoutTimeNs(videoRemoteNs, audioLocalNowNs);
        // Expected playout: 10_000 + 200 = 10_200 ms (waits 180 ms to match video arrival!)
        assertEquals("audio playout aligns with video arrival", 10_200_000_000L, playTimeNs);

        // Apply +40 ms user offset (e.g., to match projector display processing delay)
        clock.setUserOffsetMs(40);
        long shiftedPlayNs = clock.computeAudioPlayoutTimeNs(videoRemoteNs, audioLocalNowNs);
        assertEquals("user +40ms offset delays audio playout", 10_240_000_000L, shiftedPlayNs);

        // Apply -50 ms user offset (e.g., for Bluetooth speaker compensation)
        clock.setUserOffsetMs(-50);
        long advancedPlayNs = clock.computeAudioPlayoutTimeNs(videoRemoteNs, audioLocalNowNs);
        assertEquals("user -50ms offset advances audio playout", 10_150_000_000L, advancedPlayNs);
    }

    private static void testAvSyncClockDiscontinuityAndAudioOnly() {
        AvSyncClock clock = new AvSyncClock();
        clock.onVideoFrameArrived(1_000_000_000L, 1_100_000_000L);
        // Jump >50ms should snap immediately instead of slowly smoothing
        clock.onVideoFrameArrived(2_000_000_000L, 2_500_000_000L);
        long playNs = clock.computeAudioPlayoutTimeNs(2_000_000_000L, 2_300_000_000L);
        assertEquals("discontinuity snaps video offset", 2_500_000_000L, playNs);

        // More than 5 seconds without video -> falls back to audio-only jitter buffer (120 ms)
        long laterLocalNs = 10_000_000_000L;
        long audioOnlyPlayNs = clock.computeAudioPlayoutTimeNs(9_000_000_000L, laterLocalNs);
        assertEquals("audio-only fallback adds 120ms jitter buffer",
                laterLocalNs + 120_000_000L, audioOnlyPlayNs);
    }

    private static void testNalUnitParserH264AndH265() {
        byte[] h264Sps = new byte[]{0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28}; // NAL type 7
        byte[] h264Idr = new byte[]{0x00, 0x00, 0x00, 0x01, 0x65, (byte) 0x88, 0x00}; // NAL type 5
        byte[] h264NonIdr = new byte[]{0x00, 0x00, 0x01, 0x41, 0x10, 0x20};            // NAL type 1

        assertTrue("H.264 SPS detected as codec config", NalUnitParser.isCodecConfig(h264Sps, h264Sps.length, false));
        assertTrue("H.264 IDR detected as keyframe", NalUnitParser.isKeyFrame(h264Idr, h264Idr.length, false));
        assertTrue("H.264 P-slice is not keyframe", !NalUnitParser.isKeyFrame(h264NonIdr, h264NonIdr.length, false));

        // H.265 VPS = nal_type 32 -> header byte (32 << 1) = 0x40
        byte[] hevcVps = new byte[]{0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C};
        // H.265 IDR_W_RADL = nal_type 19 -> header byte (19 << 1) = 0x26
        byte[] hevcIdr = new byte[]{0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x00};

        assertTrue("H.265 VPS detected as codec config", NalUnitParser.isCodecConfig(hevcVps, hevcVps.length, true));
        assertTrue("H.265 IDR detected as keyframe", NalUnitParser.isKeyFrame(hevcIdr, hevcIdr.length, true));
    }

    private static void testAirPlayVolumeDbMapping() {
        assertTrue("Mute (-144 dB) maps to 0.0", AudioSyncPlayer.airPlayDbToLinearGain(-144.0f) == 0.0f);
        assertTrue("Full (0 dB) maps to 1.0", AudioSyncPlayer.airPlayDbToLinearGain(0.0f) == 1.0f);
        float halfDb = AudioSyncPlayer.airPlayDbToLinearGain(-6.0f);
        assertTrue("-6 dB maps near 0.501", halfDb > 0.49f && halfDb < 0.52f);
        float minus20Db = AudioSyncPlayer.airPlayDbToLinearGain(-20.0f);
        assertTrue("-20 dB maps near 0.1", minus20Db > 0.095f && minus20Db < 0.105f);
    }

    private static void testAacCsd0Headers() {
        byte[] eld = AudioSyncPlayer.buildAacCsd0(AudioSyncPlayer.CT_AAC_ELD);
        assertEquals("AAC-ELD CSD-0 length is 4 bytes", 4, eld.length);
        assertEquals("AAC-ELD byte 0", 0xF8, eld[0] & 0xFF);
        assertEquals("AAC-ELD byte 1", 0xE8, eld[1] & 0xFF);

        byte[] lc = AudioSyncPlayer.buildAacCsd0(AudioSyncPlayer.CT_AAC_LC);
        assertEquals("AAC-LC CSD-0 length is 2 bytes", 2, lc.length);
        assertEquals("AAC-LC byte 0", 0x12, lc[0] & 0xFF);
        assertEquals("AAC-LC byte 1", 0x10, lc[1] & 0xFF);
    }

    private static void testTxtRecordParsingAndMacFormat() {
        Map<String, String> txt = AirPlayNativeBridge.parseTxtRecords(
                "deviceid=AA:BB:CC:DD:EE:FF\nfeatures=0x5A7FFFF7,0x1E\nvv=2\n");
        assertEquals("Parsed 3 TXT keys", 3, txt.size());
        assertTrue("deviceid matches", "AA:BB:CC:DD:EE:FF".equals(txt.get("deviceid")));
        assertTrue("features matches", "0x5A7FFFF7,0x1E".equals(txt.get("features")));

        byte[] mac = new byte[]{0x02, (byte) 0xAB, 0x12, 0x34, 0x56, (byte) 0xEF};
        assertTrue("MAC with colons", "02:AB:12:34:56:EF".equals(PrefsManager.formatHardwareAddress(mac, true)));
        assertTrue("MAC without colons", "02AB123456EF".equals(PrefsManager.formatHardwareAddress(mac, false)));
    }
}
