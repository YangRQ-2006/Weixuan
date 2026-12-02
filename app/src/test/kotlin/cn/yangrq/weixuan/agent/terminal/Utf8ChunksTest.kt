package cn.yangrq.weixuan.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class Utf8ChunksTest {

    @Test
    fun decodeDropsTheHalfCharacterAtTheChunkTailInsteadOfRepeatingIt() {
        val full = "中文abc世界的尾巴"
        val bytes = full.toByteArray(Charsets.UTF_8)
        // 故意切在「世」字的第二字节之后
        val cut = full.indexOf("世").let { charIndex ->
            full.take(charIndex + 1).toByteArray(Charsets.UTF_8).size - 1
        }
        val chunk = bytes.copyOf(cut)

        val (text, consumed) = Utf8Chunks.decode(chunk)

        assertEquals("中文abc", text)
        assertEquals("中文abc".toByteArray(Charsets.UTF_8).size, consumed)
        assertFalse(text.contains('\uFFFD'))
        // 用上一次的游标继续读，能从被丢掉的那个字符完整开始
        assertEquals("世界的尾巴", Utf8Chunks.decode(bytes.copyOfRange(consumed, bytes.size)).first)
    }

    @Test
    fun decodeReportsByteLengthOfTheTextActuallyShown() {
        val bytes = "一二三四五".repeat(10).toByteArray(Charsets.UTF_8)

        val (text, consumed) = Utf8Chunks.decode(bytes, maxChars = 7)

        assertEquals(7, text.length)
        assertEquals(text.toByteArray(Charsets.UTF_8).size, consumed)
    }

    @Test
    fun decodeNeverSplitsASurrogatePair() {
        val emoji = "\uD83D\uDE00" // 😀
        val bytes = ("ab" + emoji + emoji).toByteArray(Charsets.UTF_8)

        val (text, _) = Utf8Chunks.decode(bytes, maxChars = 3)

        assertEquals("ab", text)
        assertFalse(text.last().isHighSurrogate())
    }
}
