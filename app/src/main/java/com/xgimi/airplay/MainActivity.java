package com.xgimi.airplay;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Main projector UI for XGIMI GMUI / INUI & Android TV.
 *
 * <p>Remote control shortcuts (D-pad):
 * - OK / MENU (during mirroring): toggle settings overlay
 * - LEFT / RIGHT (during mirroring): live A/V lip-sync offset (-500ms .. +500ms, step 10ms)
 * - UP / DOWN (during mirroring): toggle Fit (原始比例) vs Fill (全螢幕裁切)
 * - BACK: close settings overlay (or exit activity while keeping AirPlayService running)
 */
public final class MainActivity extends Activity
        implements SurfaceHolder.Callback, AirPlayService.UiListener {

    private static final int AV_OFFSET_STEP_MS = 10;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideOsdRunnable = () -> {
        if (this.tvOsdToast != null) {
            this.tvOsdToast.setVisibility(View.GONE);
        }
    };

    private PrefsManager prefs;
    private AirPlayService airPlayService;
    private boolean serviceBound = false;

    private AspectRatioFrameLayout videoContainer;
    private SurfaceView mirrorSurface;
    private LinearLayout standbyPanel;
    private LinearLayout audioOnlyPanel;
    private LinearLayout settingsOverlay;

    private TextView tvReceiverName;
    private TextView tvNetworkInfo;
    private TextView tvServiceStatus;
    private TextView tvAvSyncSummary;
    private TextView tvTrackTitle;
    private TextView tvTrackArtist;
    private ImageView ivCoverArt;
    private TextView tvOsdToast;
    private TextView tvStatsHud;

    private Button btnOpenSettings;
    private Button btnRestartQuick;
    private Button btnSettingResolution;
    private Button btnSettingHevc;
    private Button btnSettingAvOffset;
    private Button btnSettingScale;
    private Button btnSettingHud;
    private Button btnSettingName;
    private Button btnSettingClose;

    private boolean isMirroringVideo = false;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            AirPlayService.LocalBinder localBinder = (AirPlayService.LocalBinder) binder;
            airPlayService = localBinder.getService();
            serviceBound = true;
            airPlayService.setUiListener(MainActivity.this);
            SurfaceHolder holder = mirrorSurface.getHolder();
            if (holder.getSurface() != null && holder.getSurface().isValid()) {
                airPlayService.attachVideoSurface(holder.getSurface());
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
            airPlayService = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        prefs = new PrefsManager(this);
        bindViews();
        wireButtons();
        refreshStandbyInfo();
        applyImmersiveFullscreen();

        // Start foreground service so AirPlay remains active even if user returns to GMUI home
        Intent serviceIntent = new Intent(this, AirPlayService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        refreshStandbyInfo();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(hideOsdRunnable);
        if (serviceBound && airPlayService != null) {
            airPlayService.setUiListener(null);
            airPlayService.attachVideoSurface(null);
            unbindService(serviceConnection);
            serviceBound = false;
        }
        super.onDestroy();
    }

    private void bindViews() {
        videoContainer = findViewById(R.id.video_container);
        mirrorSurface = findViewById(R.id.mirror_surface);
        standbyPanel = findViewById(R.id.standby_panel);
        audioOnlyPanel = findViewById(R.id.audio_only_panel);
        settingsOverlay = findViewById(R.id.settings_overlay);

        tvReceiverName = findViewById(R.id.tv_receiver_name);
        tvNetworkInfo = findViewById(R.id.tv_network_info);
        tvServiceStatus = findViewById(R.id.tv_service_status);
        tvAvSyncSummary = findViewById(R.id.tv_av_sync_summary);
        tvTrackTitle = findViewById(R.id.tv_track_title);
        tvTrackArtist = findViewById(R.id.tv_track_artist);
        ivCoverArt = findViewById(R.id.iv_cover_art);
        tvOsdToast = findViewById(R.id.tv_osd_toast);
        tvStatsHud = findViewById(R.id.tv_stats_hud);

        btnOpenSettings = findViewById(R.id.btn_open_settings);
        btnRestartQuick = findViewById(R.id.btn_restart_quick);
        btnSettingResolution = findViewById(R.id.btn_setting_resolution);
        btnSettingHevc = findViewById(R.id.btn_setting_hevc);
        btnSettingAvOffset = findViewById(R.id.btn_setting_av_offset);
        btnSettingScale = findViewById(R.id.btn_setting_scale);
        btnSettingHud = findViewById(R.id.btn_setting_hud);
        btnSettingName = findViewById(R.id.btn_setting_name);
        btnSettingClose = findViewById(R.id.btn_setting_close);

        mirrorSurface.getHolder().addCallback(this);
        videoContainer.setFillMode(prefs.isScaleFill());
    }

    private void wireButtons() {
        btnOpenSettings.setOnClickListener(v -> showSettingsOverlay(true));
        btnRestartQuick.setOnClickListener(v -> {
            if (airPlayService != null) {
                airPlayService.restartReceiverStack();
                showOsdToast("已重新廣播 AirPlay 服務");
            }
        });

        btnSettingResolution.setOnClickListener(v -> {
            prefs.set1080p(!prefs.is1080p());
            refreshSettingsLabels();
            refreshStandbyInfo();
            restartServiceIfBound("解析度已切換為 " + (prefs.is1080p() ? "1080p@60" : "720p@60"));
        });

        btnSettingHevc.setOnClickListener(v -> {
            prefs.setHevcEnabled(!prefs.isHevcEnabled());
            refreshSettingsLabels();
            refreshStandbyInfo();
            restartServiceIfBound("H.265 (HEVC) 已" + (prefs.isHevcEnabled() ? "開啟" : "關閉"));
        });

        btnSettingAvOffset.setOnClickListener(v -> adjustAvOffsetMs(AV_OFFSET_STEP_MS));

        btnSettingScale.setOnClickListener(v -> {
            toggleScaleMode();
            refreshSettingsLabels();
        });

        btnSettingHud.setOnClickListener(v -> {
            boolean show = !prefs.isShowHud();
            prefs.setShowHud(show);
            tvStatsHud.setVisibility(show && isMirroringVideo ? View.VISIBLE : View.GONE);
            refreshSettingsLabels();
        });

        btnSettingName.setOnClickListener(v -> {
            String newName = prefs.cycleReceiverName();
            refreshSettingsLabels();
            refreshStandbyInfo();
            restartServiceIfBound("裝置名稱已切換為：" + newName);
        });

        btnSettingClose.setOnClickListener(v -> showSettingsOverlay(false));
        btnOpenSettings.requestFocus();
    }

    private void restartServiceIfBound(String toastMsg) {
        if (airPlayService != null) {
            airPlayService.restartReceiverStack();
        }
        showOsdToast(toastMsg);
    }

    private void refreshStandbyInfo() {
        tvReceiverName.setText(prefs.getReceiverName());
        tvNetworkInfo.setText(NetworkUtils.getLocalIpv4Address());
        String summary = String.format(
                "影音同步設定：%s · %s · 同步偏移 %+d ms",
                prefs.is1080p() ? "1080p@60" : "720p@60",
                prefs.isHevcEnabled() ? "H.264/H.265" : "僅 H.264",
                prefs.getAvOffsetMs()
        );
        tvAvSyncSummary.setText(summary);
    }

    private void refreshSettingsLabels() {
        btnSettingResolution.setText("投影解析度：" + (prefs.is1080p() ? "1920x1080 (60fps)" : "1280x720 (低延遲 60fps)"));
        btnSettingHevc.setText("H.265 (HEVC) 硬體解碼：" + (prefs.isHevcEnabled() ? "開啟" : "關閉"));
        btnSettingAvOffset.setText(String.format("影音同步微調（左右鍵可即時調整）：%+d ms", prefs.getAvOffsetMs()));
        btnSettingScale.setText("畫面顯示比例：" + (prefs.isScaleFill() ? "全螢幕裁切 (Fill)" : "原始比例 (Fit)"));
        btnSettingHud.setText("效能與影音同步資訊 (HUD)：" + (prefs.isShowHud() ? "顯示" : "隱藏"));
        btnSettingName.setText("投屏名稱：" + prefs.getReceiverName() + "（按 OK 切換）");
    }

    private void showSettingsOverlay(boolean show) {
        if (show) {
            refreshSettingsLabels();
            settingsOverlay.setVisibility(View.VISIBLE);
            btnSettingResolution.requestFocus();
        } else {
            settingsOverlay.setVisibility(View.GONE);
            if (!isMirroringVideo) {
                btnOpenSettings.requestFocus();
            }
        }
    }

    private void adjustAvOffsetMs(int deltaMs) {
        int current = prefs.getAvOffsetMs();
        int updated = Math.max(-500, Math.min(500, current + deltaMs));
        prefs.setAvOffsetMs(updated);
        if (airPlayService != null) {
            airPlayService.setAvOffsetMs(updated);
        }
        refreshStandbyInfo();
        if (settingsOverlay.getVisibility() == View.VISIBLE) {
            refreshSettingsLabels();
        }
        showOsdToast(String.format("影音同步微調：%+d ms（負值提前聲音 / 正值延後聲音）", updated));
    }

    private void toggleScaleMode() {
        boolean fill = !prefs.isScaleFill();
        prefs.setScaleFill(fill);
        videoContainer.setFillMode(fill);
        showOsdToast("畫面比例：" + (fill ? "全螢幕裁切 (Fill)" : "原始比例 (Fit)"));
    }

    private void showOsdToast(String message) {
        mainHandler.removeCallbacks(hideOsdRunnable);
        tvOsdToast.setText(message);
        tvOsdToast.setVisibility(View.VISIBLE);
        mainHandler.postDelayed(hideOsdRunnable, 2800L);
    }

    // ---- Remote Control (XGIMI D-pad) ----

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean settingsVisible = settingsOverlay.getVisibility() == View.VISIBLE;

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (settingsVisible) {
                showSettingsOverlay(false);
                return true;
            }
            // Allow returning to GMUI home while AirPlayService keeps running in background
            moveTaskToBack(true);
            return true;
        }

        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSettingsOverlay(!settingsVisible);
            return true;
        }

        if (settingsVisible) {
            // Allow left/right directly on A/V offset button inside settings
            if (getCurrentFocus() == btnSettingAvOffset) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    adjustAvOffsetMs(-AV_OFFSET_STEP_MS);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    adjustAvOffsetMs(AV_OFFSET_STEP_MS);
                    return true;
                }
            }
            return super.onKeyDown(keyCode, event);
        }

        // Shortcuts while actively mirroring video
        if (isMirroringVideo) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    showSettingsOverlay(true);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    adjustAvOffsetMs(-AV_OFFSET_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    adjustAvOffsetMs(AV_OFFSET_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    toggleScaleMode();
                    return true;
                default:
                    break;
            }
        }

        return super.onKeyDown(keyCode, event);
    }

    // ---- SurfaceHolder.Callback ----

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (airPlayService != null) {
            airPlayService.attachVideoSurface(holder.getSurface());
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (airPlayService != null) {
            airPlayService.attachVideoSurface(holder.getSurface());
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (airPlayService != null) {
            airPlayService.attachVideoSurface(null);
        }
    }

    // ---- AirPlayService.UiListener ----

    @Override
    public void onStateChanged(AirPlayService.ReceiverState state, String detail) {
        mainHandler.post(() -> {
            switch (state) {
                case CONNECTED_VIDEO:
                    isMirroringVideo = true;
                    standbyPanel.setVisibility(View.GONE);
                    audioOnlyPanel.setVisibility(View.GONE);
                    videoContainer.setVisibility(View.VISIBLE);
                    tvStatsHud.setVisibility(prefs.isShowHud() ? View.VISIBLE : View.GONE);
                    break;
                case CONNECTED_AUDIO_ONLY:
                    isMirroringVideo = false;
                    standbyPanel.setVisibility(View.GONE);
                    videoContainer.setVisibility(View.INVISIBLE);
                    audioOnlyPanel.setVisibility(View.VISIBLE);
                    tvStatsHud.setVisibility(View.GONE);
                    break;
                case NATIVE_MISSING:
                    isMirroringVideo = false;
                    standbyPanel.setVisibility(View.VISIBLE);
                    audioOnlyPanel.setVisibility(View.GONE);
                    videoContainer.setVisibility(View.INVISIBLE);
                    tvStatsHud.setVisibility(View.GONE);
                    tvServiceStatus.setTextColor(getColor(R.color.accent_amber));
                    tvServiceStatus.setText(detail);
                    break;
                case READY:
                case STARTING:
                default:
                    isMirroringVideo = false;
                    standbyPanel.setVisibility(View.VISIBLE);
                    audioOnlyPanel.setVisibility(View.GONE);
                    videoContainer.setVisibility(View.INVISIBLE);
                    tvStatsHud.setVisibility(View.GONE);
                    tvServiceStatus.setTextColor(getColor(R.color.accent_emerald));
                    tvServiceStatus.setText(detail);
                    refreshStandbyInfo();
                    break;
            }
        });
    }

    @Override
    public void onVideoSizeChanged(int width, int height) {
        mainHandler.post(() -> videoContainer.setVideoSize(width, height));
    }

    @Override
    public void onStatsUpdated(String hudText) {
        mainHandler.post(() -> {
            if (prefs.isShowHud() && isMirroringVideo) {
                tvStatsHud.setText(hudText);
                tvStatsHud.setVisibility(View.VISIBLE);
            }
        });
    }

    @Override
    public void onAudioMetadata(String title, String artist, String album) {
        mainHandler.post(() -> {
            tvTrackTitle.setText(title != null && !title.isEmpty() ? title : "正在播放音樂");
            String sub = "";
            if (artist != null && !artist.isEmpty()) {
                sub = artist;
            }
            if (album != null && !album.isEmpty()) {
                sub = sub.isEmpty() ? album : (sub + " · " + album);
            }
            tvTrackArtist.setText(sub);
        });
    }

    @Override
    public void onAudioCoverArt(byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0) {
            return;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.length);
        if (bmp != null) {
            mainHandler.post(() -> ivCoverArt.setImageBitmap(bmp));
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }
}
