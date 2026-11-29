package io.github.sy220284.codexandroid

/** A position belongs to the reply's content, not to the temporary lazy page.
 * The block ordinal is a proximity hint for repeated text or deleted content. */
internal object ReplyContentAnchorPolicy {
    data class Token(val block: MessageBlock, val ordinal: Int, val character: Int, val line: Boolean)
    data class Match(val ordinal: Int, val character: Int, val line: Boolean)

    fun displayed(block: PreparedReplyBlock): String =
        block.inline[block.block.text]?.joinToString("") { it.visible } ?: block.block.text

    fun resolve(token: Token, count: Int, at: (Int) -> PreparedReplyBlock,
        originalVisible: String): Match? {
        if (count == 0) return null
        val near = token.ordinal.coerceIn(0, count - 1)
        val direct = at(near)
        // The committed prefix and normal appends are the high-frequency path.
        if (direct.block == token.block)
            return Match(near, token.character.coerceIn(0, originalVisible.length), token.line)
        if (token.line && direct.block.kind == token.block.kind &&
            displayed(direct).startsWith(originalVisible))
            return Match(near, token.character, true)
        // A raw tail can become several parsed blocks; use the actual line's
        // surviving text, rather than its previous page index or pixel offset.
        val start = token.character.coerceIn(0, originalVisible.length)
        val lineEnd = originalVisible.indexOf('\n', start).let { if (it < 0) originalVisible.length else it }
        val excerpt = originalVisible.substring(start, minOf(lineEnd, start + 80)).trimEnd()
        var exact: Int? = null
        var contextual: Match? = null
        for (i in 0 until count) {
            val candidate = at(i)
            if (candidate.block == token.block &&
                (exact == null || kotlin.math.abs(i - near) < kotlin.math.abs(exact - near))) exact = i
            if (excerpt.isNotBlank()) {
                val value = displayed(candidate)
                val offset = value.indexOf(excerpt)
                val previous = contextual
                if (offset >= 0 && (previous == null ||
                    kotlin.math.abs(i - near) < kotlin.math.abs(previous.ordinal - near)))
                    contextual = Match(i, offset, token.line)
            }
        }
        exact?.let { return Match(it, token.character, token.line) }
        contextual?.let { return it }
        // The anchored text really disappeared. Remain in the same reply,
        // at the closest surviving content position, without following the tail.
        return Match(near, token.character.coerceIn(0, displayed(direct).length), token.line)
    }
}
