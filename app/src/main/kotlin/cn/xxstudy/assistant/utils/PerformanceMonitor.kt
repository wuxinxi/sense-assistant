package cn.xxstudy.assistant.utils

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DeviceMetrics(
    val cpuPercent: Int = 0,
    val appRamMb: Int = 0,
    val availRamMb: Int = 0,
    val totalRamMb: Int = 0
)

object PerformanceMonitor {
    private val _metrics = MutableStateFlow(DeviceMetrics())
    val metrics: StateFlow<DeviceMetrics> = _metrics.asStateFlow()

    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO)
    private var lastCpuTimeMs = 0L
    private var lastWallTimeMs = 0L
    private val cpuCoreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    fun start(context: Context) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        job = scope.launch {
            while (isActive) {
                val cpu = getCpuUsage()
                val (appRam, availRam, totalRam) = getMemoryStatus(appContext)
                _metrics.value = DeviceMetrics(cpu, appRam, availRam, totalRam)
                delay(1000)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun getCpuUsage(): Int {
        // Android 8.0+ SELinux 禁止普通应用读取 /proc/stat，改用当前进程 CPU 时间差计算整机归一化占用率
        val nowCpuMs = Process.getElapsedCpuTime()
        val nowWallMs = SystemClock.elapsedRealtime()
        if (lastWallTimeMs == 0L) {
            lastCpuTimeMs = nowCpuMs
            lastWallTimeMs = nowWallMs
            return 0
        }
        val cpuDelta = (nowCpuMs - lastCpuTimeMs).coerceAtLeast(0L)
        val wallDelta = nowWallTimeMs - lastWallTimeMs
        lastCpuTimeMs = nowCpuMs
        lastWallTimeMs = nowWallMs
        if (wallDelta <= 0L) return 0
        val usage = (cpuDelta.toFloat() / (wallDelta * cpuCoreCount).toFloat()) * 100f
        return usage.toInt().coerceIn(0, 100)
    }

    private fun getMemoryStatus(context: Context): Triple<Int, Int, Int> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        
        val totalMb = (memInfo.totalMem / (1024 * 1024)).toInt()
        val availMb = (memInfo.availMem / (1024 * 1024)).toInt()

        // Get app PSS memory
        val pids = intArrayOf(android.os.Process.myPid())
        val processMemoryInfo = am.getProcessMemoryInfo(pids)
        val appUsedMb = if (processMemoryInfo.isNotEmpty()) {
            processMemoryInfo[0].totalPss / 1024
        } else {
            0
        }
        
        return Triple(appUsedMb, availMb, totalMb)
    }
}
