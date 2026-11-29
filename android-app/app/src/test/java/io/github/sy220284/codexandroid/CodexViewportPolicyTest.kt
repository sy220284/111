package io.github.sy220284.codexandroid

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test

class CodexViewportPolicyTest {
    @Test fun menuFitsWindowAndMeasuredHeaderAcrossWidthsHeightsAndFontScales() {
        for (width in listOf(240f, 320f, 360f, 393f, 411f, 600f))
            for (height in listOf(40f, 120f, 240f, 320f, 480f, 640f, 800f, 915f))
                for (header in listOf(0f, 56f, 72f, 96f, 140f))
                    for (preferred in listOf(248f, 280f)) {
                        val result = CodexViewportPolicy.menu(width, height, header, preferred)
                        assertTrue(result.width > 0 && result.width <= width && result.width <= preferred)
                        assertTrue(result.height > 0 && result.height <= 420f)
                        assertTrue(result.top + result.height <= height)
                        if (height >= header + 48f) assertEquals(header, result.top, 0f)
                        if (height >= 48f) assertTrue(result.height >= 48f)
                    }
    }

    @Test fun realPopupPositionRespectsBudgetAtBothEdgesAndDirections() {
        for (width in listOf(320, 360, 393, 411, 600))
            for (height in listOf(160, 280, 480, 800))
                for (header in listOf(0, 56, 100))
                    for (direction in LayoutDirection.entries) {
                        val budget = CodexViewportPolicy.menu(width.toFloat(), height.toFloat(), header.toFloat(), 280f)
                        val size = IntSize(budget.width.toInt(), budget.height.toInt())
                        val positioner = CodexAnchoredPosition(budget.top.toInt())
                        for (x in listOf(0, width / 2, width - 48))
                            for (y in listOf(0, height / 2, height - 48)) {
                                val anchor = IntRect(x, y, x + 48, y + 48)
                                val pos = positioner.calculatePosition(anchor, IntSize(width, height), direction, size)
                                assertTrue(pos.x >= 0 && pos.x + size.width <= width)
                                assertTrue(pos.y >= budget.top.toInt() && pos.y + size.height <= height)
                            }
                    }
    }

    @Test fun controlsReflowBeforeCombinedFontScaleCrowdsThem() {
        assertTrue(CodexViewportPolicy.fitsActions(320f, 1f, 2, 132f))
        assertFalse(CodexViewportPolicy.fitsActions(320f, 1.5f, 2, 132f))
        assertTrue(CodexViewportPolicy.fitsActions(620f, 2f, 2, 132f))
        assertFalse(CodexViewportPolicy.fitsActions(240f, 1f, 2, 132f))
    }

    @Test fun composerReservesExistingMinimumEditorWidthAndReflowsAllActions() {
        assertFalse(CodexViewportPolicy.composerInline(320f, 5, 1f))
        assertTrue(CodexViewportPolicy.composerInline(320f, 4, 1f))
        assertFalse(CodexViewportPolicy.composerInline(320f, 4, 1.5f))
        assertTrue(CodexViewportPolicy.composerInline(360f, 5, 1f))
        assertFalse(CodexViewportPolicy.modelMenuFits(220f, 1f))
        assertTrue(CodexViewportPolicy.modelMenuFits(300f, 1f))
        assertFalse(CodexViewportPolicy.modelMenuFits(300f, 1.5f))
        assertEquals(160f, CodexViewportPolicy.nestedReaderHeight(320f), 0f)
        assertEquals(360f, CodexViewportPolicy.nestedReaderHeight(915f), 0f)
    }

    @Test fun composerFooterKeepsOrderedTouchTargetsAndAdaptsToLargeText() {
        val normal = CodexViewportPolicy.composerFooter(332f, 1f, true)
        assertEquals(1, normal.size)
        assertEquals(listOf(0, 1, 2, 3), normal.single().map { it.index })
        val narrow = CodexViewportPolicy.composerFooter(292f, 1.5f, true)
        assertTrue(narrow.size > 1)
        for (width in listOf(200f, 292f, 332f, 600f)) for (scale in listOf(1f, 1.5f, 2f))
            for (permission in listOf(false, true)) {
                val rows = CodexViewportPolicy.composerFooter(width, scale, permission)
                assertEquals((0 until if (permission) 4 else 3).toList(), rows.flatten().map { it.index })
                rows.forEach { row ->
                    assertTrue(row.sumOf { it.fraction.toDouble() } <= 1.00001)
                    row.forEach { assertTrue(it.fraction * width >= 47.99f) }
                }
            }
    }

    @Test fun composerVoiceOnlyOccupiesTheEmptyIdleEditor() {
        assertTrue(CodexViewportPolicy.composerVoiceVisible(true, true, false, false, false, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(false, true, false, false, false, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(true, false, true, false, false, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(true, true, true, false, false, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(true, true, false, true, false, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(true, true, false, false, true, false))
        assertFalse(CodexViewportPolicy.composerVoiceVisible(true, true, false, false, false, true))
    }

    @Test fun composerUsesOneIdleLineAndTwoEditingLines() {
        assertEquals(1, CodexViewportPolicy.composerInputLines(false, false))
        assertEquals(2, CodexViewportPolicy.composerInputLines(true, false))
        assertEquals(2, CodexViewportPolicy.composerInputLines(true, true))
        assertEquals(2, CodexViewportPolicy.composerInputLines(false, true))
    }

    @Test fun pageSpacingAndWorkAreaFollowActualHeight() {
        assertEquals(12f, CodexViewportPolicy.pageSpacing(320f, 720f, false).horizontal, 0f)
        assertEquals(20f, CodexViewportPolicy.pageSpacing(411f, 915f, false).vertical, 0f)
        assertEquals(12f, CodexViewportPolicy.pageSpacing(411f, 300f, false).vertical, 0f)
        assertTrue(CodexViewportPolicy.compactWorkArea(300f, false, 1f))
        assertTrue(CodexViewportPolicy.compactWorkArea(530f, false, 1.5f))
        assertTrue(CodexViewportPolicy.compactWorkArea(800f, true, 1f))
        assertFalse(CodexViewportPolicy.compactWorkArea(800f, false, 1.5f))
    }

    @Test fun overlaysAndPanelPaddingFitNarrowWindowsAndLargeScreens() {
        assertEquals(296f, CodexViewportPolicy.overlayWidth(320f), 0f)
        assertEquals(361f, CodexViewportPolicy.overlayWidth(393f), 0f)
        assertEquals(440f, CodexViewportPolicy.overlayWidth(800f), 0f)
        for (width in listOf(40f, 240f, 320f, 393f, 600f, 840f))
            for (height in listOf(80f, 240f, 480f, 800f)) {
                val panel = CodexViewportPolicy.overlayWidth(width)
                assertTrue(panel > 0 && panel < width)
                val spacing = CodexViewportPolicy.panelSpacing(panel, height)
                assertTrue(spacing.horizontal * 2 < panel)
                assertTrue(spacing.vertical * 2 < height)
                assertEquals(if (height < 480f) 8f else 12f, spacing.gap, 0f)
            }
    }

    @Test fun sheetsUseVisibleHeightRatherThanNominalScreenHeight() {
        assertEquals(275.2f, CodexViewportPolicy.sheetHeight(320f, .86f), .01f)
        assertEquals(352f, CodexViewportPolicy.sheetHeight(400f, .88f), .01f)
        assertEquals(640f, CodexViewportPolicy.sheetHeight(640f, 1f), .01f)
    }
}
