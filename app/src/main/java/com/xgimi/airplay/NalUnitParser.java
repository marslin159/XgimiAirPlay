package com.xgimi.airplay;

/**
 * Lightweight Annex-B NAL unit inspector for H.264 (AVC) and H.265 (HEVC) AirPlay video streams.
 * Used to identify SPS/PPS/VPS codec config buffers and IDR keyframes for MediaCodec feeding.
 */
public final class NalUnitParser {

    private NalUnitParser() {}

    /**
     * Returns true if the Annex-B buffer contains codec configuration NAL units
     * (H.264 SPS=7 / PPS=8, or H.265 VPS=32 / SPS=33 / PPS=34).
     */
    public static boolean isCodecConfig(byte[] data, int length, boolean isHevc) {
        if (data == null || length < 5) {
            return false;
        }
        int offset = 0;
        while (offset + 4 < length) {
            int startCodeLen = findStartCodeLength(data, offset, length);
            if (startCodeLen > 0) {
                int nalHeaderPos = offset + startCodeLen;
                if (nalHeaderPos < length) {
                    int nalType = extractNalType(data[nalHeaderPos], isHevc);
                    if (isHevc) {
                        if (nalType == 32 || nalType == 33 || nalType == 34) {
                            return true;
                        }
                    } else {
                        if (nalType == 7 || nalType == 8) {
                            return true;
                        }
                    }
                }
                offset += startCodeLen + 1;
            } else {
                offset++;
            }
        }
        return false;
    }

    /**
     * Returns true if the Annex-B buffer contains an IDR / keyframe NAL unit.
     */
    public static boolean isKeyFrame(byte[] data, int length, boolean isHevc) {
        if (data == null || length < 5) {
            return false;
        }
        int offset = 0;
        while (offset + 4 < length) {
            int startCodeLen = findStartCodeLength(data, offset, length);
            if (startCodeLen > 0) {
                int nalHeaderPos = offset + startCodeLen;
                if (nalHeaderPos < length) {
                    int nalType = extractNalType(data[nalHeaderPos], isHevc);
                    if (isHevc) {
                        // HEVC IDR_W_RADL (19), IDR_N_LP (20), CRA_NUT (21)
                        if (nalType == 19 || nalType == 20 || nalType == 21) {
                            return true;
                        }
                    } else {
                        // H.264 IDR slice (5)
                        if (nalType == 5) {
                            return true;
                        }
                    }
                }
                offset += startCodeLen + 1;
            } else {
                offset++;
            }
        }
        return false;
    }

    /**
     * Checks whether the buffer starts with a standard Annex-B start code (0x000001 or 0x00000001).
     */
    public static boolean hasAnnexBStartCode(byte[] data, int length) {
        return findStartCodeLength(data, 0, length) > 0;
    }

    private static int findStartCodeLength(byte[] data, int offset, int length) {
        if (offset + 3 < length
                && data[offset] == 0
                && data[offset + 1] == 0
                && data[offset + 2] == 0
                && data[offset + 3] == 1) {
            return 4;
        }
        if (offset + 2 < length
                && data[offset] == 0
                && data[offset + 1] == 0
                && data[offset + 2] == 1) {
            return 3;
        }
        return 0;
    }

    private static int extractNalType(byte headerByte, boolean isHevc) {
        if (isHevc) {
            return (headerByte & 0x7E) >> 1;
        }
        return headerByte & 0x1F;
    }
}
