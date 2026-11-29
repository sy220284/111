package io.github.sy220284.codexandroid

/** Null means no ready request. Only actual owner changes restart a page read. */
internal data class ConversationReadScope(val thread: String, val account: Long, val session: Long) {
    companion object {
        fun create(thread: String?, account: Long, session: Long?): ConversationReadScope? =
            if (thread == null || session == null) null else ConversationReadScope(thread, account, session)
    }
}

internal data class ComposerAnalysisReadScope(val owner: String, val model: String?,
    val selection: String, val account: Long, val session: Long)
