package io.github.sy220284.codexandroid

internal data class CodexPageSpacing(val horizontal: Float, val vertical: Float, val gap: Float)

internal data class CodexMenuBudget(val width: Float, val height: Float, val top: Float)
internal data class ComposerFooterSlot(val index: Int, val fraction: Float)

/** All budgets are in dp. Never demand more space than the actual window has. */
internal object CodexViewportPolicy {
    fun menu(width: Float, height: Float, protectedTop: Float, preferredWidth: Float): CodexMenuBudget {
        require(width > 0 && height > 0 && preferredWidth > 0 && protectedTop >= 0)
        val minimumRow = minOf(48f, height)
        val top = minOf(protectedTop, height - minimumRow)
        val margin = minOf(12f, (height - top - minimumRow).coerceAtLeast(0f))
        val usableWidth = (width - 32f).coerceAtLeast(minOf(width, 48f))
        return CodexMenuBudget(minOf(preferredWidth, usableWidth),
            minOf(420f, height - top - margin), top)
    }

    /** Estimate space required by controls using combined system and app text scale. */
    fun fitsActions(width: Float, fontScale: Float, count: Int, nominalItemWidth: Float,
                    gap: Float = 8f): Boolean {
        require(width >= 0 && fontScale > 0 && count > 0 && nominalItemWidth > 0 && gap >= 0)
        val itemWidth = maxOf(48f, nominalItemWidth * maxOf(1f, fontScale))
        return width >= count * itemWidth + (count - 1) * gap
    }

    const val composerMinimumInputWidth = 120f
    const val actionTarget = 48f
    const val floatingMenuWidth = 248f
    const val wideFloatingMenuWidth = 280f

    fun composerInline(width: Float, actionCount: Int, fontScale: Float): Boolean =
        width >= actionCount * actionTarget + composerMinimumInputWidth * maxOf(1f, fontScale)

    /** Permission/model share the available label space; mode and more keep
     * their explicit widths. Reflow into ordered rows only when needed. */
    fun composerFooter(width: Float, fontScale: Float, hasPermission: Boolean): List<List<ComposerFooterSlot>> {
        require(width > 0 && fontScale > 0)
        val scale = maxOf(1f, fontScale)
        val mode = 42f + 36f * scale
        val model = 18f + 80f * scale
        val permission = 40f + 48f * scale
        val widths = if (hasPermission) listOf(permission, model, mode, actionTarget) else listOf(model, mode, actionTarget)
        fun row(indices: List<Int>, stretch: Boolean): List<ComposerFooterSlot> {
            val total = indices.sumOf { widths[it].toDouble() }.toFloat()
            val spare = if (stretch) (width - total).coerceAtLeast(0f) else 0f
            val labels = indices.count { it < widths.size - 2 }
            return indices.map { i ->
                val addition = if (i < widths.size - 2 && labels > 0) spare / labels else 0f
                ComposerFooterSlot(i, (widths[i] + addition).coerceAtMost(width) / width)
            }
        }
        if (width >= widths.sum()) return listOf(row(widths.indices.toList(), true))
        val rows = mutableListOf<List<ComposerFooterSlot>>()
        val labels = (0 until widths.size - 2).toList()
        if (labels.sumOf { widths[it].toDouble() } <= width) rows += listOf(row(labels, true))
        else labels.forEach { rows += listOf(listOf(ComposerFooterSlot(it, 1f))) }
        val trailing = (widths.size - 2 until widths.size).toList()
        if (width >= mode + actionTarget) rows += listOf(row(trailing, false))
        else trailing.forEach { rows += listOf(listOf(ComposerFooterSlot(it, minOf(1f, widths[it] / width)))) }
        return rows
    }

    fun modelMenuFits(height: Float, fontScale: Float): Boolean =
        height >= 48f * 3 + 120f * maxOf(1f, fontScale)

    fun nestedReaderHeight(height: Float): Float = minOf(360f, height * .5f)

    /** Empty and unfocused is one line; editing or a retained draft is two lines. */
    fun composerVoiceVisible(supported: Boolean, emptyText: Boolean, hasInput: Boolean,
        running: Boolean, stopping: Boolean, sending: Boolean): Boolean =
        supported && emptyText && !hasInput && !running && !stopping && !sending

    fun composerInputLines(focused: Boolean, hasDraft: Boolean): Int =
        if (focused || hasDraft) 2 else 1

    fun pageSpacing(width: Float, height: Float, compact: Boolean): CodexPageSpacing {
        require(width > 0 && height > 0)
        val horizontal = minOf(when {
            compact || width < 350f -> 12f
            width >= 600f -> 24f
            else -> 18f
        }, width / 8f)
        val short = height < 480f
        return CodexPageSpacing(horizontal, if (compact || short) 12f else 20f,
            if (compact || short) 11f else 16f)
    }

    /** Dialog width includes real window margins, without consuming them twice. */
    fun overlayWidth(width: Float): Float {
        require(width > 0)
        val margin = minOf(if (width < 350f) 12f else 16f, width / 8f)
        return minOf(440f, width - margin * 2)
    }

    /** Protect header, footer and readable width when a keyboard reduces the available height. */
    fun panelSpacing(width: Float, height: Float): CodexPageSpacing {
        require(width > 0 && height > 0)
        val horizontal = minOf(if (width < 320f) 12f else 20f, width / 8f)
        val short = height < 480f
        return CodexPageSpacing(horizontal, if (short) 10f else 16f, if (short) 8f else 12f)
    }

    fun compactWorkArea(height: Float, imeVisible: Boolean, fontScale: Float): Boolean {
        require(height > 0 && fontScale > 0)
        return imeVisible || height < 480f || height < 560f && fontScale >= 1.5f
    }

    fun sheetHeight(height: Float, fraction: Float): Float {
        require(height > 0 && fraction > 0 && fraction <= 1)
        return height * fraction
    }
}

