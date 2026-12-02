package cn.yangrq.weixuan.agent.terminal

/**
 * 分段读取文本时的字节游标计算。
 *
 * 移植自上游 Eta `6d980679f fix(tools): 按实际输出文本字节数推进 UTF-8 分块读取游标`（2026-11-16）。
 *
 * 原来的 `read_file` 把「读到的原始字节数」直接当作下一次的 `offset_bytes`：
 * - 段尾正好切在一个多字节字符中间时，该字符被解码成替换符，下一段又从它中间开始，**必然重复/丢字**；
 * - `content` 还会按字符数二次截断，此时原始字节数远大于真正输出的内容，**游标直接跳过没展示的部分**。
 *
 * 这里统一成：只解码完整字符，游标只推进到「确实输出给模型的那段文本」的字节长度。
 */
internal object Utf8Chunks {

    /** 单段最多输出的字符数，与工具结果的既有上限保持一致。 */
    const val MAX_OUTPUT_CHARS = 16_000

    /**
     * 解码一段字节并给出「已消费字节数」。
     *
     * @return first = 实际输出的文本；second = 这段文本对应的字节长度（可直接加到 offset 上）
     */
    fun decode(bytes: ByteArray, maxChars: Int = MAX_OUTPUT_CHARS): Pair<String, Int> {
        val complete = completePrefix(bytes)
        val decoded = complete.decodeToString()
        val text = when {
            decoded.length <= maxChars -> decoded
            // 不在代理对中间截断，否则前端会渲染出半个 emoji
            decoded[maxChars - 1].isHighSurrogate() -> decoded.substring(0, maxChars - 1)
            else -> decoded.substring(0, maxChars)
        }
        return text to text.toByteArray(Charsets.UTF_8).size
    }

    /** 丢掉末尾不完整的多字节序列，保证解码终点落在字符边界上。 */
    private fun completePrefix(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        var index = bytes.size - 1
        // 往回找最近一个非续字节（0b10xxxxxx 是续字节）
        while (index >= 0 && (bytes[index].toInt() and 0xC0) == 0x80) {
            index--
            if (bytes.size - index > 4) break
        }
        if (index < 0) return bytes
        val lead = bytes[index].toInt() and 0xFF
        val expected = when {
            lead and 0x80 == 0x00 -> 1
            lead and 0xE0 == 0xC0 -> 2
            lead and 0xF0 == 0xE0 -> 3
            lead and 0xF8 == 0xF0 -> 4
            else -> return bytes
        }
        val available = bytes.size - index
        return if (available < expected) bytes.copyOf(index) else bytes
    }
}
