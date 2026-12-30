package com.xgimi.airplay;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/**
 * Persistent preferences for the XGIMI AirPlay Receiver.
 */
public final class PrefsManager {

    private static final String PREFS_NAME = "xgimi_airplay_prefs";
    private static final String KEY_RECEIVER_NAME = "receiver_name";
    private static final String KEY_RESOLUTION_1080P = "resolution_1080p";
    private static final String KEY_HEVC_ENABLED = "hevc_enabled";
    private static final String KEY_AV_OFFSET_MS = "av_offset_ms";
    private static final String KEY_SCALE_FILL = "scale_fill";
    private static final String KEY_SHOW_HUD = "show_hud";
    private static final String KEY_HW_ADDR = "hw_addr_hex";

    public static final String[] PRESET_NAMES = new String[]{
            "極米投影機",
            "客廳極米投影機",
            "臥室極米投影機",
            "XGIMI-AirPlay"
    };

    private final SharedPreferences prefs;

    public PrefsManager(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getReceiverName() {
        return prefs.getString(KEY_RECEIVER_NAME, PRESET_NAMES[0]);
    }

    public void setReceiverName(String name) {
        if (name != null && !name.trim().isEmpty()) {
            prefs.edit().putString(KEY_RECEIVER_NAME, name.trim()).apply();
        }
    }

    public String cycleReceiverName() {
        String current = getReceiverName();
        for (int i = 0; i < PRESET_NAMES.length; i++) {
            if (PRESET_NAMES[i].equals(current)) {
                String next = PRESET_NAMES[(i + 1) % PRESET_NAMES.length];
                setReceiverName(next);
                return next;
            }
        }
        setReceiverName(PRESET_NAMES[0]);
        return PRESET_NAMES[0];
    }

    public boolean is1080p() {
        return prefs.getBoolean(KEY_RESOLUTION_1080P, true);
    }

    public void set1080p(boolean enabled) {
        prefs.edit().putBoolean(KEY_RESOLUTION_1080P, enabled).apply();
    }

    public int getTargetWidth() {
        return is1080p() ? 1920 : 1280;
    }

    public int getTargetHeight() {
        return is1080p() ? 1080 : 720;
    }

    public boolean isHevcEnabled() {
        return prefs.getBoolean(KEY_HEVC_ENABLED, true);
    }

    public void setHevcEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_HEVC_ENABLED, enabled).apply();
    }

    public int getAvOffsetMs() {
        return prefs.getInt(KEY_AV_OFFSET_MS, 0);
    }

    public void setAvOffsetMs(int offsetMs) {
        int clamped = Math.max(-500, Math.min(500, offsetMs));
        prefs.edit().putInt(KEY_AV_OFFSET_MS, clamped).apply();
    }

    public boolean isScaleFill() {
        return prefs.getBoolean(KEY_SCALE_FILL, false);
    }

    public void setScaleFill(boolean fill) {
        prefs.edit().putBoolean(KEY_SCALE_FILL, fill).apply();
    }

    public boolean isShowHud() {
        return prefs.getBoolean(KEY_SHOW_HUD, false);
    }

    public void setShowHud(boolean show) {
        prefs.edit().putBoolean(KEY_SHOW_HUD, show).apply();
    }

    /**
     * Returns a stable 6-byte locally administered hardware address (used as AirPlay device ID)
     * so iPhones recognize the same XGIMI projector across reboots.
     */
    public byte[] getOrCreateHardwareAddress() {
        String hex = prefs.getString(KEY_HW_ADDR, null);
        if (hex != null && hex.length() == 12) {
            byte[] parsed = parseHexBytes(hex);
            if (parsed != null) {
                return parsed;
            }
        }
        byte[] mac = new byte[6];
        new SecureRandom().nextBytes(mac);
        // Set locally-administered bit (0x02), clear multicast bit (0x01)
        mac[0] = (byte) ((mac[0] & 0xFE) | 0x02);
        StringBuilder sb = new StringBuilder(12);
        for (byte b : mac) {
            sb.append(String.format("%02X", b & 0xFF));
        }
        prefs.edit().putString(KEY_HW_ADDR, sb.toString()).apply();
        return mac;
    }

    public static String formatHardwareAddress(byte[] mac, boolean withColons) {
        if (mac == null || mac.length != 6) {
            return withColons ? "02:00:00:00:00:01" : "020000000001";
        }
        StringBuilder sb = new StringBuilder(withColons ? 17 : 12);
        for (int i = 0; i < 6; i++) {
            if (withColons && i > 0) {
                sb.append(':');
            }
            sb.append(String.format("%02X", mac[i] & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] parseHexBytes(String hex) {
        try {
            byte[] out = new byte[6];
            for (int i = 0; i < 6; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
