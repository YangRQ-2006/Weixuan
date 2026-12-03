package cn.yangrq.weixuan.local

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import cn.yangrq.weixuan.R
import cn.yangrq.weixuan.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 模型下载进度通知（2026-12-02；2026-12-03 改为「仅后台显示」）。
 *
 * 为什么需要它：模型下载交给系统 [DownloadManager]，App 自己的界面只在“模型市场”页开着时
 * 才看得到进度；退到后台就只剩系统那条通知（部分 ROM 还会折叠/隐藏它）。这里用一个
 * dataSync 前台服务把「所有在下的模型」汇总成一条常驻通知，进度每秒刷新，下完自动收掉。
 *
 * **2026-12-03 行为调整**：用户要求「App 内看进度条，退出微玄后才进通知栏」。
 * 因此服务不再在入队时启动，而是由 [showInBackground] 在应用退到后台时启动、
 * 由 [hideInForeground] 在回到前台时收掉。退后台时启动前台服务属于系统允许的
 * 「从可见状态转入后台」豁免，不会命中 Android 12+ 的后台启动限制。
 *
 * 边界：
 * - 只读 [LocalSettings.downloadIds] 里记录的任务，不自己发起下载；
 * - DownloadManager 任务是唯一事实来源，本服务不重试、不续传；
 * - 无活动任务即 `stopSelf()`，不会常驻耗电（与用户「低功耗」约束一致）。
 */
class ModelDownloadService : Service() {

    companion object {
        private const val TAG = "WeiXuanDownload"
        private const val CHANNEL = "model_download"
        private const val NOTIFICATION_ID = 0x5E2D

        /**
         * 进程内「是否有待跟踪的下载」。
         *
         * 用它而不是每次去查 DownloadManager：`onStop` 里要**同步**决定是否启动前台服务，
         * 一旦让出主线程做 binder 查询，就可能错过「从可见转入后台」的启动豁免窗口。
         * 服务自己仍会以 DownloadManager 为准，发现其实没任务就立刻收摊，所以这里只是提示。
         */
        @Volatile
        private var hasWork = false

        @Volatile
        private var instance: ModelDownloadService? = null

        /** 入队成功后调用：只是置位，不启动服务（App 内不弹通知）。 */
        fun noteEnqueued() {
            hasWork = true
        }

        /** App 退到后台：有下载就启动进度服务，没有则什么都不做。 */
        fun showInBackground(context: Context) {
            if (!hasWork) return
            runCatching {
                context.startForegroundService(Intent(context, ModelDownloadService::class.java))
            }.onFailure { Log.w(TAG, "后台启动下载进度服务失败：${it.message}") }
        }

        /** App 回到前台：收掉通知（进度改由页面内的进度条展示）。 */
        fun hideInForeground() {
            instance?.let { service ->
                runCatching {
                    service.stopForeground(STOP_FOREGROUND_REMOVE)
                    service.stopSelf()
                }.onFailure { Log.w(TAG, "收起下载通知失败：${it.message}") }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastPercent = -1
    /** 连续空轮询次数：入队后记录是异步落盘的，给两次机会再收摊。 */
    private var idleTicks = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        hasWork = true
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification(percent = -1, downloaded = 0, total = 0))
        scope.launch {
            while (isActive) {
                val active = pollOnce()
                if (!active) {
                    idleTicks++
                    if (idleTicks >= 2) {
                        hasWork = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        break
                    }
                } else {
                    idleTicks = 0
                }
                delay(1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    /** 查一轮所有任务；有活动任务时刷新通知并返回 true。 */
    private suspend fun pollOnce(): Boolean {
        val ids = withContext(Dispatchers.IO) { LocalSettings.downloadIds() }
        if (ids.isEmpty()) return false

        val manager = getSystemService(DownloadManager::class.java)
        var downloaded = 0L
        var total = 0L
        var active = false

        withContext(Dispatchers.IO) {
            ids.forEach { (key, id) ->
                runCatching {
                    manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                        if (!cursor.moveToFirst()) {
                            LocalSettings.clearDownload(key)
                            return@use
                        }
                        val status = cursor.getInt(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS),
                        )
                        val current = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                        ).coerceAtLeast(0L)
                        val size = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                        ).coerceAtLeast(0L)
                        when (status) {
                            DownloadManager.STATUS_RUNNING,
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_PAUSED -> {
                                active = true
                                downloaded += current
                                total += size
                            }
                            // 成功才清记录；失败保留，让界面显示「下载失败，点此重试」。
                            DownloadManager.STATUS_SUCCESSFUL -> LocalSettings.clearDownload(key)
                            else -> Unit
                        }
                    }
                }.onFailure { Log.w(TAG, "查询任务 $id 失败：${it.message}") }
            }
        }

        if (!active) return false

        // total 未知时（部分服务器不给 Content-Length）用不确定进度条，避免分母为 0。
        val percent = if (total > 0) {
            ((downloaded * 100) / total).toInt().coerceIn(0, 100)
        } else {
            -1
        }
        if (percent != lastPercent) {
            lastPercent = percent
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID,
                buildNotification(percent, downloaded, total),
            )
        }
        return true
    }

    private fun buildNotification(percent: Int, downloaded: Long, total: Long): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (total > 0) {
            "${fmtBytes(downloaded)} / ${fmtBytes(total)}"
        } else {
            "正在连接下载源…"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setContentTitle("微玄 · 正在下载模型")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "模型下载", NotificationManager.IMPORTANCE_LOW).apply {
                description = "端侧模型下载进度（可后台继续）"
                setShowBadge(false)
            },
        )
    }

    private fun fmtBytes(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) String.format("%.2f GB", mb / 1024.0) else String.format("%.0f MB", mb)
    }
}
