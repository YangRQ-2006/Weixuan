package cn.yangrq.weixuan.agent.voice

/**
 * 把模型输出的 Markdown 还原成适合朗读的连续文本，再切成短句送入 TTS 队列。
 *
 * 目标不是“忠实还原语法”，而是让人耳朵听得懂：
 * - 围栏代码整段丢弃（念 `val`、`();` 只会打断节奏）；
 * - 链接只念标题，图片不念；
 * - 表格把竖线换成逗号，分隔行丢弃；
 * - 所有 Markdown 标记符号清掉，避免念出“星号星号”。
 *
 * 分句放在这里而不是交给引擎：系统 TTS 对长文本的断句策略不可控，且 `QUEUE_FLUSH`
 * 只能整条打断，做不到“读到一半停下”。
 */
internal object EtaSpeechText {

    private const val MAX_CHARS = 6_000
    private const val MAX_CHUNK = 120
    private const val MIN_CHUNK = 8

    private val fenceRegex = Regex("(?ms)^```[^\\n]*\\n.*?^```[ \\t]*$")
    private val imageRegex = Regex("!\\[[^\\]]*]\\([^)]*\\)")
    private val linkRegex = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val tableDelimiterRegex = Regex("(?m)^[ \\t]*\\|?[ \\t:|-]+\\|[ \\t:|-]*$")
    private val tableCellRegex = Regex("\\s*\\|\\s*")
    private val headingRegex = Regex("(?m)^[ \\t]*#{1,6}[ \\t]*")
    private val quoteRegex = Regex("(?m)^[ \\t]*>[ \\t]?")
    private val listMarkerRegex = Regex("(?m)^[ \\t]*(?:[-*+]|\\d{1,3}[.)])[ \\t]+")
    private val emphasisRegex = Regex("[*_~`]+")
    private val htmlTagRegex = Regex("<[^>]{1,200}>")
    private val horizontalSpaceRegex = Regex("[ \\t\\u00A0]+")
    private val blankLineRegex = Regex("\\n{3,}")
    private val lineBreakRegex = Regex("\\\\n")

    /** 朗读入口：返回按句切好的片段，空内容返回空列表。 */
    fun chunks(raw: String): List<String> = split(normalize(raw))

    internal fun normalize(raw: String): String {
        var text = raw.take(MAX_CHARS * 2)
        text = fenceRegex.replace(text, "\n")
        text = imageRegex.replace(text, "")
        text = linkRegex.replace(text, "\u0024" + "1")
        text = tableDelimiterRegex.replace(text, "")
        text = tableCellRegex.replace(text, "，")
        text = headingRegex.replace(text, "")
        text = quoteRegex.replace(text, "")
        text = listMarkerRegex.replace(text, "")
        text = htmlTagRegex.replace(text, "")
        text = emphasisRegex.replace(text, "")
        text = lineBreakRegex.replace(text, "\n")
        text = horizontalSpaceRegex.replace(text, " ")
        text = blankLineRegex.replace(text, "\n\n")
        return text.trim().take(MAX_CHARS)
    }

    private fun split(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val sentences = ArrayList<String>()
        text.split('\n').forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            var start = 0
            for (index in trimmed.indices) {
                if (trimmed[index] in "。！？!?；;") {
                    trimmed.substring(start, index + 1).trim()
                        .takeIf(String::isNotEmpty)
                        ?.let(sentences::add)
                    start = index + 1
                }
            }
            trimmed.substring(start).trim()
                .takeIf(String::isNotEmpty)
                ?.let(sentences::add)
        }
        if (sentences.isEmpty()) return emptyList()

        // 过短的句子单独朗读会被引擎读成一个个碎片，先并到前一句。
        val merged = ArrayList<String>()
        for (sentence in sentences) {
            if (
                sentence.length < MIN_CHUNK &&
                merged.isNotEmpty() &&
                merged.last().length + sentence.length <= MAX_CHUNK
            ) {
                merged[merged.lastIndex] = merged.last() + "，" + sentence
            } else {
                merged += sentence
            }
        }

        // 超长句按逗号/顿号再切，保证单次 speak 不会被引擎内部截断。
        val chunks = ArrayList<String>()
        for (sentence in merged) {
            if (sentence.length <= MAX_CHUNK) {
                chunks += sentence
                continue
            }
            var rest = sentence
            while (rest.length > MAX_CHUNK) {
                val candidates = charArrayOf('，', '、', ',', ' ')
                val cut = rest.lastIndexOfAny(candidates, MAX_CHUNK)
                    .takeIf { it >= MIN_CHUNK }
                    ?: MAX_CHUNK - 1
                chunks += rest.substring(0, cut + 1)
                rest = rest.substring(cut + 1)
            }
            rest.takeIf(String::isNotBlank)?.let(chunks::add)
        }
        return chunks
    }
}
