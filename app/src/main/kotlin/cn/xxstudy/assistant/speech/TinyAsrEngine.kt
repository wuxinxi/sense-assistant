package cn.xxstudy.assistant.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * [TinyAsrEngine]
 * 基于 Telegram 开源 TinyASR (Rust INT4 + C API) 的极微纯端侧离线语音识别引擎。
 * 中文模型包仅 ~35.5 MiB (解压后直接流式加载，运行时内存约 ~46 MB)，
 * 支持边说边出字（流式 greedy）+ 说完后全上下文二遍解码（beam=4）与自动标点/分段。
 */
class TinyAsrEngine(private val context: Context) {

    companion object {
        private const val TAG = "TinyAsrEngine"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val DEFAULT_BEAM = 4
        private const val MAX_RECORD_MS = 20000L

        @Volatile
        private var nativeLoaded = false

        private fun ensureNativeLoaded(): Boolean {
            if (nativeLoaded) return true
            return try {
                System.loadLibrary("tinyasr_jni")
                nativeLoaded = true
                true
            } catch (e: Throwable) {
                Log.e(TAG, "加载 libtinyasr_jni.so 失败", e)
                false
            }
        }
    }

    private external fun nativeVersion(): Int
    private external fun nativeLoadModels(asrPath: String, vadPath: String, paraPath: String, threads: Int): String
    private external fun nativeStartSession(langCode: String, beam: Int, lowCpu: Boolean): String
    private external fun nativePushAudio(pcm: FloatArray, count: Int): String
    private external fun nativeFinishSession(): String
    private external fun nativeCancelSession()
    private external fun nativeGetSupportedLangs(): String
    private external fun nativeRelease()

    private val scope = CoroutineScope(Dispatchers.Default)

    private var isEngineReady = false
    private var currentLanguage: String = "zh"
    private var supportedLangs: List<String> = emptyList()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _listeningRms = MutableStateFlow(0f)
    val listeningRms: StateFlow<Float> = _listeningRms.asStateFlow()

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var recordJob: Job? = null

    private var onPartialCallback: ((String) -> Unit)? = null
    private var onFinalCallback: ((String) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null

    private val committedWords = StringBuilder()
    private var recordingStartTime = 0L
    private var totalSamplesRecorded = 0L

    private fun resolveModelDir(): File? {
        val extFiles = context.getExternalFilesDir(null)
        val intFiles = context.filesDir
        val pkg = context.packageName

        val candidates = mutableListOf<File>()
        if (extFiles != null) {
            candidates.add(extFiles.resolve("models/tinyasr"))
            candidates.add(extFiles.resolve("tinyasr"))
        }
        candidates.add(intFiles.resolve("models/tinyasr"))
        candidates.add(intFiles.resolve("tinyasr"))
        candidates.add(File("/sdcard/Android/data/$pkg/files/models/tinyasr"))
        candidates.add(File("/sdcard/Android/data/$pkg/files/tinyasr"))
        candidates.add(File("/storage/emulated/0/Android/data/$pkg/files/models/tinyasr"))
        candidates.add(File("/storage/emulated/0/Android/data/$pkg/files/tinyasr"))

        for (dir in candidates.distinct()) {
            val vadFile = File(dir, "silero_vad.onnx")
            val hasAsr = dir.exists() && dir.listFiles()?.any { it.isFile && it.name.endsWith(".tzf") } == true
            if (hasAsr && vadFile.exists() && vadFile.canRead()) {
                return dir
            }
        }
        return null
    }

    private fun pickAsrFile(dir: File, lang: String): File? {
        val tzfFiles = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tzf") }.orEmpty()
        if (tzfFiles.isEmpty()) return null
        val wantEn = lang.startsWith("en")
        if (wantEn) {
            tzfFiles.firstOrNull { it.name.startsWith("en") }?.let { return it }
        } else {
            tzfFiles.firstOrNull { it.name.startsWith("zh") }?.let { return it }
        }
        return tzfFiles.first()
    }

    fun initEngine(language: String = currentLanguage): Boolean {
        if (!ensureNativeLoaded()) return false

        val dir = resolveModelDir()
        if (dir == null) {
            Log.w(TAG, "⚠️ TinyASR 模型未就绪，请运行: bash Script/push_tinyasr_to_phone.sh")
            isEngineReady = false
            return false
        }

        val asrFile = pickAsrFile(dir, language)
        val vadFile = File(dir, "silero_vad.onnx")
        val paraFile = File(dir, "tinypar.tpar")
        if (asrFile == null || !vadFile.exists()) {
            Log.w(TAG, "⚠️ TinyASR 目录缺少 .tzf 或 silero_vad.onnx: ${dir.absolutePath}")
            isEngineReady = false
            return false
        }

        val t0 = System.currentTimeMillis()
        val err = nativeLoadModels(
            asrPath = asrFile.absolutePath,
            vadPath = vadFile.absolutePath,
            paraPath = if (paraFile.exists()) paraFile.absolutePath else "",
            threads = 0 // 0 = 自动绑定大核并按大核数量设置线程数
        )
        if (err.isNotEmpty()) {
            Log.e(TAG, "❌ TinyASR 模型加载失败: $err")
            isEngineReady = false
            return false
        }

        supportedLangs = nativeGetSupportedLangs()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val costMs = System.currentTimeMillis() - t0
        isEngineReady = true
        Log.w(TAG, "✅ TinyASR v${nativeVersion()} 加载成功 (${costMs}ms)! model=${asrFile.name}, langs=$supportedLangs")
        return true
    }

    fun updateLanguage(langCode: String) {
        currentLanguage = mapLanguageCode(langCode)
    }

    private fun mapLanguageCode(code: String): String {
        val lower = code.lowercase()
        return when {
            lower.startsWith("en") -> "en"
            lower.startsWith("yue") -> "yue"
            lower.startsWith("ja") -> "ja"
            lower.startsWith("ko") -> "ko"
            else -> "zh"
        }
    }

    private fun resolveSessionLang(preferred: String): String {
        if (supportedLangs.isEmpty()) return preferred
        supportedLangs.firstOrNull { it.equals(preferred, ignoreCase = true) }?.let { return it }
        supportedLangs.firstOrNull { it.startsWith(preferred, ignoreCase = true) }?.let { return it }
        return supportedLangs.first()
    }

    fun startListening(
        language: String = "zh-CN",
        autoStop: Boolean = false,
        onPartial: (String) -> Unit = {},
        onVoiceStart: (() -> Unit)? = null,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val mapped = mapLanguageCode(language)
        currentLanguage = mapped
        onPartialCallback = onPartial
        onFinalCallback = onFinal
        onErrorCallback = onError
        recordingStartTime = System.currentTimeMillis()
        totalSamplesRecorded = 0L
        committedWords.clear()

        if (!isEngineReady && !initEngine(mapped)) {
            onError("TinyASR 模型未就绪！\n请先运行: bash Script/push_tinyasr_to_phone.sh")
            return
        }

        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("缺少麦克风录音权限，请在系统设置中授权。")
            return
        }

        if (_isListening.value) {
            stopListening()
        }

        val sessionLang = resolveSessionLang(mapped)
        val startErr = nativeStartSession(sessionLang, DEFAULT_BEAM, false)
        if (startErr.isNotEmpty()) {
            Log.e(TAG, "TinyASR session 启动失败: $startErr")
            onError("TinyASR 会话启动失败: $startErr")
            return
        }

        val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (bufferSize <= 0) {
            nativeCancelSession()
            onError("获取音频输入缓冲区失败")
            return
        }

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize * 2
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = null
                nativeCancelSession()
                onError("麦克风设备初始化失败，请检查是否被其他应用占用")
                return
            }

            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(audioRecord!!.audioSessionId)
                aec?.enabled = true
            }

            audioRecord?.startRecording()
            _isListening.value = true

            var hasTriggeredVoiceStart = false
            recordJob = scope.launch(Dispatchers.IO) {
                val buffer = ShortArray(1600) // 100ms 音频帧
                while (isActive && _isListening.value) {
                    val readCount = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                    if (readCount > 0) {
                        var sum = 0.0
                        val floatArr = FloatArray(readCount)
                        for (i in 0 until readCount) {
                            floatArr[i] = buffer[i] / 32768.0f
                            sum += (buffer[i] * buffer[i]).toDouble()
                        }
                        totalSamplesRecorded += readCount
                        val rms = sqrt(sum / readCount)
                        val db = if (rms > 0) (20 * log10(rms)).toFloat() else 0f
                        _listeningRms.value = db.coerceIn(0f, 100f)

                        val eventsJson = nativePushAudio(floatArr, readCount)
                        val eouEnded = processEvents(eventsJson, isFinal = false) {
                            if (!hasTriggeredVoiceStart) {
                                hasTriggeredVoiceStart = true
                                onVoiceStart?.invoke()
                            }
                        }

                        if (autoStop) {
                            val elapsed = System.currentTimeMillis() - recordingStartTime
                            if (eouEnded || elapsed > MAX_RECORD_MS) {
                                Log.i(TAG, "TinyASR 自动断句 (eou=$eouEnded, elapsed=${elapsed}ms)")
                                stopListening()
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TinyASR 启动录音失败", e)
            _isListening.value = false
            _listeningRms.value = 0f
            nativeCancelSession()
            onError("启动录音失败: ${e.message}")
        }
    }

    fun cancelListening() {
        if (!_isListening.value) return
        _isListening.value = false
        _listeningRms.value = 0f
        recordJob?.cancel()
        recordJob = null
        releaseRecorder()
        nativeCancelSession()
        committedWords.clear()
        onPartialCallback = null
        onFinalCallback = null
        onErrorCallback = null
    }

    fun stopListening() {
        if (!_isListening.value) return
        _isListening.value = false
        _listeningRms.value = 0f
        recordJob?.cancel()
        recordJob = null
        releaseRecorder()

        val onFinal = onFinalCallback
        val onError = onErrorCallback
        onPartialCallback = null
        onFinalCallback = null
        onErrorCallback = null

        val audioSec = totalSamplesRecorded / SAMPLE_RATE.toFloat()
        scope.launch(Dispatchers.Default) {
            try {
                val t0 = System.currentTimeMillis()
                val finishJson = nativeFinishSession()
                processEvents(finishJson, isFinal = true) {}
                val decodeMs = System.currentTimeMillis() - t0
                val result = committedWords.toString().trim()
                Log.w(TAG, "🎯 TinyASR 完成识别 (audio=${"%.2f".format(audioSec)}s, 尾段解码=${decodeMs}ms): $result")
                withContext(Dispatchers.Main) {
                    if (result.isNotEmpty()) {
                        onFinal?.invoke(result)
                    } else {
                        onError?.invoke("未识别到有效语音内容")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "TinyASR finish 解码异常", e)
                withContext(Dispatchers.Main) {
                    onError?.invoke("TinyASR 解码失败: ${e.message}")
                }
            }
        }
    }

    private fun releaseRecorder() {
        try {
            audioRecord?.stop()
            audioRecord?.release()
            aec?.release()
            aec = null
        } catch (e: Exception) {
            Log.w(TAG, "释放 AudioRecord 异常: ${e.message}")
        } finally {
            audioRecord = null
        }
    }

    private fun appendWords(sb: StringBuilder, words: JSONArray?) {
        if (words == null) return
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i) ?: continue
            val text = w.optString("text", "")
            val join = w.optBoolean("join", false)
            if (text.isEmpty()) continue
            if (sb.isNotEmpty() && !join && !isCjkChar(sb.last()) && !isCjkChar(text.first())) {
                sb.append(' ')
            }
            sb.append(text)
        }
    }

    private fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3000..0x303F || code in 0xFF00..0xFFEF
    }

    /**
     * 解析 tinyasr_session_push / finish 返回的 JSON 事件数组
     * @return 是否收到句尾结束信号 (eou p > 0.5)
     */
    private fun processEvents(jsonStr: String, isFinal: Boolean, onSpeechDetected: () -> Unit): Boolean {
        if (jsonStr.isBlank() || jsonStr == "[]") return false
        var eouEnded = false
        val partialBuf = StringBuilder()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj: JSONObject = arr.optJSONObject(i) ?: continue
                when (obj.optString("type")) {
                    "commit" -> {
                        val words = obj.optJSONArray("words")
                        appendWords(committedWords, words)
                        if (words != null && words.length() > 0) onSpeechDetected()
                    }
                    "replace" -> {
                        committedWords.clear()
                        appendWords(committedWords, obj.optJSONArray("words"))
                    }
                    "partial" -> {
                        if (!isFinal) {
                            val open = obj.optJSONArray("open")
                            val tail = obj.optJSONArray("tail")
                            appendWords(partialBuf, open)
                            appendWords(partialBuf, tail)
                            if (partialBuf.isNotEmpty()) onSpeechDetected()
                        }
                    }
                    "eou" -> {
                        val p = obj.optDouble("p", 0.0)
                        if (p > 0.5) eouEnded = true
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "解析 TinyASR JSON 异常: ${e.message}")
        }

        if (!isFinal && (committedWords.isNotEmpty() || partialBuf.isNotEmpty())) {
            val preview = buildString {
                append(committedWords)
                if (partialBuf.isNotEmpty()) {
                    if (isNotEmpty() && !isCjkChar(last()) && !isCjkChar(partialBuf.first())) {
                        append(' ')
                    }
                    append(partialBuf)
                }
            }.trim()
            if (preview.isNotEmpty()) {
                onPartialCallback?.invoke(preview)
            }
        }
        return eouEnded
    }

    fun destroy() {
        cancelListening()
        if (nativeLoaded) {
            nativeRelease()
        }
        isEngineReady = false
    }
}
