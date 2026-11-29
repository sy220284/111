package io.github.sy220284.codexandroid

/** A bounded, saveable identity for the reading character and its surroundings.
 * Page ordinals are proximity hints, not the identity of the original text. */
internal object ReplyContentAnchorPolicy {
    private const val CONTEXT = 64
    data class Token(val kind: String, val fingerprint: Int, val ordinal: Int, val character: Int,
        val line: Boolean, val before: String, val after: String, val previous: Int?, val next: Int?)
    data class Match(val ordinal: Int, val character: Int, val line: Boolean)

    fun displayed(block: PreparedReplyBlock): String =
        if (block.block.kind == "table") block.block.text
        else block.inline[block.block.text]?.joinToString("") { it.visible } ?: block.block.text

    fun token(count: Int, at: (Int) -> PreparedReplyBlock, ordinal: Int,
        character: Int, line: Boolean, visible: String = displayed(at(ordinal))): Token {
        val block = at(ordinal).block
        val offset = character.coerceIn(0, visible.length)
        return Token(block.kind, at(ordinal).readingFingerprint, ordinal, offset, line,
            visible.substring((offset - CONTEXT).coerceAtLeast(0), offset),
            visible.substring(offset, (offset + CONTEXT).coerceAtMost(visible.length)),
            if (ordinal > 0) at(ordinal - 1).readingFingerprint else null,
            if (ordinal + 1 < count) at(ordinal + 1).readingFingerprint else null)
    }

    private fun neighbors(t: Token, count: Int, at: (Int) -> PreparedReplyBlock, i: Int): Int =
        (if (t.previous == (if (i > 0) at(i - 1).readingFingerprint else null)) 1 else 0) +
        (if (t.next == (if (i + 1 < count) at(i + 1).readingFingerprint else null)) 1 else 0)

    private fun prefix(a: String, b: String): Int {
        var n = 0
        while (n < minOf(a.length, b.length) && a[n] == b[n]) n++
        return n
    }
    private fun suffix(a: String, b: String): Int {
        var n = 0
        while (n < minOf(a.length, b.length) && a[a.lastIndex - n] == b[b.lastIndex - n]) n++
        return n
    }
    fun resolve(t: Token, count: Int, at: (Int) -> PreparedReplyBlock): Match? {
        if (count == 0) return null
        val near = t.ordinal.coerceIn(0, count - 1)
        val direct = at(near)
        fun exact(b: PreparedReplyBlock) = b.block.kind == t.kind && b.readingFingerprint == t.fingerprint
        fun context(v: String, p: Int): Int =
            suffix(t.before, v.substring((p - CONTEXT).coerceAtLeast(0), p)) +
                prefix(t.after, v.substring(p, (p + CONTEXT).coerceAtMost(v.length)))
        val value = displayed(direct)
        val offset = t.character.coerceIn(0, value.length)
        val full = t.before.length + t.after.length
        if (exact(direct) && neighbors(t, count, at, near) == 2 && context(value, offset) == full)
            return Match(near, offset, t.line)
        var best: Match? = null
        var score = Int.MIN_VALUE
        fun consider(i: Int, p: Int, weight: Int) {
            val old = best
            if (weight > score || (weight == score && old != null &&
                    kotlin.math.abs(i - near) < kotlin.math.abs(old.ordinal - near))) {
                score = weight
                best = Match(i, p, t.line)
            }
        }
        val right = t.after.substringBefore('\n').take(16)
        val left = t.before.substringAfterLast('\n').takeLast(16)
        for (i in 0 until count) {
            val b = at(i)
            val text = displayed(b)
            val adjacent = neighbors(t, count, at, i)
            if (exact(b)) {
                val p = t.character.coerceIn(0, text.length)
                if (context(text, p) == full) consider(i, p, 1000 + adjacent * 100 + full)
            }
            // Compare both sides of every surviving occurrence, not the first
            // textual match. Raw tails may become multiple Markdown blocks.
            for ((needle, shift) in listOf(right to 0, left to left.length)) {
                if (needle.isBlank()) continue
                var start = text.indexOf(needle)
                while (start >= 0) {
                    val p = start + shift
                    val evidence = context(text, p)
                    if (evidence >= minOf(8, needle.length))
                        consider(i, p, evidence * 4 + adjacent * 8)
                    start = text.indexOf(needle, start + 1)
                }
            }
        }
        best?.let { return it }
        // If the reading text vanished completely, the nearest surviving
        // neighboring block provides a better boundary than the old page.
        var survivor: Match? = null
        var distance = Int.MAX_VALUE
        for (i in 0 until count) {
            val fingerprint = at(i).readingFingerprint
            if (fingerprint != t.previous && fingerprint != t.next) continue
            val d = kotlin.math.abs(i - near)
            if (d < distance) {
                distance = d
                survivor = Match(i, if (fingerprint == t.previous) displayed(at(i)).length else 0, t.line)
            }
        }
        return survivor ?: Match(near, offset, t.line)
    }
}
