#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
PKG="cn.xxstudy.assistant"
DEST="/sdcard/Android/data/${PKG}/files/models/tinyasr"
LOCAL_DIR="$PROJECT_ROOT/tinyasr"
GZ_DIR="$PROJECT_ROOT/tinyasr-models"

# 检查并选择设备（支持多设备）
ACTIVE_DEVICES=($(adb devices | grep -v "List" | grep "device$" | awk '{print $1}'))
DEVICE_COUNT=${#ACTIVE_DEVICES[@]}
if [ "$DEVICE_COUNT" -eq 0 ]; then
  echo "❌ 未检测到已授权的 Android 设备。"
  exit 1
fi
if [ -z "${ANDROID_SERIAL:-}" ]; then
  if [ "$DEVICE_COUNT" -eq 1 ]; then
    export ANDROID_SERIAL="${ACTIVE_DEVICES[0]}"
  else
    echo "⚠️ 检测到 $DEVICE_COUNT 台可用设备:"
    for i in "${!ACTIVE_DEVICES[@]}"; do
      MODEL=$(adb -s "${ACTIVE_DEVICES[$i]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
      echo "   [$((i + 1))] ${ACTIVE_DEVICES[$i]} (${MODEL:-unknown})"
    done
    read -p "❓ 请选择要推送的设备编号 [1-$DEVICE_COUNT] (默认 1): " dev_choice
    dev_choice=$(echo "${dev_choice:-1}" | xargs)
    export ANDROID_SERIAL="${ACTIVE_DEVICES[$((dev_choice - 1))]}"
  fi
fi
echo "📱 目标设备: $ANDROID_SERIAL"

# 如未解压，先从 tinyasr-models 解压（必要时使用国内镜像下载）
mkdir -p "$LOCAL_DIR" "$GZ_DIR"
for pair in "zh.tzf.gz:zh.tzf" "silero_vad.onnx.gz:silero_vad.onnx" "tinypar.tpar.gz:tinypar.tpar"; do
  gz="${pair%%:*}"
  out="${pair##*:}"
  if [ ! -f "$LOCAL_DIR/$out" ]; then
    if [ ! -f "$GZ_DIR/$gz" ]; then
      echo "🌐 下载 $gz (hf-mirror)..."
      curl -sL -o "$GZ_DIR/$gz" "https://hf-mirror.com/TelegramMessenger/TinyASR/resolve/main/models/$gz"
    fi
    echo "📦 解压 $gz -> $out"
    gunzip -c "$GZ_DIR/$gz" > "$LOCAL_DIR/$out"
  fi
done

ls -lh "$LOCAL_DIR"
adb shell "mkdir -p $DEST"
adb push "$LOCAL_DIR/zh.tzf" "$DEST/"
adb push "$LOCAL_DIR/silero_vad.onnx" "$DEST/"
adb push "$LOCAL_DIR/tinypar.tpar" "$DEST/"
adb shell "chmod -R 777 /sdcard/Android/data/${PKG}/files/ 2>/dev/null || true"
echo "✅ TinyASR 推送完成！请在 App 设置中切换为 'TinyASR (35MB 极微离线)'。"
