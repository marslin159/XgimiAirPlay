#!/usr/bin/env bash
# Installs XgimiAirPlay APK onto a Mainland China XGIMI GMUI / INUI projector via ADB over Wi-Fi.
set -euo pipefail

if [[ $# -lt 1 ]]; then
    echo "用法: $0 <極米投影機IP位址> [APK路徑]"
    echo "範例: $0 192.168.1.88 app/build/outputs/apk/debug/app-debug.apk"
    exit 1
fi

XGIMI_IP="$1"
APK_PATH="${2:-app/build/outputs/apk/debug/app-debug.apk}"

if [[ ! -f "${APK_PATH}" ]]; then
    echo "找不到 APK: ${APK_PATH}"
    echo "請先執行 ./gradlew assembleDebug 編譯 APK。"
    exit 1
fi

echo "==> 連線至極米投影機 ${XGIMI_IP}:5555 ..."
adb connect "${XGIMI_IP}:5555"

echo "==> 安裝 APK (${APK_PATH}) ..."
adb -s "${XGIMI_IP}:5555" install -r "${APK_PATH}"

echo "==> 授予背景自動喚起權限 (SYSTEM_ALERT_WINDOW) ..."
adb -s "${XGIMI_IP}:5555" shell appops set com.xgimi.airplay SYSTEM_ALERT_WINDOW allow || true

echo "==> 啟動極米 AirPlay 投屏 ..."
adb -s "${XGIMI_IP}:5555" shell am start -n com.xgimi.airplay/.MainActivity

echo "✅ 安裝完成！現在可在 iPhone 控制中心 →「螢幕鏡像輸出」選擇『極米投影機』。"
