package cn.yangrq.weixuan.local

import android.content.Context
import org.json.JSONObject

/**
 * CLIP BPE 分词器（SD1.5 text_encoder 用的 openai/clip-vit-large-patch14 词表）。
 *
 * 与 HF `CLIPTokenizer` 对齐的几处细节：
 *  1. 文本先按 CLIP 的正则切块：字母串 / **单个数字** / 连续标点；
 *  2. 每块按 bytes→unicode 映射成可见字符，**最后一个字符**追加 `</w>`；
 *  3. BPE 合并按 merges.txt 里的排名取最小（键是空格分隔的两个符号）；
 *  4. 定长 77：首位 BOS(49406)，随后 token，末位 EOS(49407)，不足用 EOS 补。
 *
 * 词表从 assets/npu 读入，进程内单例缓存。
 */
class ClipTokenizer private constructor(
    private val encoder: Map<String, Int>,
    private val bpeRanks: Map<Pair<String, String>, Int>,
) {

    companion object {
        private const val BOS = 49406
        private const val EOS = 49407
        private const val MAX_LEN = 77

        @Volatile
        private var instance: ClipTokenizer? = null

        fun get(context: Context): ClipTokenizer = instance ?: synchronized(this) {
            instance ?: load(context).also { instance = it }
        }

        private fun load(context: Context): ClipTokenizer {
            val vocabJson =
                context.assets.open("npu/vocab.json").bufferedReader().use { it.readText() }
            val obj = JSONObject(vocabJson)
            val encoder = HashMap<String, Int>(obj.length() * 2)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                encoder[k] = obj.getInt(k)
            }
            val ranks = HashMap<Pair<String, String>, Int>(50000)
            context.assets.open("npu/merges.txt").bufferedReader().useLines { lines ->
                var rank = 0
                lines.forEach { line ->
                    val s = line.trim()
                    if (s.isEmpty() || s.startsWith("#")) return@forEach
                    val parts = s.split(' ')
                    if (parts.size == 2) ranks[parts[0] to parts[1]] = rank
                    rank++
                }
            }
            return ClipTokenizer(encoder, ranks)
        }

        /** GPT-2 风格的 bytes→unicode 表 */
        private val bytesToUnicode: Map<Int, Char> by lazy {
            val bs = mutableListOf<Int>()
            for (b in '!'.code..'~'.code) bs.add(b)
            for (b in '¡'.code..'¬'.code) bs.add(b)
            for (b in '®'.code..'ÿ'.code) bs.add(b)
            val cs = bs.toMutableList()
            var n = 0
            for (b in 0..255) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            bs.mapIndexed { i, b -> b to cs[i].toChar() }.toMap()
        }
    }

    /** CLIP 预分词：字母串 / 单个数字 / 连续标点（跳过空白） */
    private fun preTokenize(text: String): List<String> {
        val out = ArrayList<String>(16)
        val sb = StringBuilder()
        var mode = 0  // 0 空 1 字母 2 标点
        fun flush() {
            if (sb.isNotEmpty()) {
                out.add(sb.toString())
                sb.clear()
            }
            mode = 0
        }
        for (ch in text) {
            when {
                ch.isWhitespace() -> flush()
                ch.isLetter() -> {
                    if (mode != 1) flush()
                    sb.append(ch)
                    mode = 1
                }
                ch.isDigit() -> {
                    flush()
                    out.add(ch.toString())
                }
                else -> {
                    if (mode != 2) flush()
                    sb.append(ch)
                    mode = 2
                }
            }
        }
        flush()
        return out
    }

    private fun bpe(token: String): List<String> {
        var word = token.map { it.toString() }.toMutableList()
        word[word.size - 1] = word[word.size - 1] + "</w>"
        if (word.size == 1) return word
        var pairs = getPairs(word)
        while (true) {
            var best: Pair<String, String>? = null
            var bestRank = Int.MAX_VALUE
            for (p in pairs) {
                val r = bpeRanks[p] ?: continue
                if (r < bestRank) {
                    bestRank = r
                    best = p
                }
            }
            val pivot = best ?: break
            val (first, second) = pivot
            val next = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == first && word[i + 1] == second) {
                    next.add(first + second)
                    i += 2
                } else {
                    next.add(word[i])
                    i += 1
                }
            }
            word = next
            if (word.size == 1) break
            pairs = getPairs(word)
        }
        return word
    }

    private fun getPairs(word: List<String>): Set<Pair<String, String>> {
        val set = HashSet<Pair<String, String>>(word.size)
        for (i in 0 until word.size - 1) set.add(word[i] to word[i + 1])
        return set
    }

    /** 文本 → 77 个 token id */
    fun encode(text: String, maxLen: Int = MAX_LEN): IntArray {
        val ids = ArrayList<Int>(maxLen)
        ids.add(BOS)
        outer@ for (tok in preTokenize(text.lowercase())) {
            val mapped = buildString {
                for (b in tok.toByteArray(Charsets.UTF_8)) append(bytesToUnicode[b.toInt() and 0xFF])
            }
            if (mapped.isEmpty()) continue
            for (piece in bpe(mapped)) {
                val id = encoder[piece] ?: continue
                ids.add(id)
                if (ids.size >= maxLen - 1) break@outer
            }
        }
        ids.add(EOS)
        while (ids.size < maxLen) ids.add(EOS)
        return ids.toIntArray()
    }
}
