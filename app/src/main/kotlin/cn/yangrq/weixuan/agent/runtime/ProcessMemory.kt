package cn.yangrq.weixuan.agent.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Process

/** 一次内存快照：本进程 PSS + 系统可用/总量。 */
internal data class ProcessMemorySnapshot(
    val pssBytes: Long,
    val systemAvailableBytes: Long,
    val systemTotalBytes: Long,
) {
    val pssMb: Int get() = (pssBytes / MIB).toInt()
    val availableMb: Int get() = (systemAvailableBytes / MIB).toInt()
    val totalMb: Int get() = (systemTotalBytes / MIB).toInt()

    private companion object {
        const val MIB = 1024L * 1024L
    }
}

/**
 * 进程内存读取。
 *
 * 用 PSS 而不是 RSS：PSS 按共享页比例折算，多进程共存时不会把共享库重复计入，
 * 更接近"微玄实际占了多少"。
 */
internal object ProcessMemory {

    fun snapshot(context: Context): ProcessMemorySnapshot {
        val manager = context.getSystemService(ActivityManager::class.java)
        val systemInfo = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(systemInfo)
        val pssBytes = runCatching {
            manager?.getProcessMemoryInfo(intArrayOf(Process.myPid()))
                ?.firstOrNull()
                ?.totalPss
                ?.toLong()
                ?.times(1024L)
        }.getOrNull() ?: 0L
        return ProcessMemorySnapshot(
            pssBytes = pssBytes,
            systemAvailableBytes = systemInfo.availMem,
            systemTotalBytes = systemInfo.totalMem,
        )
    }
}
