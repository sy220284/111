package io.github.sy220284.codexandroid

/** The user authorizes these exact values, not mutable composer or route state. */
internal data class TerminalExecutionConfirmation(
    val command: String, val tty: Boolean, val network: Boolean,
    val workspace: String, val thread: String?, val epoch: Long?, val account: Long
) {
    init { require(command.isNotBlank()) }
    val risk: TerminalCommandRisk get() = TerminalCommandPolicy.evaluate(command)

    fun matches(workspace: String, thread: String?, epoch: Long?, account: Long,
        switching: Boolean): Boolean = !switching && this.workspace == workspace &&
        this.thread == thread && this.epoch == epoch && this.account == account

    /** A disconnected preview cannot become a command authorization. */
    fun executionOwner(workspace: String, thread: String?, epoch: Long?, account: Long,
        switching: Boolean): TaskRequestOwner? =
        if (matches(workspace, thread, epoch, account, switching))
            this.epoch?.let { TaskRequestOwner(it, this.account) }
        else null
}
