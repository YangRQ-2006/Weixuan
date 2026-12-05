package cn.yangrq.weixuan.agent.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 系统 TextToSpeech 的朗读出口。
 *
 * 设计取舍：
 * - **懒初始化**：推出消息不点朗读就完全不碰引擎，避免冷启动时多绑一个系统服务；
 * - **进程级单例**：TTS 本身是进程资源，聊天页、助手悬浮层、未来的通知播报共用一份，
 *   引擎句柄不随页面销毁而抖动；
 * - **状态用 Compose state**：消息条按钮直接读 [speakingId] 决定显示播放还是停止，
 *   不需要额外的事件总线。
 *
 * 文本清洗与分句在 [EtaSpeechText]，这里只负责队列和生命周期。
 */
internal class EtaSpeechOutput(private val context: Context) {

    /** 正在朗读的消息 id；null 表示空闲。 */
    var speakingId: String? by mutableStateOf(null)
        private set

    /** 引擎已就绪且至少有一个可用语言。 */
    var ready: Boolean by mutableStateOf(false)
        private set

    /** 系统没有可用引擎或缺中文语音数据。 */
    var unavailable: Boolean by mutableStateOf(false)
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val utteranceSequence = AtomicInteger()
    private var engine: TextToSpeech? = null
    private var initializing = false
    private var initStatus: Int? = null
    private var pendingRequest: Pair<String, String>? = null

    fun toggle(messageId: String, text: String) {
        if (speakingId == messageId) stop() else speak(messageId, text)
    }

    fun speak(messageId: String, raw: String) {
        val chunks = EtaSpeechText.chunks(raw)
        if (chunks.isEmpty()) return
        val tts = engine
        if (tts == null || !ready) {
            // 引擎还在初始化：记住这次请求，就绪后自动补播。
            pendingRequest = messageId to raw
            ensureEngine()
            return
        }
        start(tts, messageId, chunks)
    }

    fun stop() {
        pendingRequest = null
        speakingId = null
        engine?.stop()
    }

    private fun start(tts: TextToSpeech, messageId: String, chunks: List<String>) {
        tts.stop()
        speakingId = messageId
        val batch = utteranceSequence.incrementAndGet()
        chunks.forEachIndexed { index, chunk ->
            // id 里带序号和总数，onDone 只在最后一句回收状态，避免提前熄灭按钮。
            val utteranceId = "wx:$batch:$index:${chunks.size}"
            tts.speak(
                chunk,
                if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null,
                utteranceId,
            )
        }
    }

    private fun ensureEngine() {
        if (engine != null || initializing) return
        initializing = true
        val created = TextToSpeech(context) { status ->
            // 少数 ROM 会在构造器内同步回调，此时 engine 尚未赋值。
            if (engine == null) initStatus = status else applyInit(status)
        }
        engine = created
        initStatus?.let { status ->
            initStatus = null
            applyInit(status)
        }
    }

    private fun applyInit(status: Int) {
        val tts = engine ?: return
        initializing = false
        if (status != TextToSpeech.SUCCESS) {
            unavailable = true
            pendingRequest = null
            return
        }
        tts.setOnUtteranceProgressListener(progressListener)
        val result = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
        val languageOk = result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED
        ready = languageOk
        unavailable = !languageOk
        val request = pendingRequest
        pendingRequest = null
        if (languageOk && request != null) {
            val chunks = EtaSpeechText.chunks(request.second)
            if (chunks.isNotEmpty()) start(tts, request.first, chunks)
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            val parts = utteranceId?.split(':') ?: return
            if (parts.size != 4 || parts[0] != "wx") return
            val index = parts[2].toIntOrNull() ?: return
            val total = parts[3].toIntOrNull() ?: return
            if (index == total - 1) {
                // 回调在 TTS 的 binder 线程，状态写回必须切主线程。
                mainHandler.post { speakingId = null }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            mainHandler.post { speakingId = null }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            mainHandler.post { speakingId = null }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            mainHandler.post { speakingId = null }
        }
    }
}

/** 进程级单例宿主：调用方只拿实例，不管理引擎生命周期。 */
internal object EtaSpeechHost {
    @Volatile
    private var instance: EtaSpeechOutput? = null

    fun of(context: Context): EtaSpeechOutput =
        instance ?: synchronized(this) {
            instance ?: EtaSpeechOutput(context.applicationContext).also { instance = it }
        }
}
