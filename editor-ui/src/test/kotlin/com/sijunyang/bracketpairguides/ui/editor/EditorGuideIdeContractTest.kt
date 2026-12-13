package com.sijunyang.bracketpairguides.ui.editor

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.application.options.CodeStyle
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.editor.ex.MarkupModelEx
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.RangeHighlighter
import java.awt.Rectangle
import java.awt.Color
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import com.intellij.openapi.editor.ex.RangeHighlighterEx
import com.intellij.openapi.editor.impl.event.MarkupModelListener
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ref.GCWatcher
import com.sijunyang.bracketpairguides.model.AnalysisLimit
import com.sijunyang.bracketpairguides.model.BraceMatcherAvailability
import com.sijunyang.bracketpairguides.model.BracketGuide
import com.sijunyang.bracketpairguides.model.BracketPair
import com.sijunyang.bracketpairguides.model.OffsetRange
import com.sijunyang.bracketpairguides.model.result.AnalysisResult
import com.sijunyang.bracketpairguides.model.result.BracketView
import com.sijunyang.bracketpairguides.model.result.GuideEdits
import com.sijunyang.bracketpairguides.model.result.TokenWindow
import com.sijunyang.bracketpairguides.ui.editor.highlighting.NativeGuideAdvisory
import com.sijunyang.bracketpairguides.ui.policy.EditorActivity
import com.sijunyang.bracketpairguides.ui.policy.EditorCapabilities
import com.sijunyang.bracketpairguides.ui.preferences.BracketGuidePreferences
import com.sijunyang.bracketpairguides.ui.presentation.BracketGuideDrawing
import com.sijunyang.bracketpairguides.ui.presentation.BracketColorPalette
import com.sijunyang.bracketpairguides.ui.presentation.GuideAppearance
import com.sijunyang.bracketpairguides.ui.presentation.DocumentChange
import com.sijunyang.bracketpairguides.ui.work.AnalysisUpdate
import com.sijunyang.bracketpairguides.ui.work.DisplayedGuide
import com.sijunyang.bracketpairguides.ui.work.GuideChange
import com.sijunyang.bracketpairguides.ui.work.GuideDemand
import com.sijunyang.bracketpairguides.ui.work.GuideView
import com.sijunyang.bracketpairguides.ui.work.GuideWork
import com.sijunyang.bracketpairguides.ui.work.GuideWorkFactory
import com.sijunyang.bracketpairguides.ui.work.RepairUpdate
import com.sijunyang.bracketpairguides.ui.work.ViewApplication
import org.assertj.core.api.Assertions.assertThat

/** Real SDK markup lifetime, exercised through the UI-owned port without runtime/core. */
class EditorGuideIdeContractTest : BasePlatformTestCase() {
    private lateinit var guide: EditorGuide
    private val demands = mutableListOf<GuideDemand>()
    private val displayedGuides = mutableListOf<DisplayedGuide>()
    private var closes = 0
    private var removeOwnedEventRouting: (() -> Unit)? = null
    private var restoreIndentOptions: (() -> Unit)? = null
    private var onContentDemand: (() -> Unit)? = null
    private var onDocumentEvent: ((DocumentEvent) -> Unit)? = null
    private fun closeOwnedGuide() {
        removeOwnedEventRouting?.invoke()
        removeOwnedEventRouting = null
        if (::guide.isInitialized) guide.close()
        restoreIndentOptions?.invoke()
        restoreIndentOptions = null
        onContentDemand = null
        onDocumentEvent = null
    }
    override fun tearDown() {
        try {
            closeOwnedGuide()
        } finally {
            super.tearDown()
        }
    }
    private fun open(
        preferences: BracketGuidePreferences = BracketGuidePreferences(colorBracketTokens = false),
        text: String = "class C {\n    void f() {}\n}",
        useEventAdapter: Boolean = false,
    ) {
        myFixture.configureByText("Contract.java", text)
        myFixture.editor.caretModel.moveToOffset(10)
        val factory = object : GuideWorkFactory {
            override fun attach(editor: Editor, view: GuideView): GuideWork = object : GuideWork {
                override fun reconcile(demand: GuideDemand) {
                    demands += demand
                    if (demand.change == GuideChange.CONTENT) onContentDemand?.invoke()
                }
                override fun refresh() = Unit
                override fun observeNativeGuide(candidate: DisplayedGuide) { displayedGuides += candidate }
                override fun close() {
                    closes++
                }
            }
        }
        guide = EditorGuide(
            myFixture.editor,
            preferences,
            EditorCapabilities.MAIN,
            EditorActivity.ACTIVE,
            NativeGuideAdvisory(),
            factory,
        )
        guide.start()
        if (useEventAdapter) {
            // Route real SDK events to this fixture's UI port; the global registry has another owner.
            val ownedGuide = guide
            val editor = myFixture.editor
            val document = editor.document
            val documentListener = object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    onDocumentEvent?.invoke(event)
                    ownedGuide.documentChanged(DocumentChange.from(event))
                }
            }
            val caretListener = object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) {
                    ownedGuide.caretMoved()
                }
            }
            document.addDocumentListener(documentListener)
            editor.caretModel.addCaretListener(caretListener)
            removeOwnedEventRouting = {
                document.removeDocumentListener(documentListener)
                editor.caretModel.removeCaretListener(caretListener)
            }
        }
    }

    private fun openIndentation(
        tabs: Boolean = false,
        useEventAdapter: Boolean = true,
        bodySuffix: String = "",
        indexed: Boolean = true,
    ): Pair<BracketGuidePreferences, RangeHighlighter> {
        if (::guide.isInitialized) closeOwnedGuide()
        val body = if (tabs) "\t\t\t" else "            "
        val closing = if (tabs) "\t\t" else "        "
        val preferences = BracketGuidePreferences(colorBracketTokens = false, showActivePairBorder = true)
        open(preferences, "class C {\n    void f() {\n${body}work();$bodySuffix\n${closing}}\n}", useEventAdapter = useEventAdapter)
        val editor = myFixture.editor
        editor.component.setSize(800, 600)
        editor.component.doLayout()
        editor.contentComponent.setSize(800, 600)
        (editor as EditorEx).scrollPane.apply {
            setSize(800, 600)
            doLayout()
            viewport.extentSize = java.awt.Dimension(800, 600)
            viewport.viewSize = java.awt.Dimension(800, 600)
        }
        val oldEditorTabSize = editor.settings.getTabSize(project)
        val oldEditorUseTabs = editor.settings.isUseTabCharacter(project)
        editor.settings.setTabSize(4)
        editor.settings.setUseTabCharacter(tabs)
        val indent = CodeStyle.getIndentOptions(myFixture.file)
        val oldSize = indent.INDENT_SIZE
        val oldTabSize = indent.TAB_SIZE
        val oldUseTabs = indent.USE_TAB_CHARACTER
        restoreIndentOptions = {
            indent.INDENT_SIZE = oldSize; indent.TAB_SIZE = oldTabSize; indent.USE_TAB_CHARACTER = oldUseTabs
            editor.settings.setTabSize(oldEditorTabSize)
            editor.settings.setUseTabCharacter(oldEditorUseTabs)
        }
        indent.INDENT_SIZE = 4; indent.TAB_SIZE = 4; indent.USE_TAB_CHARACTER = tabs
        val initial = currentIndentationGuide()
        editor.caretModel.moveToOffset(editor.document.text.indexOf("work"))
        // The fixture has two nonblank candidate lines. Core tests exercise the actual index.
        val columns = sortedMapOf(2 to 12, initial.pair.closeLine to 8)
        val edits = GuideEdits { adjusted, line, column ->
            if (column == null) columns.remove(line) else columns[line] = column
            val first = columns.minBy { it.value }
            BracketGuide(adjusted, first.value, first.key)
        }
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            available(initial.pair, initial, if (indexed) edits else null))))
        return preferences to editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing }
    }

    private fun openWithoutIndex(tabs: Boolean = false) =
        openIndentation(tabs = tabs, indexed = false)

    private fun currentIndentationGuide(): BracketGuide {
        val text = myFixture.editor.document.text
        val opening = text.indexOf('{', text.indexOf("f()"))
        val closing = text.indexOf('}', opening)
        val closeLine = myFixture.editor.document.getLineNumber(closing)
        return BracketGuide(BracketPair(opening, 1, closing, 1, 1, 1, closeLine), 8, closeLine)
    }

    private fun assertIndentationHidden() {
        assertFalse(myFixture.editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        assertNotNull(demands.last().repair)
        assertTrue(demands.last().repair!!.exact)
    }

    private fun assertPendingGuide() {
        assertEquals(1, myFixture.editor.markupModel.allHighlighters.count { it.customRenderer is BracketGuideDrawing })
        assertNotNull(demands.last().repair)
        assertTrue(demands.last().repair!!.exact)
    }

    fun testFirstCaretEventAfterDaemonRefreshKeepsTheNewTabPosition() {
        openIndentation(tabs = true, useEventAdapter = false)
        myFixture.editor.settings.setTabSize(8)
        assertThat(myFixture.editor.settings.getTabSize(project)).isEqualTo(8)
        val fresh = currentIndentationGuide().copy(guideColumn = 16)
        val result = available(fresh.pair, fresh)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result))

        guide.caretMoved()
        assertThat(guide.isApplied(result)).isTrue()
        assertThat(demands.last().repair).isNull()
        val renderers = myFixture.editor.markupModel.allHighlighters.mapNotNull { it.customRenderer as? BracketGuideDrawing }
        assertThat(renderers.map { it.guide }).containsExactly(fresh)
    }

    fun testTabChangeWhileGuidesAreDisabledCannotRestoreOldPositions() {
        val (preferences, _) = openIndentation(tabs = true)
        val editor = myFixture.editor
        val pair = currentIndentationGuide().pair
        guide.updateOptions(preferences.copy(showActiveGuide = false), false)
        editor.settings.setTabSize(8)
        guide.visibleAreaChanged()
        guide.updateOptions(preferences, false)
        guide.caretMoved()
        assertThat(editor.markupModel.allHighlighters.filter { it.customRenderer is BracketGuideDrawing }).isEmpty()
        assertThat(demands.last().repair?.pair).isEqualTo(pair)

        val fresh = BracketGuide(pair, 16, 3)
        val result = available(pair, fresh)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result))
        assertThat(guide.isApplied(result)).isTrue()
        val renderer = editor.markupModel.allHighlighters.mapNotNull { it.customRenderer as? BracketGuideDrawing }.single()
        assertThat(renderer.guide).isEqualTo(fresh)
    }

    fun testPendingGuideKeepsRendererUntilCurrentRepairAndRejectsOlderRepair() {
        val (_, original) = openWithoutIndex()
        val renderer = original.customRenderer
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertPendingGuide()
        val oldRevision = demands.last().guideRevision
        val oldPair = demands.last().repair!!.pair
        // A later safe whitespace edit must not certify previously provisional geometry.
        WriteCommandAction.runWriteCommandAction(project) {
            editor.document.insertString(editor.document.text.indexOf("work") + 2, " ")
        }
        assertPendingGuide()
        assertSame(original, editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing })
        assertSame(renderer, original.customRenderer)
        assertEquals(ViewApplication.OBSOLETE, guide.applyRepair(RepairUpdate(oldRevision, BracketGuide(oldPair, 12, 2))))
        val fresh = BracketGuide(demands.last().repair!!.pair, 12, 2)
        assertEquals(ViewApplication.APPLIED, guide.applyRepair(RepairUpdate(demands.last().guideRevision, fresh)))
        assertSame(original, editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing })
        assertEquals(fresh, (original.customRenderer as BracketGuideDrawing).guide)
        guide.caretMoved()
        assertNull(demands.last().repair)
    }

    fun testProvisionalPaintDoesNotSupplyNativeConflictEvidence() {
        val insight = com.intellij.codeInsight.CodeInsightSettings.getInstance()
        val before = insight.HIGHLIGHT_BRACES
        insight.HIGHLIGHT_BRACES = true
        try {
            val (preferences, original) = openWithoutIndex()
            val renderer = original.customRenderer as BracketGuideDrawing
            val originalPixels = assertCurrentPairPaint(original, renderer.guide, preferences)
            val observations = displayedGuides.size
            assertTrue(observations > 0)
            myFixture.editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
            myFixture.performEditorAction("EditorTab")
            assertPendingGuide()
            assertTrue(originalPixels.contentEquals(paintGuide(original, renderer)))
            assertEquals(observations, displayedGuides.size)
            val fresh = BracketGuide(demands.last().repair!!.pair, 12, 2)
            assertEquals(ViewApplication.APPLIED, guide.applyRepair(RepairUpdate(demands.last().guideRevision, fresh)))
            assertCurrentPairPaint(original, fresh, preferences)
            assertTrue(displayedGuides.size > observations)
        } finally {
            insight.HIGHLIGHT_BRACES = before
        }
    }

    fun testPendingPaintKeepsWholeDrawingAcrossTabSpacesPasteAndRepeatedEdits() {
        for (kind in listOf("tab", "spaces", "paste")) {
            val (preferences, mark) = openWithoutIndex(tabs = kind == "tab")
            val renderer = mark.customRenderer as BracketGuideDrawing
            val original = assertCurrentPairPaint(mark, renderer.guide, preferences)
            // A small dirty rectangle must not replace the snapshot with a partial guide.
            paintGuide(mark, renderer, Rectangle(400, 0, 100, 600))
            val editor = myFixture.editor
            editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
            if (kind == "tab") myFixture.performEditorAction("EditorTab") else {
                WriteCommandAction.runWriteCommandAction(project) {
                    val offset = currentIndentationGuide().pair.closeOffset
                    editor.document.insertString(offset, if (kind == "paste") "    \n            " else "    ")
                }
            }
            assertPendingGuide()
            assertTrue("$kind must replay the complete old drawing", original.contentEquals(paintGuide(mark, renderer)))
            val oldRevision = demands.last().guideRevision
            val oldPair = demands.last().repair!!.pair
            WriteCommandAction.runWriteCommandAction(project) {
                editor.document.insertString(editor.document.text.indexOf("work") + 2, " ")
            }
            assertPendingGuide()
            assertTrue("Further edits must not move frozen endpoints", original.contentEquals(paintGuide(mark, renderer)))
            assertEquals(ViewApplication.OBSOLETE,
                guide.applyRepair(RepairUpdate(oldRevision, BracketGuide(oldPair, 12, 2))))
            assertTrue(original.contentEquals(paintGuide(mark, renderer)))
            val repaired = BracketGuide(demands.last().repair!!.pair, 12, 2)
            assertEquals(ViewApplication.APPLIED,
                guide.applyRepair(RepairUpdate(demands.last().guideRevision, repaired)))
            val current = assertCurrentPairPaint(mark, repaired, preferences)
            assertFalse("An accepted repair must replace the frozen drawing", original.contentEquals(current))
        }
    }

    fun testPendingDrawingSurvivesDifferentGraphicsOrigins() {
        val (preferences, mark) = openWithoutIndex()
        val renderer = mark.customRenderer as BracketGuideDrawing
        val original = assertCurrentPairPaint(mark, renderer.guide, preferences)
        // Screen and offscreen/partial paints can use different integer graphics origins.
        paintGuide(mark, renderer, translation = java.awt.Point(40, 60))
        myFixture.editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertPendingGuide()
        assertTrue("A graphics origin is not an editor layout change", original.contentEquals(paintGuide(mark, renderer)))
    }

    fun testPendingWithoutPreviousPaintDoesNotInventMixedGeometry() {
        val (_, mark) = openWithoutIndex()
        myFixture.editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertPendingGuide()
        assertTrue(paintGuide(mark, mark.customRenderer as BracketGuideDrawing).all { it == 0 })
    }

    fun testPendingDrawingIsDiscardedOnLayoutChangesAndRepairRestoresIt() {
        for (change in listOf("font", "wrap", "width", "scroll", "fold", "inlay")) {
            val (preferences, mark) = openWithoutIndex()
            val renderer = mark.customRenderer as BracketGuideDrawing
            val original = assertCurrentPairPaint(mark, renderer.guide, preferences)
            val editor = myFixture.editor as EditorEx
            val fontSize = editor.colorsScheme.editorFontSize
            val wraps = editor.settings.isUseSoftWraps
            var fold: com.intellij.openapi.editor.FoldRegion? = null
            var inlay: com.intellij.openapi.editor.Inlay<*>? = null
            try {
                editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
                myFixture.performEditorAction("EditorTab")
                assertPendingGuide()
                assertTrue(original.contentEquals(paintGuide(mark, renderer)))
                when (change) {
                    "font" -> editor.setFontSize(fontSize + 2)
                    "wrap" -> editor.settings.isUseSoftWraps = !wraps
                    "width" -> editor.scrollPane.viewport.extentSize = java.awt.Dimension(700, 600)
                    "scroll" -> editor.scrollPane.viewport.viewPosition = java.awt.Point(0, 20)
                    "fold" -> editor.foldingModel.runBatchFoldingOperation {
                        val start = editor.document.text.indexOf("work")
                        fold = editor.foldingModel.addFoldRegion(start, start + 6, "...")
                        assertNotNull(fold)
                        fold!!.isExpanded = false
                    }
                    "inlay" -> {
                        inlay = editor.inlayModel.addInlineElement(editor.document.text.indexOf("work"),
                            object : com.intellij.openapi.editor.EditorCustomElementRenderer {
                                override fun calcWidthInPixels(inlay: com.intellij.openapi.editor.Inlay<*>) = 10
                            })
                        assertNotNull(inlay)
                    }
                }
                assertTrue("$change must discard a drawing from the old layout", paintGuide(mark, renderer).all { it == 0 })
                val repaired = BracketGuide(demands.last().repair!!.pair, 12, 2)
                assertEquals(ViewApplication.APPLIED,
                    guide.applyRepair(RepairUpdate(demands.last().guideRevision, repaired)))
                assertCurrentPairPaint(mark, repaired, preferences)
            } finally {
                inlay?.dispose()
                fold?.let { editor.foldingModel.runBatchFoldingOperation { editor.foldingModel.removeFoldRegion(it) } }
                editor.setFontSize(fontSize)
                editor.settings.isUseSoftWraps = wraps
                editor.contentComponent.setSize(800, 600)
            }
        }
    }

    fun testRemovingTrackedBracketOrLeavingPairClearsPendingGuide() {
        openWithoutIndex()
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertPendingGuide()
        WriteCommandAction.runWriteCommandAction(project) {
            val close = demands.last().repair!!.pair.closeOffset
            editor.document.deleteString(close, close + 1)
        }
        assertFalse(editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        assertNull(demands.last().repair)
        openWithoutIndex()
        editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertPendingGuide()
        editor.caretModel.moveToOffset(0)
        assertFalse(editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        assertNull(demands.last().repair)
    }

    fun testActualTabAndShiftTabKeepGuideInEveryDocumentCallback() {
        val (preferences, original) = openIndentation()
        val renderer = original.customRenderer
        val events = mutableListOf<Pair<Int, Int>>()
        myFixture.editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val change = DocumentChange.from(event)
                assertTrue(change.horizontalWhitespaceOnly)
                events += myFixture.editor.offsetToLogicalPosition(event.offset).column to (event.newLength - event.oldLength)
            }
        }, testRootDisposable)
        var callbacks = 0
        onContentDemand = {
            callbacks++
            assertSame(renderer, original.customRenderer)
            assertTrue(original.isValid)
            assertCurrentPairPaint(original, currentIndentationGuide(), preferences)
            assertNull(demands.last().repair)
        }
        repeat(3) {
            myFixture.performEditorAction("EditorTab")
            assertTrue(myFixture.editor.document.text.contains("                work"))
            myFixture.performEditorAction("EditorUnindentSelection")
            assertTrue(myFixture.editor.document.text.contains("            work"))
        }
        assertEquals(6, callbacks)
        assertEquals(List(3) { listOf(12 to 4, 12 to -4) }.flatten(), events)
        assertSame(original, myFixture.editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing })
    }

    fun testActualTabIndentationAndInlineWhitespaceKeepMinimumAnchor() {
        val (preferences, original) = openIndentation(tabs = true)
        val renderer = original.customRenderer
        val events = mutableListOf<String>()
        onDocumentEvent = { event ->
            val column = myFixture.editor.offsetToLogicalPosition(event.offset).column
            events += "offset=${event.offset}, column=$column, old=${event.oldFragment.toString().replace("\t", "<tab>")}, new=${event.newFragment.toString().replace("\t", "<tab>")}"
        }
        var callbacks = 0
        onContentDemand = {
            callbacks++
            assertTrue("Document events: $events", original.isValid)
            assertSame(renderer, original.customRenderer)
            assertCurrentPairPaint(original, currentIndentationGuide(), preferences)
            assertNull(demands.last().repair)
        }
        val editor = myFixture.editor
        assertTrue(editor.settings.isUseTabCharacter(project))
        assertTrue(editor.document.text.contains("\t\t\twork"))
        assertEquals(12, editor.offsetToLogicalPosition(editor.document.text.indexOf("work")).column)
        assertEquals(8, editor.offsetToLogicalPosition(currentIndentationGuide().pair.closeOffset).column)
        repeat(2) {
            myFixture.performEditorAction("EditorTab")
            val indented = editor.document.text
            assertTrue("Tab result: ${indented.replace("\t", "<tab>")}; events=$events",
                indented.contains("\t\t\t\twork"))
            assertEquals("Tab result: ${indented.replace("\t", "<tab>")}", 16,
                editor.offsetToLogicalPosition(indented.indexOf("work")).column)
            myFixture.performEditorAction("EditorUnindentSelection")
            val restored = editor.document.text
            assertEquals("Unindent result: ${restored.replace("\t", "<tab>")}", 12,
                editor.offsetToLogicalPosition(restored.indexOf("work")).column)
            assertTrue("Unindent result: ${restored.replace("\t", "<tab>")}; events=$events",
                restored.contains("\t\t\twork"))
            assertTrue(restored.contains("\n\t\t}\n"))
        }
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.text.indexOf("work") + 2, " ")
        }
        assertEquals(5, callbacks)
    }

    fun testSmallBlockTracksClosingIndentInEveryDocumentCallback() {
        for (tabs in listOf(false, true)) {
            val (preferences, mark) = openIndentation(tabs = tabs)
            val editor = myFixture.editor
            editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
            val columns = mutableListOf<Int>()
            onContentDemand = {
                val pair = currentIndentationGuide().pair
                val closeColumn = editor.offsetToLogicalPosition(pair.closeOffset).column
                columns += closeColumn
                val expected = if (closeColumn >= 12) BracketGuide(pair, 12, 2) else BracketGuide(pair, closeColumn, 3)
                assertCurrentPairPaint(mark, expected, preferences)
                assertNull(demands.last().repair)
            }
            repeat(2) { myFixture.performEditorAction("EditorTab") }
            repeat(3) { myFixture.performEditorAction("EditorUnindentSelection") }
            myFixture.performEditorAction("EditorTab")
            onContentDemand = null
            assertEquals(listOf(12, 16, 12, 8, 4, 8), columns)
        }
    }

    fun testSmallBlockPaintsNewBodyMinimumAfterWhitespaceReplacement() {
        val (preferences, mark) = openIndentation()
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.replaceString(document.getLineStartOffset(2), document.text.indexOf("work"), " \t ")
        }
        assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 5, 2), preferences)
        assertNull(demands.last().repair)
        WriteCommandAction.runWriteCommandAction(project) {
            val tab = myFixture.editor.document.text.indexOf('\t')
            myFixture.editor.document.replaceString(tab, tab + 1, " ")
        }
        assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 3, 2), preferences)
        assertNull(demands.last().repair)
    }

    fun testIndexedGuideFollowsClosingTabOnLongLinesAndLargeBlocks() {
        for (suffix in listOf(" //" + "x".repeat(1024), "\n \t".repeat(10_000))) {
            val (preferences, mark) = openIndentation(bodySuffix = suffix)
            val editor = myFixture.editor
            val pair = currentIndentationGuide().pair
            editor.caretModel.moveToOffset(pair.closeOffset)
            myFixture.performEditorAction("EditorTab")
            assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 12, 2), preferences)
            assertNull(demands.last().repair)
            myFixture.performEditorAction("EditorUnindentSelection")
            assertCurrentPairPaint(mark, currentIndentationGuide(), preferences)
            assertNull(demands.last().repair)
        }
    }

    fun testSelectionOutdentAcrossBodyAndMinimumLine() {
        val (preferences, mark) = openIndentation()
        val editor = myFixture.editor
        editor.selectionModel.setSelection(editor.document.getLineStartOffset(2), editor.document.getLineEndOffset(3))
        myFixture.performEditorAction("EditorUnindentSelection")
        assertTrue(editor.document.text.contains("        work"))
        assertTrue(editor.document.text.contains("\n    }"))
        assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 4, 3), preferences)
        assertNull(demands.last().repair)
    }

    fun testEditsToTheRightOfTheGuideCanBecomeTheNextMinimum() {
        val (preferences, mark) = openIndentation()
        val editor = myFixture.editor
        myFixture.performEditorAction("EditorTab")
        editor.caretModel.moveToOffset(currentIndentationGuide().pair.closeOffset)
        myFixture.performEditorAction("EditorTab")
        assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 12, 3), preferences)
        myFixture.performEditorAction("EditorTab")
        assertCurrentPairPaint(mark, BracketGuide(currentIndentationGuide().pair, 16, 2), preferences)
        assertNull(demands.last().repair)
    }

    fun testNewlineLargeFragmentAndLongMappingPrefixRetainPendingGuide() {
        for (replacement in listOf(" \n", " ".repeat(257))) {
            openIndentation()
            WriteCommandAction.runWriteCommandAction(project) {
                val document = myFixture.editor.document
                document.insertString(document.text.indexOf("work"), replacement)
            }
            assertPendingGuide()
        }
        openIndentation()
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.text.indexOf("work"), " ".repeat(4097))
        }
        // Install an accepted result for the long prefix, then verify small events are still bounded.
        val pair = currentIndentationGuide().pair
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            available(pair, BracketGuide(pair, 8, 3)))))
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.text.indexOf("work"), " ")
        }
        assertPendingGuide()
    }

    fun testWhitespaceProofCannotPreserveChangedLayoutOrBracketToken() {
        openIndentation()
        myFixture.editor.settings.setTabSize(8)
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.text.indexOf("work"), " ")
        }
        assertIndentationHidden()
        openIndentation()
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            val opening = currentIndentationGuide().pair.openOffset
            document.deleteString(opening, opening + 1)
        }
        assertFalse(myFixture.editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        assertNull(demands.last().repair)
    }

    private fun warmPairSwitch(preferences: BracketGuidePreferences): List<BracketGuide> {
        val text = "class C {\n    void f() {\n        value();\n    }\n    void g() {\n        value();\n    }\n}"
        open(preferences, text)
        val editor = myFixture.editor
        editor.component.setSize(800, 600)
        editor.component.doLayout()
        editor.contentComponent.setSize(800, 600)
        val geometry = listOf("f()", "g()").map { method ->
            val start = text.indexOf('{', text.indexOf(method))
            val end = text.indexOf('}', start)
            val pair = BracketPair(start, 1, end, 1, 1,
                editor.document.getLineNumber(start), editor.document.getLineNumber(end))
            BracketGuide(pair, 4, pair.closeLine)
        }
        val offsets = geometry.flatMap { listOf(it.pair.openOffset, it.pair.closeOffset) }.sorted()
        val lookup = object : BracketView {
            override fun activePairAt(offset: Int): BracketPair? = geometry.firstOrNull {
                offset > it.pair.openOffset && offset < it.pair.closeOffset + it.pair.closeTokenLength
            }?.pair
            override fun guideFor(pair: BracketPair): BracketGuide = geometry.single { it.pair == pair }
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = object : TokenWindow {
                override val size = offsets.size
                override val isCapped = false
                override val stableFocusStartOffset = 0
                override val stableFocusEndOffset = text.length
                override fun offsetAt(index: Int) = offsets[index]
                override fun lengthAt(index: Int) = 1
                override fun depthAt(index: Int) = 1
            }
        }
        editor.caretModel.moveToOffset(geometry.first().pair.openOffset + 1)
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            AnalysisResult.Available(lookup, demands.last().coverage, BraceMatcherAvailability.AVAILABLE))))
        return geometry
    }

    private fun paintGuide(highlighter: RangeHighlighter, renderer: BracketGuideDrawing,
        clip: Rectangle = Rectangle(0, 0, 800, 600),
        translation: java.awt.Point = java.awt.Point()): IntArray {
        val image = BufferedImage(800, 600, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            graphics.translate(translation.x, translation.y)
            graphics.clip = clip
            renderer.paint(myFixture.editor, highlighter, graphics)
        } finally { graphics.dispose() }
        return (image.raster.dataBuffer as DataBufferInt).data.copyOf()
    }

    private fun assertCurrentPairPaint(highlighter: RangeHighlighter, expected: BracketGuide,
        preferences: BracketGuidePreferences): IntArray {
        val drawing = highlighter.customRenderer as BracketGuideDrawing
        assertEquals(expected, drawing.guide)
        val actual = paintGuide(highlighter, drawing)
        val expectedDrawing = BracketGuideDrawing(expected,
            GuideAppearance(preferences.showVerticalGuide, preferences.showHorizontalGuides,
                preferences.guideLineWidth, preferences.guideOpacityPercent),
            BracketColorPalette.guideLineColor(preferences, expected.pair.depth))
        assertTrue("Actual SDK-coordinate rendering must paint guide pixels", actual.any { it != 0 })
        assertTrue("Current renderer must paint the new geometry, not the old pair",
            actual.contentEquals(paintGuide(highlighter, expectedDrawing)))
        val endpoints = myFixture.editor.markupModel.allHighlighters
            .filter { it.layer == HighlighterLayer.ELEMENT_UNDER_CARET }
            .sortedBy { it.startOffset }
        assertEquals(listOf(expected.pair.openOffset, expected.pair.closeOffset), endpoints.map { it.startOffset })
        assertEquals(listOf(expected.pair.openOffset + 1, expected.pair.closeOffset + 1), endpoints.map { it.endOffset })
        assertTrue(endpoints.all { it.isValid })
        return actual
    }

    fun testWarmPairSwitchImmediatelyReusesGuideRendererAndPaintsCurrentGeometry() {
        val preferences = BracketGuidePreferences(colorBracketTokens = true, showActivePairBorder = true)
        val geometry = warmPairSwitch(preferences)
        val editor = myFixture.editor
        val original = editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing }
        val renderer = original.customRenderer
        val tokens = editor.markupModel.allHighlighters.filter {
            it !== original && it.layer != HighlighterLayer.ELEMENT_UNDER_CARET
        }
        assertTrue("Enabled token presentation must have real SDK resources", tokens.isNotEmpty())
        val firstPixels = assertCurrentPairPaint(original, geometry.first(), preferences)
        for (expected in listOf(geometry.last(), geometry.first())) {
            editor.caretModel.moveToOffset(expected.pair.openOffset + 1)
            // This fixture has no EditorGuideEvents adapter; invoke the actual UI entry once.
            guide.caretMoved()
            val current = editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing }
            assertSame(original, current)
            assertSame(renderer, current.customRenderer)
            assertTrue(original.isValid)
            val pixels = assertCurrentPairPaint(current, expected, preferences)
            if (expected == geometry.last()) assertFalse(firstPixels.contentEquals(pixels))
            assertTrue(tokens.all { token -> token.isValid && editor.markupModel.allHighlighters.any { it === token } })
            assertNull(demands.last().repair)
        }
    }

    fun testFreshNestedPairTransitionKeepsGuideRendererAndFreshEndpointAuthority() {
        val preferences = BracketGuidePreferences(colorBracketTokens = true, showActivePairBorder = true)
        val geometry = warmPairSwitch(preferences)
        val editor = myFixture.editor
        val original = editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing }
        val renderer = original.customRenderer
        var reentered = false
        afterFirstAdded {
            reentered = true
            editor.caretModel.moveToOffset(geometry.first().pair.openOffset + 1)
            guide.caretMoved()
        }
        editor.caretModel.moveToOffset(geometry.last().pair.openOffset + 1)
        guide.caretMoved()
        assertTrue(reentered)
        val current = editor.markupModel.allHighlighters.single { it.customRenderer is BracketGuideDrawing }
        assertSame(original, current)
        assertSame(renderer, current.customRenderer)
        assertCurrentPairPaint(current, geometry.first(), preferences)
        assertNull(demands.last().repair)
    }

    fun testAffectedEditRetainsGuideBeforeSingleCompleteContentDemand() {
        open()
        val document = myFixture.editor.document
        val pair = BracketPair(8, 1, document.textLength - 1, 1, 0, 0, 2)
        val result = AnalysisResult.Available(
            object : BracketView {
                override fun activePairAt(offset: Int) = pair
                override fun guideFor(pair: BracketPair) = BracketGuide(pair, 0)
                override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow =
                    error("tokens disabled")
            },
            demands.last().coverage,
            BraceMatcherAvailability.AVAILABLE,
        )
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result)))
        assertTrue(myFixture.editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        val before = demands.size
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(10, " ") }
        guide.documentChanged(DocumentChange(10, 0, 1))
        assertTrue(myFixture.editor.markupModel.allHighlighters.any { it.customRenderer is BracketGuideDrawing })
        assertEquals(before + 1, demands.size)
        assertEquals(GuideChange.CONTENT, demands.last().change)
        assertNotNull(demands.last().repair)
        assertTrue(demands.last().repair!!.exact)
    }
    fun testCloseRevokesViewAndIsIdempotent() {
        open()
        guide.close()
        guide.close()
        assertEquals(1, closes)
        val result = AnalysisResult.Unavailable(demands.last().coverage, AnalysisLimit.PAIR_CAPACITY)
        assertEquals(ViewApplication.OBSOLETE, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result)))
        val before = demands.size
        guide.caretMoved()
        assertEquals(before, demands.size)
    }
    fun testLimitedFullResultPreservesSuccessfulCurrentRepairGeometry() {
        open()
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        val lookup = object : BracketView {
            override fun activePairAt(offset: Int) = pair
            override fun guideFor(pair: BracketPair): BracketGuide? = null
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow =
                error("tokens disabled")
        }
        val available = AnalysisResult.Available(lookup, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available))
        assertNotNull(demands.last().repair)
        guide.caretMoved()
        assertNotNull(demands.last().repair)
        val repaired = BracketGuide(pair, 2, 1)
        assertEquals(ViewApplication.APPLIED, guide.applyRepair(RepairUpdate(demands.last().guideRevision, repaired)))
        val limited = available.copy(
            coverage = available.coverage.withoutGuidePosition(),
            limit = AnalysisLimit.GUIDE_CAPACITY,
        )
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, limited)))
        val drawings = myFixture.editor.markupModel.allHighlighters.mapNotNull {
            it.customRenderer as? BracketGuideDrawing
        }
        assertEquals(listOf(repaired), drawings.map { it.guide })
    }
    fun testUnchangedCaretCallbackPreservesAllActualMarkupWithoutSdkCallbacks() {
        open(BracketGuidePreferences(showActivePairBorder = true))
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        var guideQueries = 0
        val result = AnalysisResult.Available(object : BracketView {
            override fun activePairAt(offset: Int) = pair
            override fun guideFor(pair: BracketPair): BracketGuide { guideQueries++; return BracketGuide(pair, 0) }
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = object : TokenWindow {
                override val size = 2
                override val isCapped = false
                override val stableFocusStartOffset = 0
                override val stableFocusEndOffset = myFixture.editor.document.textLength
                override fun offsetAt(index: Int) = if (index == 0) pair.openOffset else pair.closeOffset
                override fun lengthAt(index: Int) = 1
                override fun depthAt(index: Int) = pair.depth
            }
        }, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result)))
        val before = myFixture.editor.markupModel.allHighlighters.toList()
        assertEquals(5, before.size)
        fun documentMarkers(): List<RangeMarker> {
            val markers = mutableListOf<RangeMarker>()
            (myFixture.editor.document as DocumentEx).processRangeMarkers { marker ->
                markers += marker
                true
            }
            return markers
        }
        val beforeMarkers = documentMarkers()
        var callbacks = 0
        (myFixture.editor.markupModel as MarkupModelEx).addMarkupModelListener(testRootDisposable, object : MarkupModelListener {
            override fun afterAdded(highlighter: RangeHighlighterEx) { callbacks++ }
            override fun beforeRemoved(highlighter: RangeHighlighterEx) { callbacks++ }
            override fun attributesChanged(highlighter: RangeHighlighterEx, renderersChanged: Boolean, fontStyleOrColorChanged: Boolean) { callbacks++ }
        })
        val previousRevision = demands.last().guideRevision
        assertEquals(1, guideQueries)
        guide.caretMoved()
        assertEquals(1, guideQueries)
        assertEquals(previousRevision + 1, demands.last().guideRevision)
        val after = myFixture.editor.markupModel.allHighlighters.toList()
        assertEquals(before.size, after.size)
        assertTrue(before.all { previous -> previous.isValid && after.any { it === previous } })
        assertEquals(0, callbacks)
        val afterMarkers = documentMarkers()
        assertEquals(beforeMarkers.size, afterMarkers.size)
        assertTrue(beforeMarkers.all { previous -> previous.isValid && afterMarkers.any { it === previous } })
    }

    fun testEndpointStyleThemeAndPairChangesStillReplaceIncompatibleMarkup() {
        var options = BracketGuidePreferences(colorBracketTokens = false, showActivePairBorder = true, showActivePairBackground = true)
        open(options)
        val editor = myFixture.editor
        val pair = BracketPair(8, 1, editor.document.textLength - 1, 1, 0, 0, 2)
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, BracketGuide(pair, 0)))))
        fun endpoints(): List<RangeHighlighter> = editor.markupModel.allHighlighters.filter { it.layer == HighlighterLayer.ELEMENT_UNDER_CARET }
        val original = endpoints()
        val originalColors = original.map { it.getTextAttributes(editor.colorsScheme)?.effectColor }
        options = options.copy(useIndependentComponentColors = true, pairBorderColors = List(6) { 0xFF1122 })
        guide.updateOptions(options, false)
        val recolored = endpoints()
        assertEquals(2, recolored.size)
        assertTrue(original.all { !it.isValid })
        assertTrue(recolored.map { it.getTextAttributes(editor.colorsScheme)?.effectColor } != originalColors)

        val previousBackgrounds = recolored.map { it.getTextAttributes(editor.colorsScheme)?.backgroundColor }
        // The editor delegates its scheme and does not support cloning; clone the actual global scheme.
        val previousEditorBackground = editor.colorsScheme.defaultBackground
        val scheme = EditorColorsManager.getInstance().globalScheme.clone() as EditorColorsScheme
        val text = scheme.getAttributes(HighlighterColors.TEXT).clone()
        text.backgroundColor = if (previousEditorBackground == Color.BLACK) Color.WHITE else Color.BLACK
        scheme.setAttributes(HighlighterColors.TEXT, text)
        (editor as EditorEx).setColorsScheme(scheme)
        guide.updateOptions(options, true)
        val themed = endpoints()
        assertEquals(2, themed.size)
        assertTrue(recolored.all { !it.isValid })
        assertTrue(themed.map { it.getTextAttributes(editor.colorsScheme)?.backgroundColor } != previousBackgrounds)

        val innerOpen = editor.document.text.indexOf('{', pair.openOffset + 1)
        val nextPair = BracketPair(innerOpen, 1, innerOpen + 1, 1, 1, 1, 1)
        editor.caretModel.moveToOffset(innerOpen + 1)
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(nextPair, BracketGuide(nextPair, 0)))))
        val moved = endpoints()
        assertTrue(themed.all { !it.isValid })
        assertEquals(setOf(nextPair.openOffset, nextPair.closeOffset), moved.map { it.startOffset }.toSet())
        assertTrue(moved.all { it.endOffset - it.startOffset == 1 })
    }

    fun testUnchangedAdoptionRejectsDisposedEndpointAndExternalStyleMutation() {
        open(BracketGuidePreferences(colorBracketTokens = false, showActivePairBorder = true))
        val editor = myFixture.editor
        val pair = BracketPair(8, 1, editor.document.textLength - 1, 1, 0, 0, 2)
        var queries = 0
        val view = object : BracketView {
            override fun activePairAt(offset: Int) = pair
            override fun guideFor(pair: BracketPair): BracketGuide { queries++; return BracketGuide(pair, 0) }
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            AnalysisResult.Available(view, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)))
        fun endpoints() = editor.markupModel.allHighlighters.filter { it.layer == HighlighterLayer.ELEMENT_UNDER_CARET }
        val first = endpoints().first()
        first.dispose()
        guide.caretMoved()
        assertEquals(2, queries)
        assertEquals(2, endpoints().size)
        assertTrue(endpoints().all { it.isValid })
        val changed = endpoints().first()
        val expectedColor = changed.getTextAttributes(editor.colorsScheme)!!.effectColor
        val attributes = changed.getTextAttributes(editor.colorsScheme)!!.clone()
        attributes.effectColor = if (expectedColor == Color.RED) Color.BLUE else Color.RED
        (changed as RangeHighlighterEx).setTextAttributes(attributes)
        guide.caretMoved()
        assertEquals(3, queries)
        assertFalse(changed.isValid)
        assertEquals(listOf(expectedColor, expectedColor), endpoints().map { it.getTextAttributes(editor.colorsScheme)!!.effectColor })
        val extraEffectEndpoint = endpoints().first()
        val expectedAttributes = extraEffectEndpoint.getTextAttributes(editor.colorsScheme)!!.clone()
        val extraAttributes = expectedAttributes.clone()
        extraAttributes.setAdditionalEffects(mapOf(EffectType.WAVE_UNDERSCORE to Color.RED))
        (extraEffectEndpoint as RangeHighlighterEx).setTextAttributes(extraAttributes)
        guide.caretMoved()
        assertEquals(4, queries)
        assertFalse(extraEffectEndpoint.isValid)
        for (endpoint in endpoints()) {
            assertEquals(expectedAttributes, endpoint.getTextAttributes(editor.colorsScheme))
        }
    }

    fun testUnchangedAdoptionRejectsDisposedTrackedPairMarker() {
        open(BracketGuidePreferences(colorBracketTokens = false, showActivePairBorder = true))
        val editor = myFixture.editor
        val pair = BracketPair(8, 1, editor.document.textLength - 1, 1, 0, 0, 2)
        var queries = 0
        val view = object : BracketView {
            override fun activePairAt(offset: Int) = pair
            override fun guideFor(pair: BracketPair): BracketGuide { queries++; return BracketGuide(pair, 0) }
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            AnalysisResult.Available(view, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)))
        val tracked = mutableListOf<RangeMarker>()
        (editor.document as DocumentEx).processRangeMarkers { marker ->
            if (marker.startOffset == pair.openOffset && marker.endOffset == pair.closeOffset + pair.closeTokenLength)
                tracked += marker
            true
        }
        assertEquals(1, tracked.size)
        tracked.single().dispose()
        guide.caretMoved()
        assertEquals(2, queries)
        val replacements = mutableListOf<RangeMarker>()
        (editor.document as DocumentEx).processRangeMarkers { marker ->
            if (marker.startOffset == pair.openOffset && marker.endOffset == pair.closeOffset + pair.closeTokenLength)
                replacements += marker
            true
        }
        assertEquals(1, replacements.size)
        assertTrue(replacements.single().isValid)
        assertNotSame(tracked.single(), replacements.single())
    }

    fun testFreshResultDuringUnchangedCaretQueryKeepsNewFrameAuthority() {
        open(BracketGuidePreferences(colorBracketTokens = false, showActivePairBorder = true))
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        var reenter = false
        val fresh = BracketGuide(pair, 3, 1)
        val oldView = object : BracketView {
            override fun activePairAt(offset: Int): BracketPair {
                if (reenter) {
                    reenter = false
                    assertEquals(ViewApplication.APPLIED,
                        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, fresh))))
                }
                return pair
            }
            override fun guideFor(pair: BracketPair) = BracketGuide(pair, 0)
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision,
            AnalysisResult.Available(oldView, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)))
        reenter = true
        guide.caretMoved()
        val drawing = myFixture.editor.markupModel.allHighlighters.mapNotNull { it.customRenderer as? BracketGuideDrawing }.single()
        assertEquals(fresh, drawing.guide)
        assertEquals(3, myFixture.editor.markupModel.allHighlighters.size)
        assertNull(demands.last().repair)
        guide.caretMoved()
        assertEquals(fresh, drawing.guide)
    }

    private fun installTrackedLookup(): GCWatcher {
        val lookup = object : BracketView {
            override fun activePairAt(offset: Int): BracketPair? = null
            override fun guideFor(pair: BracketPair): BracketGuide? = null
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }
        val result = AnalysisResult.Available(lookup, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result)))
        return GCWatcher.tracking(lookup)
    }
    fun testHiddenPresentationReleasesReadOnlyLookup() {
        open()
        val watcher = installTrackedLookup()
        guide.updateSurface(EditorCapabilities.MAIN, EditorActivity.INACTIVE)
        watcher.ensureCollected()
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }
    fun testDisabledPresentationReleasesReadOnlyLookup() {
        open()
        val watcher = installTrackedLookup()
        guide.updateOptions(BracketGuidePreferences(enabled = false), false)
        watcher.ensureCollected()
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }
    private fun available(pair: BracketPair, geometry: BracketGuide?, edits: GuideEdits? = null): AnalysisResult.Available =
        AnalysisResult.Available(object : BracketView {
            override fun activePairAt(offset: Int) = pair
            override fun guideFor(pair: BracketPair) = geometry
            override fun guideEdits(pair: BracketPair) = edits
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)

    private fun afterFirstAdded(action: () -> Unit) {
        var entered = false
        (myFixture.editor.markupModel as MarkupModelEx).addMarkupModelListener(testRootDisposable, object : MarkupModelListener {
            override fun afterAdded(highlighter: RangeHighlighterEx) {
                if (!entered) { entered = true; action() }
            }
        })
    }

    fun testCloseInsideActualRepairMarkupCallbackLeavesNoOrphanHighlighter() {
        open()
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, null)))
        var entered = false
        afterFirstAdded { entered = true; guide.close() }
        assertEquals(ViewApplication.OBSOLETE, guide.applyRepair(RepairUpdate(demands.last().guideRevision, BracketGuide(pair, 2, 1))))
        assertTrue(entered)
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }

    fun testFreshResultInsideRepairMarkupCallbackOwnsItsResourcesAfterOldRollback() {
        open()
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, null)))
        val fresh = BracketGuide(pair, 3, 1)
        var applied: ViewApplication? = null
        afterFirstAdded { applied = guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, fresh))) }
        assertEquals(ViewApplication.OBSOLETE, guide.applyRepair(RepairUpdate(demands.last().guideRevision, BracketGuide(pair, 2, 1))))
        assertEquals(ViewApplication.APPLIED, applied)
        val marks = myFixture.editor.markupModel.allHighlighters.toList()
        assertEquals(1, marks.size)
        assertEquals(fresh, (marks.single().customRenderer as BracketGuideDrawing).guide)
        assertNull(demands.last().repair)
    }

    fun testFailureAfterFreshReentrantApplyPropagatesWithoutClearingFreshMarkup() {
        open()
        val pair = BracketPair(8, 1, myFixture.editor.document.textLength - 1, 1, 0, 0, 2)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, null)))
        val fresh = BracketGuide(pair, 3, 1)
        val expected = IllegalStateException("old SDK effect failed after fresh apply")
        val old = AnalysisResult.Available(object : BracketView {
            override fun activePairAt(offset: Int): BracketPair {
                assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, available(pair, fresh))))
                throw expected
            }
            override fun guideFor(pair: BracketPair): BracketGuide? = null
            override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = error("tokens disabled")
        }, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)
        try {
            guide.applyAnalysis(AnalysisUpdate(demands.last().revision, old))
            fail("render query failure must propagate")
        } catch (actual: IllegalStateException) { assertSame(expected, actual) }
        val marks = myFixture.editor.markupModel.allHighlighters.toList()
        assertEquals(1, marks.size)
        assertEquals(fresh, (marks.single().customRenderer as BracketGuideDrawing).guide)
    }

    private fun tokenResult(offset: Int): AnalysisResult.Available = AnalysisResult.Available(object : BracketView {
        override fun activePairAt(offset: Int): BracketPair? = null
        override fun guideFor(pair: BracketPair): BracketGuide? = null
        override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow = object : TokenWindow {
            override val size = 1
            override val isCapped = false
            override val stableFocusStartOffset = 0
            override val stableFocusEndOffset = myFixture.editor.document.textLength
            override fun offsetAt(index: Int) = offset
            override fun lengthAt(index: Int) = 1
            override fun depthAt(index: Int) = 0
        }
    }, demands.last().coverage, BraceMatcherAvailability.AVAILABLE)

    fun testFreshTokenResultInsideMarkupCallbackSurvivesOldTokenRollback() {
        open(BracketGuidePreferences(colorBracketTokens = true, showActiveGuide = false))
        var applied: ViewApplication? = null
        afterFirstAdded { applied = guide.applyAnalysis(AnalysisUpdate(demands.last().revision, tokenResult(22))) }
        assertEquals(ViewApplication.OBSOLETE, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, tokenResult(8))))
        assertEquals(ViewApplication.APPLIED, applied)
        assertEquals(listOf(22), myFixture.editor.markupModel.allHighlighters.map { it.startOffset })
    }

    fun testCloseInsideBeforeRemovedRevokesOldTokenRenderingAndLeavesNoMarkup() {
        open(BracketGuidePreferences(colorBracketTokens = true, showActiveGuide = false))
        assertEquals(ViewApplication.APPLIED, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, tokenResult(8))))
        val old = myFixture.editor.markupModel.allHighlighters.single()
        var entered = false
        (myFixture.editor.markupModel as MarkupModelEx).addMarkupModelListener(testRootDisposable, object : MarkupModelListener {
            override fun beforeRemoved(highlighter: RangeHighlighterEx) {
                if (!entered && highlighter === old) { entered = true; guide.close() }
            }
        })
        assertEquals(ViewApplication.OBSOLETE, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, tokenResult(22))))
        assertTrue(entered)
        assertFalse(old.isValid)
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }

    fun testReentrantCloseDuringResultQueryLeavesNoMarkup() {
        open()
        val document = myFixture.editor.document
        val pair = BracketPair(8, 1, document.textLength - 1, 1, 0, 0, 2)
        val result = AnalysisResult.Available(
            object : BracketView {
                override fun activePairAt(offset: Int): BracketPair {
                    guide.close()
                    return pair
                }
                override fun guideFor(pair: BracketPair) = BracketGuide(pair, 0)
                override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow =
                    error("tokens disabled")
            },
            demands.last().coverage,
            BraceMatcherAvailability.AVAILABLE,
        )
        assertEquals(ViewApplication.OBSOLETE, guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result)))
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }
    fun testAppliedRefusalIsIdentifiedByInstanceUntilHidden() {
        open()
        val refusal = AnalysisResult.Unavailable(demands.last().coverage, AnalysisLimit.PAIR_CAPACITY)
        guide.applyAnalysis(AnalysisUpdate(demands.last().revision, refusal))
        assertThat(guide.isApplied(refusal)).isTrue()
        assertThat(guide.isApplied(refusal.copy())).isFalse()
        guide.updateSurface(EditorCapabilities.MAIN, EditorActivity.INACTIVE)
        assertThat(guide.isApplied(refusal)).isFalse()
    }

    fun testRenderingFailurePropagatesAndLeavesNoMarkup() {
        open()
        val expected = IllegalStateException("semantic query failed")
        val result = AnalysisResult.Available(
            object : BracketView {
                override fun activePairAt(offset: Int): BracketPair? = throw expected
                override fun guideFor(pair: BracketPair): BracketGuide? = null
                override fun visibleTokens(range: OffsetRange, focus: Int, maximum: Int): TokenWindow =
                    error("tokens disabled")
            },
            demands.last().coverage,
            BraceMatcherAvailability.AVAILABLE,
        )
        try {
            guide.applyAnalysis(AnalysisUpdate(demands.last().revision, result))
            fail("render failure must propagate")
        } catch (actual: IllegalStateException) {
            assertSame(expected, actual)
        }
        assertThat(guide.isApplied(result)).isFalse()
        assertEmpty(myFixture.editor.markupModel.allHighlighters.toList())
    }
}
