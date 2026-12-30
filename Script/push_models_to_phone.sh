#!/usr/bin/env bash
set -e

# 获取脚本目录
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
PACKAGE_NAME="cn.xxstudy.assistant"
TARGET_DIR="/sdcard/Android/data/${PACKAGE_NAME}/files/models"

echo "============================================================"
echo "📱 SenseAssistant 模型一键推送与授权工具 (ADB)"
echo "📌 目标包名: $PACKAGE_NAME"
echo "📂 沙盒目标路径: $TARGET_DIR"
echo "============================================================"

# 1. 检查 ADB 命令
if ! command -v adb &> /dev/null; then
    echo "❌ 未检测到 adb 命令，请确保已安装 Android SDK Platform-Tools 并配置好 PATH。"
    exit 1
fi

# 2. 检查设备连接
echo "🔍 正在检测 USB 连接设备..."
ACTIVE_DEVICES=($(adb devices | grep -v "List" | grep "device$" | awk '{print $1}'))
DEVICE_COUNT=${#ACTIVE_DEVICES[@]}

if [ "$DEVICE_COUNT" -eq 0 ]; then
    echo "⚠️ 未检测到已授权的 Android 设备，请确保："
    echo "   1. 手机已开启【开发者选项】和【USB 调试】"
    echo "   2. 手机屏幕弹出【允许 USB 调试】时点击了确认"
    exit 1
fi

# 自动绑定目标设备：1 台直接用；多台时交互选择，彻底避免 "more than one device/emulator"
if [ -z "$ANDROID_SERIAL" ]; then
    if [ "$DEVICE_COUNT" -eq 1 ]; then
        export ANDROID_SERIAL="${ACTIVE_DEVICES[0]}"
        echo "📱 自动绑定目标设备: $ANDROID_SERIAL"
    else
        echo "⚠️ 检测到 $DEVICE_COUNT 台可用设备:"
        for i in "${!ACTIVE_DEVICES[@]}"; do
            MODEL=$(adb -s "${ACTIVE_DEVICES[$i]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
            echo "   [$((i + 1))] ${ACTIVE_DEVICES[$i]} (${MODEL:-unknown})"
        done
        read -p "❓ 请选择要推送的设备编号 [1-$DEVICE_COUNT] (默认 1): " dev_choice
        dev_choice=$(echo "$dev_choice" | xargs)
        if [ -z "$dev_choice" ]; then
            dev_choice=1
        fi
        if [[ "$dev_choice" =~ ^[0-9]+$ ]] && [ "$dev_choice" -ge 1 ] && [ "$dev_choice" -le "$DEVICE_COUNT" ]; then
            export ANDROID_SERIAL="${ACTIVE_DEVICES[$((dev_choice - 1))]}"
            echo "📱 已选择目标设备: $ANDROID_SERIAL"
        else
            echo "❌ 无效的设备编号: $dev_choice"
            exit 1
        fi
    fi
fi

echo "✅ 已连接 $DEVICE_COUNT 台可用设备。"

# 获取本地文件真实字节大小（处理 macOS 与 Linux 差异，并追踪软链接）
get_local_file_size() {
    local target="$1"
    if [ "$(uname)" = "Darwin" ]; then
        stat -L -f %z "$target" 2>/dev/null || stat -f %z "$target" 2>/dev/null
    else
        stat -L -c %s "$target" 2>/dev/null || stat -c %s "$target" 2>/dev/null
    fi
}

# 获取远端 Android 文件字节大小
get_remote_file_size() {
    local remote_path="$1"
    local size
    size=$(adb shell "stat -c %s '$remote_path' 2>/dev/null" < /dev/null 2>/dev/null | tr -d '\r\n[:space:]')
    if [[ "$size" =~ ^[0-9]+$ ]]; then
        echo "$size"
    else
        echo "0"
    fi
}

# 3. 解析自动化标志
AUTO_YES=false
for arg in "$@"; do
    if [ "$arg" = "--yes" ] || [ "$arg" = "-y" ] || [ "$arg" = "--all" ]; then
        AUTO_YES=true
        break
    fi
done

# 4. 创建目标沙盒目录（无需 root 权限）
echo "📁 正在创建应用私有沙盒目录..."
adb shell "mkdir -p $TARGET_DIR"

ask_push() {
    local prompt_msg="$1"
    if [ "$AUTO_YES" = true ]; then
        return 0
    fi
    read -p "❓ 是否推送 $prompt_msg ? [Y/n]: " ans
    ans=$(echo "$ans" | tr '[:upper:]' '[:lower:]' | xargs)
    if [ "$ans" = "n" ]; then
        echo "⏭️ 已跳过 $prompt_msg"
        return 1
    fi
    return 0
}

# 5. 推送 SenseVoice ASR 模型
SENSE_VOICE_DIR="$PROJECT_ROOT/sense-voice-int8"
if [ -d "$SENSE_VOICE_DIR" ] && [ -f "$SENSE_VOICE_DIR/model.int8.onnx" ] && [ -f "$SENSE_VOICE_DIR/tokens.txt" ]; then
    if ask_push "SenseVoice 离线语音识别模型 (高质量)"; then
        LOCAL_ONNX_SIZE=$(get_local_file_size "$SENSE_VOICE_DIR/model.int8.onnx")
        REMOTE_ONNX_SIZE=$(get_remote_file_size "$TARGET_DIR/sense-voice-int8/model.int8.onnx")
        LOCAL_TOKENS_SIZE=$(get_local_file_size "$SENSE_VOICE_DIR/tokens.txt")
        REMOTE_TOKENS_SIZE=$(get_remote_file_size "$TARGET_DIR/sense-voice-int8/tokens.txt")

        if [ "$REMOTE_ONNX_SIZE" = "$LOCAL_ONNX_SIZE" ] && [ "$REMOTE_TOKENS_SIZE" = "$LOCAL_TOKENS_SIZE" ]; then
            echo "⚡ 远端已存在完整 SenseVoice 模型 ($((LOCAL_ONNX_SIZE / 1024 / 1024))MB)，大小一致，跳过推送。"
        else
            echo "🚀 正在推送 SenseVoice 离线语音识别模型到手机..."
            adb push "$SENSE_VOICE_DIR" "$TARGET_DIR/"
            echo "✅ SenseVoice 模型推送完成！"
        fi
    fi
else
    echo "⚠️ 未在本地检测到完整的 sense-voice-int8 模型，请先运行下载脚本。"
fi

# 5.1 推送 Sherpa-ONNX 流式 ASR 模型
SHERPA_ASR_DIR="$PROJECT_ROOT/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23"
if [ -d "$SHERPA_ASR_DIR" ] && [ -f "$SHERPA_ASR_DIR/tokens.txt" ]; then
    if ask_push "Sherpa-ONNX 流式语音识别模型 (极速)"; then
        LOCAL_TOKENS_SIZE=$(get_local_file_size "$SHERPA_ASR_DIR/tokens.txt")
        REMOTE_TOKENS_SIZE=$(get_remote_file_size "$TARGET_DIR/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/tokens.txt")
        if [ "$REMOTE_TOKENS_SIZE" = "$LOCAL_TOKENS_SIZE" ] && [ "$LOCAL_TOKENS_SIZE" -gt 0 ]; then
            echo "⚡ 远端已存在完整 Sherpa-ONNX 流式识别模型，大小一致，跳过推送。"
        else
            echo "🚀 正在推送 Sherpa-ONNX 流式识别模型到手机..."
            adb push "$SHERPA_ASR_DIR" "$TARGET_DIR/"
            echo "✅ Sherpa-ONNX 流式识别模型推送完成！"
        fi
    fi
else
    echo "⚠️ 未在本地检测到完整的 Sherpa-ONNX 流式识别模型，请先运行下载脚本。"
fi

# 5.2 推送 Telegram TinyASR 极微离线 ASR 模型 (~48MB 解压)
TINYASR_DIR="$PROJECT_ROOT/tinyasr"
TINYASR_GZ_DIR="$PROJECT_ROOT/tinyasr-models"
if [ ! -f "$TINYASR_DIR/zh.tzf" ] && [ -f "$TINYASR_GZ_DIR/zh.tzf.gz" ]; then
    echo "📦 检测到 tinyasr-models 压缩包，正在自动解压到 $TINYASR_DIR ..."
    mkdir -p "$TINYASR_DIR"
    gunzip -c "$TINYASR_GZ_DIR/zh.tzf.gz" > "$TINYASR_DIR/zh.tzf"
    [ -f "$TINYASR_GZ_DIR/silero_vad.onnx.gz" ] && gunzip -c "$TINYASR_GZ_DIR/silero_vad.onnx.gz" > "$TINYASR_DIR/silero_vad.onnx"
    [ -f "$TINYASR_GZ_DIR/tinypar.tpar.gz" ] && gunzip -c "$TINYASR_GZ_DIR/tinypar.tpar.gz" > "$TINYASR_DIR/tinypar.tpar"
fi
if [ -d "$TINYASR_DIR" ] && [ -f "$TINYASR_DIR/zh.tzf" ] && [ -f "$TINYASR_DIR/silero_vad.onnx" ]; then
    if ask_push "Telegram TinyASR 极微离线语音识别模型 (INT4, ~48MB)"; then
        LOCAL_TZF_SIZE=$(get_local_file_size "$TINYASR_DIR/zh.tzf")
        REMOTE_TZF_SIZE=$(get_remote_file_size "$TARGET_DIR/tinyasr/zh.tzf")
        if [ "$REMOTE_TZF_SIZE" = "$LOCAL_TZF_SIZE" ] && [ "$LOCAL_TZF_SIZE" -gt 0 ]; then
            echo "⚡ 远端已存在完整 TinyASR 模型 ($((LOCAL_TZF_SIZE / 1024 / 1024))MB)，大小一致，跳过推送。"
        else
            echo "🚀 正在推送 TinyASR 模型到手机..."
            adb shell "mkdir -p $TARGET_DIR/tinyasr"
            adb push "$TINYASR_DIR/." "$TARGET_DIR/tinyasr/"
            echo "✅ TinyASR 模型推送完成！"
        fi
    fi
else
    echo "⚠️ 未在本地检测到完整的 TinyASR 模型，请先运行: bash Script/download_all.sh"
fi

# 5.1 推送 Sherpa-ONNX KWS 离线语音唤醒模型
KWS_DIR="$PROJECT_ROOT/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01"
if [ -d "$KWS_DIR" ] && [ -f "$KWS_DIR/tokens.txt" ]; then
    if ask_push "Sherpa-ONNX 离线语音唤醒模型 (Zipformer 3.3M)"; then
        LOCAL_TOKENS_SIZE=$(get_local_file_size "$KWS_DIR/tokens.txt")
        REMOTE_TOKENS_SIZE=$(get_remote_file_size "$TARGET_DIR/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01/tokens.txt")
        if [ "$REMOTE_TOKENS_SIZE" = "$LOCAL_TOKENS_SIZE" ] && [ "$LOCAL_TOKENS_SIZE" -gt 0 ]; then
            echo "⚡ 远端已存在完整 KWS 唤醒模型，大小一致，跳过推送。"
        else
            echo "🚀 正在推送 KWS 离线语音唤醒模型到手机..."
            adb push "$KWS_DIR" "$TARGET_DIR/"
            echo "✅ KWS 唤醒模型推送完成！"
        fi
    fi
else
    echo "⚠️ 未在本地检测到完整的 sherpa-onnx-kws 模型，请运行: python3 Script/download_models.py"
fi

# 6. 推送 TTS 语音合成模型 (按配置推送)
push_tts_model() {
    local dir_name="$1"
    local title="$2"
    local TTS_DIR="$PROJECT_ROOT/$dir_name"
    
    if [ -d "$TTS_DIR" ]; then
        if ask_push "$title"; then
            echo "🚀 正在推送 $title 到手机..."
            adb push "$TTS_DIR" "$TARGET_DIR/"
            echo "✅ $title 推送完成！"
        fi
    fi
}

push_tts_model "matcha-icefall-zh-baker" "Matcha-TTS 极速纯净中文语音合成模型"
push_tts_model "kokoro-multi-lang-v1_1" "Kokoro-82M 拟真人声中英语音合成模型"
push_tts_model "vits-melo-tts-zh_en" "VITS MeloTTS 中英双语语音合成模型"

# 7. 推送 LLM 大语言模型权重
GGUF_FILES=()
while IFS= read -r file; do
    [ -n "$file" ] && GGUF_FILES+=("$file")
done < <(find "$PROJECT_ROOT" -maxdepth 2 -name "*.gguf")

if [ ${#GGUF_FILES[@]} -eq 0 ]; then
    echo "⚠️ 未在本地检测到任何 .gguf 模型文件。"
else
    for GGUF_FILE in "${GGUF_FILES[@]}"; do
        if [ -f "$GGUF_FILE" ]; then
            FILE_NAME="$(basename "$GGUF_FILE")"
            if ask_push "大语言模型 $FILE_NAME"; then
                LOCAL_SIZE=$(get_local_file_size "$GGUF_FILE")
                REMOTE_FILE="/sdcard/Android/data/${PACKAGE_NAME}/files/${FILE_NAME}"
                REMOTE_SIZE=$(get_remote_file_size "$REMOTE_FILE")

                LOCAL_MB=$((LOCAL_SIZE / 1024 / 1024))
                REMOTE_MB=$((REMOTE_SIZE / 1024 / 1024))

                if [ "$REMOTE_SIZE" = "$LOCAL_SIZE" ] && [ "$LOCAL_SIZE" -gt 0 ]; then
                    echo "⚡ 远端已存在完整模型 $FILE_NAME (${REMOTE_MB}MB / ${LOCAL_SIZE} 字节)，大小一致，跳过推送。"
                else
                    if [ "$REMOTE_SIZE" -gt 0 ]; then
                        echo "🔄 远端模型 $FILE_NAME 不完整 (远端: ${REMOTE_MB}MB, 本地: ${LOCAL_MB}MB)，开始重新推送..."
                    else
                        echo "🚀 正在推送大模型: $FILE_NAME (${LOCAL_MB}MB) 到手机..."
                    fi
                    adb push "$GGUF_FILE" "/sdcard/Android/data/${PACKAGE_NAME}/files/"
                    echo "✅ 模型 $FILE_NAME 推送完成！"
                fi
            fi
        fi
    done
fi

# 8. 关键：修复 Android Linux 权限，确保 App 独立 UID 进程拥有完整读取和进入权限
echo "🛡️ 正在授予应用私有沙盒完整读写权限..."
adb shell "chmod -R 777 /sdcard/Android/data/${PACKAGE_NAME}/files/ 2>/dev/null || true"

echo "============================================================"
echo "🎉 所有模型推送与权限配置完毕！可以在手机上打开 App 体验纯离线语音与大模型交互了。"
echo "============================================================"
