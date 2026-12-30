# 極米投影機 AirPlay 接收端（XgimiAirPlay）

專為**陸版極米投影機（GMUI / INUI，Android 7.0+）**與 Android TV 打造的免費開源 AirPlay 投屏 App。  
**iPhone 不需要安裝任何 App**，直接從控制中心點選「螢幕鏡像輸出」或影片播放器中的 AirPlay 圖示，即可將畫面與聲音同步投放至極米投影機。

---

## 核心架構與影音同步設計

```
iPhone (AirPlay Mirror / Audio)
   │  mDNS (_airplay._tcp / _raop._tcp) + RTSP + FairPlay + RTP
   ▼
UxPlay 原生協定層 (C / JNI: libxgimi_airplay.so)
   ├──► VideoDecoder (MediaCodec H.264 / H.265 硬體解碼 → SurfaceView 零拷貝渲染)
   ├──► AvSyncClock  (追蹤視訊抵達 NTP 時間戳，動態對齊音訊排程 + 遙控器 ±500ms 微調)
   └──► AudioSyncPlayer (MediaCodec AAC-ELD / AAC-LC + 抗抖動佇列 → AudioTrack + 音量同步)
```

### 針對極米 GMUI / INUI 的最佳化
- **Java 層零第三方依賴（單 DEX）**：不需要 Google Play Services，相容各代極米投影機 ROM（Android 7.0 – 14，`armeabi-v7a` 與 `arm64-v8a`）。
- **影音同步引擎 (`AvSyncClock`)**：iOS 在螢幕鏡像時聲音會比畫面提早約 150–220 ms 送出；本專案以視訊幀的 NTP 抵達時間為基準動態排程音訊播放，並支援**投屏中直接按極米遙控器左右鍵即時微調 ±10ms**（補償藍牙音響或投影機音訊處理延遲）。
- **抗 Wi-Fi 抖動緩衝與 FLUSH 清理**：避免無線網路波動造成爆音，暫停／快轉時即時清空殘留音訊。
- **背景常駐與自動喚起**：透過前景服務 + `WifiManager.MulticastLock` 保持 mDNS 可被 iPhone 搜尋，連線時自動切回投影畫面。

---

## 遙控器操作說明

| 按鍵 | 待機畫面 | 投影播放中 |
|---|---|---|
| **方向鍵左 / 右** | 移動游標 | **即時微調影音同步（-500ms ～ +500ms，每次 10ms）** |
| **方向鍵上 / 下** | 移動游標 | 切換畫面比例（原始比例 Fit / 全螢幕裁切 Fill） |
| **OK / 選單鍵** | 確認 / 開啟設定 | 開啟設定選單（解析度 1080p/720p、H.265、HUD、名稱） |
| **返回鍵** | 退至背景常駐 | 關閉選單，或退至背景保持 AirPlay 待機 |

---

## 編譯完整 APK（含原生 AirPlay 協定庫）

### 方式一：本機編譯（需 Android NDK r27+、CMake 3.22+、JDK 17+）

```bash
# 1. 下載 UxPlay、libplist 並交叉編譯 Android NDK 版 OpenSSL
chmod +x scripts/setup_native_deps.sh
./scripts/setup_native_deps.sh

# 2. 編譯 Debug APK（支援 armeabi-v7a + arm64-v8a）
./gradlew assembleDebug
# 產出位置：app/build/outputs/apk/debug/app-debug.apk
```

### 方式二：GitHub Actions 雲端自動編譯（免裝 Android Studio）
將本專案推上你的 GitHub 倉庫後，進入 **Actions → Build XgimiAirPlay APK → Run workflow**，等待約 8–10 分鐘即可直接下載編譯好的 `app-debug.apk`。

---

## 安裝至陸版極米投影機（GMUI / INUI）

### 方法 A：透過隨身碟（最簡單）
1. 將 `app-debug.apk` 複製到 FAT32/exFAT 隨身碟。
2. 插入極米投影機後方 USB 孔，在「檔案管理」中點選 APK 並允許安裝未知來源應用。
3. **陸版 GMUI 特別提醒**：部分極米系統若隱藏 `.apk` 副檔名，可將檔名改為 `XgimiAirPlay.apk1` 拷入隨身碟，在投影機檔案管理中點選後選擇以「套件安裝程式」開啟。

### 方法 B：透過 Wi-Fi ADB（推薦，可一併開啟背景自動喚起）
1. 在極米投影機：**設定 → 關於本機 → 連續按 OK 鍵 7 次開啟開發者模式 → 開啟「ADB 偵錯 / 網路偵錯」**。
2. 記下投影機的區域網路 IP（例如 `192.168.1.88`），在電腦執行：

```bash
chmod +x scripts/install_xgimi.sh
./scripts/install_xgimi.sh 192.168.1.88 app/build/outputs/apk/debug/app-debug.apk
```

---

## 已知限制與注意事項
- **DRM 版權內容**：受 Apple FairPlay DRM 保護的串流 App（如 Apple TV+、Netflix、Disney+）會因蘋果系統加密限制而無法透過開源 AirPlay 接收端顯示畫面（僅會有聲音或黑畫面）；一般螢幕鏡像、YouTube、Safari 影片、本機相簿與簡報均正常支援。
- **純音樂 ALAC 播放**：目前內建系統 `MediaCodec` 硬解 **AAC-ELD**（螢幕鏡像影音）與 **AAC-LC**；若需要無損 ALAC 純音樂播放，可於 `CMakeLists.txt` 額外整合 FFmpeg `libavcodec` ALAC 解碼器。
- **路由器設定**：請確保 iPhone 與極米投影機在同一個 Wi-Fi 網段（建議 5GHz），並關閉路由器的「AP 隔離 / 訪客網路隔離」，否則 mDNS 廣播無法互通。

## 授權聲明
本專案整合 [FDH2/UxPlay](https://github.com/FDH2/UxPlay)（GPL-3.0）、libplist（LGPL-2.1）與 OpenSSL（Apache-2.0），整體以 **GPL-3.0** 釋出。
