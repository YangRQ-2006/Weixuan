package cn.yangrq.weixuan.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 可续传的资源下载器（模型权重、APK 共用）。
 *
 * 和语言模型走的 `DownloadManager` 不同，这里必须自己控：
 *  · **断点续传**：先看 `.part` 已有多少字节，带 `Range` 只补剩下的；系统下载器做不到
 *    「换源之后接着下」。
 *  · **换源**：某个镜像中途 403 / 断流，就地换下一个测速靠前的源，从 `.part` 的长度续上。
 *  · **校验**：2GB 的文件只靠长度判断完整性是不够的，下完按 SHA-256 核对，
 *    不匹配直接删掉重来，避免把半个文件喂给 NPU 引擎。
 *
 * 状态按「批次」聚合成一个百分比：一次下载四个 context 文件，UI 只需要一条进度条。
 */
data class AssetSpec(
    /** 展示名 / 文件名，二者一致。 */
    val name: String,
    /** GitHub 原始直链（镜像在测速后拼接）。 */
    val url: String,
    /** 期望字节数，0 表示未知。 */
    val bytes: Long,
    /** SHA-256 十六进制小写；空串表示跳过校验。 */
    val sha256: String,
    val target: File,
)

enum class AssetStatus { RUNNING, DONE, FAILED, CANCELLED }

data class AssetBatchState(
    val key: String,
    val label: String,
    val fileCount: Int,
    /** 1 起的序号，代表当前正在下第几个文件；全部完成时等于 fileCount。 */
    val fileIndex: Int,
    val fileName: String,
    /** 已完成的文件累计字节。 */
    val doneBytes: Long,
    /** 当前文件已写入的字节（含续传前保留的部分）。 */
    val currentBytes: Long,
    val totalBytes: Long,
    val status: AssetStatus,
    /** 当前使用的镜像名，空串表示还没开始。 */
    val mirror: String = "",
    val message: String = "",
) {
    val downloadedBytes: Long get() = doneBytes + currentBytes

    val progress: Float
        get() = if (totalBytes <= 0) 0f else (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)

    val active: Boolean get() = status == AssetStatus.RUNNING
}

object AssetDownloads {

    private val _states = MutableStateFlow<Map<String, AssetBatchState>>(emptyMap())
    val states: StateFlow<Map<String, AssetBatchState>> = _states.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 每一批的世代号。
     *
     * 取消后立刻重开同一批次时，旧协程的 `finally`/取消分支可能晚一步才跑到，
     * 若不加判断就会把新批次的 RUNNING/DONE 覆盖成 CANCELLED。世代号对不上的一律不写状态。
     */
    private val generations = ConcurrentHashMap<String, Int>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // 读超时按「两次读到数据之间的间隔」算，大文件慢速链路给到 30 秒足够。
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private const val BUFFER = 256 * 1024
    private const val MAX_ROUNDS = 3

    /** 目标文件是否已经是完整的一份（长度吻合，有哈希还要核哈希）。 */
    fun isComplete(spec: AssetSpec): Boolean {
        if (!spec.target.isFile) return false
        if (spec.bytes > 0 && spec.target.length() != spec.bytes) return false
        if (spec.sha256.isBlank()) return true
        return runCatching { sha256(spec.target).equals(spec.sha256, ignoreCase = true) }.getOrDefault(false)
    }

    /**
     * 启动一批下载。已有同名批次在跑时直接忽略，避免连点堆出两条并发下载。
     */
    fun start(key: String, label: String, specs: List<AssetSpec>) {
        if (jobs[key]?.isActive == true) return
        val generation = (generations[key] ?: 0) + 1
        generations[key] = generation
        val total = specs.sumOf { it.bytes.coerceAtLeast(0) }
        publish(
            AssetBatchState(
                key = key,
                label = label,
                fileCount = specs.size,
                fileIndex = 0,
                fileName = "",
                doneBytes = 0,
                currentBytes = 0,
                totalBytes = total,
                status = AssetStatus.RUNNING,
            ),
        )
        jobs[key] = scope.launch {
            runBatch(key, generation, label, specs, total)
        }
    }

    fun cancel(key: String) {
        jobs.remove(key)?.cancel()
        _states.update { map ->
            val current = map[key] ?: return@update map
            map + (key to current.copy(status = AssetStatus.CANCELLED, message = "已暂停，下次继续"))
        }
    }

    /** 等一批下完（更新安装流程用）。 */
    suspend fun await(key: String): AssetBatchState? {
        while (true) {
            val state = _states.value[key] ?: return null
            if (!state.active) return state
            delay(300)
        }
    }

    private suspend fun runBatch(
        key: String,
        generation: Int,
        label: String,
        specs: List<AssetSpec>,
        total: Long,
    ) {
        // 只有「当前这一代」的协程才有资格写状态，避免被取消的旧协程覆盖新批次。
        fun emit(state: AssetBatchState) {
            if (generations[key] == generation) publish(state)
        }
        fun finishJob() {
            if (generations[key] == generation) jobs.remove(key)
        }

        var done = 0L
        specs.forEachIndexed { index, spec ->
            if (isComplete(spec)) {
                done += spec.bytes.coerceAtLeast(0)
                emit(
                    AssetBatchState(
                        key = key,
                        label = label,
                        fileCount = specs.size,
                        fileIndex = index + 1,
                        fileName = spec.name,
                        doneBytes = done,
                        currentBytes = 0,
                        totalBytes = total,
                        status = AssetStatus.RUNNING,
                        message = "已存在，跳过",
                    ),
                )
                return@forEachIndexed
            }
            val base = AssetBatchState(
                key = key,
                label = label,
                fileCount = specs.size,
                fileIndex = index + 1,
                fileName = spec.name,
                doneBytes = done,
                currentBytes = 0,
                totalBytes = total,
                status = AssetStatus.RUNNING,
            )
            emit(base)
            val result = runCatching {
                fetch(spec) { current, mirror ->
                    emit(base.copy(currentBytes = current, mirror = mirror))
                }
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) {
                emit(base.copy(status = AssetStatus.CANCELLED, message = "已暂停"))
                throw error
            }
            if (error != null) {
                emit(
                    base.copy(
                        status = AssetStatus.FAILED,
                        message = "${spec.name}：${error.shortMessage()}",
                    ),
                )
                finishJob()
                return
            }
            done += spec.bytes.coerceAtLeast(0)
        }
        emit(
            AssetBatchState(
                key = key,
                label = label,
                fileCount = specs.size,
                fileIndex = specs.size,
                fileName = specs.lastOrNull()?.name.orEmpty(),
                doneBytes = done,
                currentBytes = 0,
                totalBytes = total,
                status = AssetStatus.DONE,
                message = "校验通过",
            ),
        )
        finishJob()
    }

    /**
     * 下载单个文件：先续传，失败换源，最多三轮（每轮重新测速）。
     *
     * `onProgress` 的第二个参数是当前源的名字，便于用户知道卡住时是哪条链路。
     */
    private suspend fun fetch(spec: AssetSpec, onProgress: (Long, String) -> Unit) {
        val part = File(spec.target.parentFile, spec.target.name + ".part")
        spec.target.parentFile?.mkdirs()
        // 残留的 .part 比目标还大，说明上次换了文件版本，直接丢弃。
        if (part.isFile && spec.bytes > 0 && part.length() > spec.bytes) part.delete()

        var lastError: Exception? = null
        for (round in 0 until MAX_ROUNDS) {
            val probes = GitHubMirror.rank(spec.url, force = round > 0)
            // 探测失败的直接跳过：否则每条死链要白等一次 connect timeout。
            val usable = probes.filter { it.ok }.ifEmpty { probes }
            for (probe in usable) {
                try {
                    transfer(probe.source, spec, part) { onProgress(it, probe.source.label) }
                    verify(spec, part)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
        }
        throw lastError ?: IOException("所有下载源均不可用")
    }

    private fun transfer(
        source: MirrorSource,
        spec: AssetSpec,
        part: File,
        onProgress: (Long) -> Unit,
    ) {
        var have = if (part.isFile) part.length() else 0L
        if (spec.bytes > 0 && have == spec.bytes) {
            onProgress(have)
            return
        }
        val request = Request.Builder()
            .url(source.wrap(spec.url))
            .header("User-Agent", GitHubMirror.USER_AGENT)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()

        client.newCall(request).execute().use { response ->
            when (response.code) {
                206 -> Unit
                200 -> {
                    // 源忽略了 Range：只能从头来，`.part` 里的旧数据作废。
                    have = 0L
                    part.delete()
                }
                416 -> {
                    // 已下满（或长度超出），交给 verify 判定。
                    if (spec.bytes > 0 && have == spec.bytes) {
                        onProgress(have)
                        return
                    }
                    part.delete()
                    throw IOException("续传位置无效")
                }
                else -> throw IOException("HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("空响应")
            var written = have
            var lastEmit = 0L
            FileOutputStream(part, true).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 250) {
                            lastEmit = now
                            onProgress(written)
                        }
                    }
                    out.flush()
                }
            }
            onProgress(written)
            if (spec.bytes > 0 && written < spec.bytes) {
                // 连接被中途掐断：保留 .part，下一轮从断点续。
                throw IOException("连接中断（${written / 1024 / 1024}MB / ${spec.bytes / 1024 / 1024}MB）")
            }
        }
    }

    private fun verify(spec: AssetSpec, part: File) {
        if (!part.isFile) throw IOException("文件未写入")
        if (spec.bytes > 0 && part.length() != spec.bytes) {
            throw IOException("体积不符 ${part.length()} / ${spec.bytes}")
        }
        if (spec.sha256.isNotBlank()) {
            val actual = sha256(part)
            if (!actual.equals(spec.sha256, ignoreCase = true)) {
                part.delete()
                throw IOException("SHA-256 校验失败")
            }
        }
        if (spec.target.exists()) spec.target.delete()
        if (!part.renameTo(spec.target)) {
            part.copyTo(spec.target, overwrite = true)
            part.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun publish(state: AssetBatchState) {
        _states.update { it + (state.key to state) }
    }

    /** 清掉已完成/失败的批次记录（页面离开时调用即可）。 */
    fun clearFinished() {
        _states.update { map -> map.filterValues { it.active } }
    }
}
