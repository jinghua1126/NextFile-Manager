package com.nextfile.manager.util

import java.text.Normalizer

/**
 * Character clean-up shared by the document extractors.
 *
 * Many Chinese PDFs (and a few EPUBs) map their glyphs to **Kangxi radicals** or
 * to CJK compatibility ideographs instead of the normal unified ideographs:
 * `⼀` (U+2F00) instead of `一` (U+4E00), `⼤` (U+2F24) instead of `大`. They look
 * identical but compare differently, so a search for 一时 would never find the
 * text. Unicode's NFKC form folds exactly those ranges onto the normal
 * ideographs, so that is what this does — one character at a time, and only for
 * the affected blocks (NFKC on the whole string would also rewrite punctuation
 * widths, which search already treats as equivalent and should not change).
 */
object TextNorm {

    /**
     * Kangxi radicals (U+2F00-U+2FDF) and CJK radicals supplement
     * (U+2E80-U+2EFF) plus the compatibility ideographs block (U+F900-U+FAFF).
     */
    private fun affected(c: Char): Boolean =
        c.code in 0x2E80..0x2FDF || c.code in 0xF900..0xFAFF

    fun fix(c: Char): Char {
        if (!affected(c)) return c
        val mapped = try {
            val n = Normalizer.normalize(c.toString(), Normalizer.Form.NFKC)
            if (n.length == 1 && n[0] != c) n[0] else null
        } catch (e: Exception) {
            null
        }
        // Unicode only ships decompositions for the Kangxi block; the
        // "C-simplified" radicals of U+2E80-U+2EFF have none, so the common
        // ones are listed by hand.
        return mapped ?: SIMPLIFIED[c] ?: c
    }

    /**
     * Every radical of the supplement block (U+2E80-U+2EF3) that NFKC leaves
     * alone, mapped to the character it stands for — `⺠` to 民, `⻄` to 西,
     * `⻅` to 见. The two strings are parallel: entry *i* of `to` belongs to
     * entry *i* of [from].
     */
    private val SIMPLIFIED: Map<Char, Char> = buildMap {
        val from = "\u2e81\u2e82\u2e83\u2e84\u2e85\u2e86\u2e87\u2e88\u2e89\u2e8a" +
            "\u2e8b\u2e8c\u2e8d\u2e8e\u2e8f\u2e90\u2e91\u2e92\u2e93\u2e94" +
            "\u2e95\u2e96\u2e97\u2e98\u2e99\u2e9b\u2e9c\u2e9d\u2e9e\u2e9f" +
            "\u2ea0\u2ea1\u2ea2\u2ea3\u2ea4\u2ea5\u2ea6\u2ea7\u2ea8\u2ea9" +
            "\u2eaa\u2eab\u2eac\u2ead\u2eae\u2eaf\u2eb0\u2eb1\u2eb2\u2eb3" +
            "\u2eb4\u2eb5\u2eb6\u2eb7\u2eb8\u2eb9\u2eba\u2ebb\u2ebc\u2ebd" +
            "\u2ebe\u2ebf\u2ec0\u2ec1\u2ec2\u2ec3\u2ec4\u2ec5\u2ec6\u2ec7" +
            "\u2ec8\u2ec9\u2eca\u2ecb\u2ecc\u2ecd\u2ece\u2ecf\u2ed0\u2ed1" +
            "\u2ed2\u2ed3\u2ed4\u2ed5\u2ed6\u2ed7\u2ed8\u2ed9\u2eda\u2edb" +
            "\u2edc\u2edd\u2ede\u2edf\u2ee0\u2ee1\u2ee2\u2ee3\u2ee4\u2ee5" +
            "\u2ee6\u2ee7\u2ee8\u2ee9\u2eea\u2eeb\u2eec\u2eed\u2eee\u2eef" +
            "\u2ef0\u2ef1\u2ef2\u2ef3"
        val to = "\u5382\u4e59\u4e59\u4e59\u4eba\u5182\u51e0\u5200\u5200\u535c" +
            "\u5369\u5c0f\u5c0f\u5c22\u5c22\u5c22\u5c22\u5df3\u5e7a\u5f50" +
            "\u5f50\u5fc3\u5fc3\u624b\u6534\u6b79\u65e5\u6708\u6b79\u6bcd" +
            "\u6c11\u6c34\u6c34\u706b\u722a\u722a\u723f\u725b\u72ac\u7389" +
            "\u758b\u76ee\u793a\u793a\u7af9\u7cf8\u7ea0\u7f51\u7f51\u7f51" +
            "\u7f51\u7f51\u7f8a\u7f8a\u7f8a\u8001\u807f\u807f\u8089\u81fc" +
            "\u8279\u8279\u8279\u864d\u8863\u897f\u897f\u89c1\u89d2\u89d2" +
            "\u8ba0\u8d1d\u8db3\u8f66\u8fb6\u8fb6\u8fb6\u9091\u9485\u957f" +
            "\u957f\u957f\u95e8\u961c\u961c\u96e8\u9752\u97e6\u9875\u98ce" +
            "\u98de\u98df\u98df\u98df\u9963\u9996\u9a6c\u9aa8\u9b3c\u9c7c" +
            "\u9e1f\u5364\u9ea6\u9ec4\u9efe\u9f4a\u9f50\u9f52\u9f7f\u9f8d" +
            "\u9f99\u9f9c\u9f9c\u9f9f"
        for (i in from.indices) put(from[i], to[i])
    }

    /** Convenience for whole strings (used by the plain-text reader). */
    fun fix(s: String): String {
        var first = -1
        for (i in s.indices) {
            if (affected(s[i])) {
                first = i
                break
            }
        }
        if (first < 0) return s
        val sb = StringBuilder(s.length)
        sb.append(s, 0, first)
        for (i in first until s.length) sb.append(fix(s[i]))
        return sb.toString()
    }
}
