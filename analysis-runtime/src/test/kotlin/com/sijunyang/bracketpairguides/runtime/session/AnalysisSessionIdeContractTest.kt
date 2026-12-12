package com.sijunyang.bracketpairguides.runtime.session

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileTypeEvent
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ref.GCWatcher
import com.sijunyang.bracketpairguides.model.AnalysisCoverage
import com.sijunyang.bracketpairguides.model.OffsetRange
import com.sijunyang.bracketpairguides.model.result.AnalysisResult
import com.sijunyang.bracketpairguides.runtime.bootstrap.RuntimeGuideWorkFactory
import com.sijunyang.bracketpairguides.runtime.capture.AnalysisCaptureObserver
import com.sijunyang.bracketpairguides.ui.work.AnalysisUpdate
import com.sijunyang.bracketpairguides.ui.work.GuideChange
import com.sijunyang.bracketpairguides.ui.work.GuideDemand
import com.sijunyang.bracketpairguides.ui.work.GuideView
import com.sijunyang.bracketpairguides.ui.work.GuideWork
import com.sijunyang.bracketpairguides.ui.work.NativeConflictEvidence
import com.sijunyang.bracketpairguides.ui.work.NativeInterest
import com.sijunyang.bracketpairguides.ui.work.RepairUpdate
import com.sijunyang.bracketpairguides.ui.work.ViewApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.assertj.core.api.Assertions.assertThat
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext

/** Tests the production dispatcher and bounded SDK reads through complete desired-state requests. */
class AnalysisSessionIdeContractTest : BasePlatformTestCase() {
    private lateinit var factory: RuntimeGuideWorkFactory
    private lateinit var work: GuideWork
    private lateinit var parentJob: Job
    private var permanentJobs: Set<Job> = emptySet()
    private val entered = AtomicInteger()
    private val violation = AtomicReference<String?>()
    private var publications = 0
    private var displayed = WeakReference<AnalysisResult>(null)
    private var onApply: ((AnalysisUpdate) -> Unit)? = null
    private var viewResponse = ViewApplication.APPLIED
    private val observer = object : AnalysisCaptureObserver() {
        override fun requested(phase: Int): Long {
            val app = ApplicationManager.getApplication()
            if (app.isDispatchThread ||
                app.isReadAccessAllowed
            ) {
                violation.set("capture requested under EDT/read access")
            }
            return 0
        }
        override fun entered(requestId: Long, phase: Int): Long {
            val app = ApplicationManager.getApplication()
            if (app.isDispatchThread ||
                !app.isReadAccessAllowed
            ) {
                violation.set("capture body outside background read access")
            }
            entered.incrementAndGet()
            return 0
        }
        override fun exited(attemptId: Long, completed: Boolean, failure: Throwable?) = Unit
    }
    private val initial = GuideDemand(
        0,
        AnalysisCoverage(true, true, true),
        emptySet(),
        true,
        0,
        null,
        GuideChange.CONFIGURATION,
        NativeInterest(0, false),
    )
    private fun open(context: CoroutineContext = Dispatchers.Default, text: String = "class C {\n  void f() { }\n}") {
        myFixture.configureByText("RuntimeContract.java", text)
        parentJob = SupervisorJob()
        factory = RuntimeGuideWorkFactory(CoroutineScope(parentJob + context + observer))
        work = factory.attach(
            myFixture.editor,
            object : GuideView {
                override fun isApplied(result: AnalysisResult): Boolean = displayed.get() === result

                override fun applyAnalysis(update: AnalysisUpdate): ViewApplication {
                    assertTrue(ApplicationManager.getApplication().isDispatchThread)
                    publications++
                    onApply?.invoke(update)
                    if (viewResponse == ViewApplication.APPLIED) displayed = WeakReference(update.result)
                    return viewResponse
                }
                override fun applyRepair(update: RepairUpdate): ViewApplication = ViewApplication.APPLIED
                override fun reportNativeConflict(evidence: NativeConflictEvidence) = Unit
            },
        )
        permanentJobs = descendants(parentJob)
    }
    private fun descendants(parent: Job): Set<Job> = parent.children.flatMap { listOf(it) + descendants(it) }.toSet()
    private fun settle() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        await { descendants(parentJob).all { it in permanentJobs } }
    }
    override fun tearDown() {
        try {
            if (::work.isInitialized) work.close()
            if (::factory.isInitialized) Disposer.dispose(factory)
        } finally {
            super.tearDown()
        }
    }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            LockSupport.parkNanos(1_000_000)
        }
        assertTrue("production worker did not settle", condition())
        assertNull(violation.get())
    }

    fun testEmptyDocumentPublishesAnEmptyViewAndAcceptsTheFirstEdit() {
        open(text = "")
        work.reconcile(initial)
        settle()

        assertThat(publications).isOne()
        val empty = (displayed.get() as AnalysisResult.Available).view
        assertThat(empty.activePairAt(0)).isNull()
        assertThat(empty.visibleTokens(OffsetRange(0, 0), 0, 10).size).isZero()

        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(0, "class C {}")
        }
        work.reconcile(initial.copy(revision = 1, guideRevision = 1, change = GuideChange.CONTENT))
        settle()

        assertThat(publications).isEqualTo(2)
        val edited = (displayed.get() as AnalysisResult.Available).view
        assertThat(edited.activePairAt(9)?.openOffset).isEqualTo(8)
    }

    fun testReadsAreBackgroundAndPublicationIsEdtAndDuplicateDemandIsInert() {
        // The session must select a background dispatcher even when its caller supplies EDT.
        open(Dispatchers.EDT)
        work.reconcile(initial)
        await { publications == 1 }
        val count = entered.get()
        work.reconcile(initial)
        work.reconcile(initial.copy(change = GuideChange.PRESENTATION))
        work.refresh()
        settle()
        assertEquals(count, entered.get())
        assertEquals(1, publications)
    }

    private fun discardAppliedResult(): AnalysisResult {
        open()
        work.reconcile(initial)
        await { publications == 1 }
        settle()
        val result = checkNotNull(displayed.get())
        displayed.clear()
        return result
    }

    fun testDiscardedViewReceivesTheAcceptedResultWithoutAnotherCapture() {
        val original = discardAppliedResult()
        val captures = entered.get()
        var received: AnalysisUpdate? = null
        onApply = { received = it }
        val next = initial.copy(revision = 1, change = GuideChange.PRESENTATION)
        work.reconcile(next)
        work.refresh()
        settle()
        assertThat(received?.result).isSameAs(original)
        assertThat(received?.demandRevision).isEqualTo(1L)
        work.reconcile(next)
        work.refresh()
        settle()
        assertThat(publications).isEqualTo(2)
        assertThat(entered.get()).isEqualTo(captures)
    }

    fun testRefreshRetriesRejectedReapplicationWithoutRecapturing() {
        val original = discardAppliedResult()
        val captures = entered.get()
        viewResponse = ViewApplication.OBSOLETE
        work.refresh()
        settle()
        assertThat(publications).isEqualTo(2)
        assertThat(displayed.get()).isNull()

        viewResponse = ViewApplication.APPLIED
        work.refresh()
        settle()
        assertThat(displayed.get()).isSameAs(original)
        assertThat(entered.get()).isEqualTo(captures)
    }

    fun testReapplyingColorsDoesNotCertifyGuidePositionsForANewTabSize() {
        val original = discardAppliedResult()
        val captures = entered.get()
        val settings = myFixture.editor.settings
        val tabSize = settings.getTabSize(project)
        try {
            settings.setTabSize(if (tabSize == 2) 4 else 2)
            work.reconcile(initial.copy(revision = 1, coverage = AnalysisCoverage(true, false, false)))
            settle()
            assertThat(displayed.get()).isSameAs(original)
            assertThat(entered.get()).isEqualTo(captures)

            work.reconcile(initial.copy(revision = 2))
            settle()
            assertThat(displayed.get()).isNotNull().isNotSameAs(original)
            assertThat(entered.get()).isGreaterThan(captures)
        } finally {
            settings.setTabSize(tabSize)
        }
    }

    fun testEnvironmentChangeDuringReapplicationRequiresFreshAnalysis() {
        val original = discardAppliedResult()
        val captures = entered.get()
        onApply = {
            onApply = null
            invalidateFileTypeEnvironment()
        }
        work.refresh()
        await { publications == 3 }
        settle()
        assertThat(displayed.get()).isNotNull().isNotSameAs(original)
        assertThat(entered.get()).isGreaterThan(captures)
    }

    fun testReentrantEditCannotAcceptOldResult() {
        open()
        var latest: AnalysisUpdate? = null
        onApply = { update ->
            latest = update
            if (update.demandRevision == 0L) {
                WriteCommandAction.runWriteCommandAction(project) {
                    myFixture.editor.document.insertString(0, "/*new*/")
                }
                work.reconcile(initial.copy(revision = 1, guideRevision = 1, change = GuideChange.CONTENT))
            }
        }
        work.reconcile(initial)
        await { publications == 2 }
        settle()
        val lookup = (checkNotNull(latest).result as AnalysisResult.Available).view
        assertEquals(15, checkNotNull(lookup.activePairAt(17)).openOffset)
        val count = entered.get()
        work.refresh()
        settle()
        assertEquals(count, entered.get())
        assertEquals(2, publications)
    }
    fun testCloseDuringPublicationPreventsAnyLaterWork() {
        open()
        onApply = { work.close() }
        work.reconcile(initial)
        await { publications == 1 }
        val count = entered.get()
        work.close()
        work.refresh()
        work.reconcile(initial.copy(guideRevision = 1, change = GuideChange.CONTENT))
        settle()
        assertEquals(count, entered.get())
        assertEquals(1, publications)
    }
    fun testRicherAcceptedResultSurvivesCoverageReduction() {
        open()
        work.reconcile(initial)
        await { publications == 1 }
        settle()
        val count = entered.get()
        work.reconcile(initial.copy(revision = 1, coverage = AnalysisCoverage(true, false, false)))
        work.refresh()
        settle()
        assertEquals(count, entered.get())
        assertEquals(1, publications)
    }
    fun testSharedDocumentEditorsKeepIndependentPublicationAndCloseLifetimes() {
        open()
        work.close()
        val editors = EditorFactory.getInstance()
        val document = myFixture.editor.document
        val editorA = editors.createEditor(document, project, JavaFileType.INSTANCE, false)
        val editorB = editors.createEditor(document, project, JavaFileType.INSTANCE, false)
        var publishedA = 0
        var publishedB = 0
        var latestA: AnalysisUpdate? = null
        var latestB: AnalysisUpdate? = null
        fun view(receive: (AnalysisUpdate) -> Unit): GuideView = object : GuideView {
            private var displayed: AnalysisResult? = null
            override fun isApplied(result: AnalysisResult): Boolean = displayed === result

            override fun applyAnalysis(update: AnalysisUpdate): ViewApplication {
                assertTrue(ApplicationManager.getApplication().isDispatchThread)
                receive(update)
                displayed = update.result
                return ViewApplication.APPLIED
            }
            override fun applyRepair(update: RepairUpdate) = ViewApplication.APPLIED
            override fun reportNativeConflict(evidence: NativeConflictEvidence) = Unit
        }
        val workA = factory.attach(
            editorA,
            view {
                publishedA++
                latestA = it
            },
        )
        val workB = factory.attach(
            editorB,
            view {
                publishedB++
                latestB = it
            },
        )
        try {
            permanentJobs = descendants(parentJob)
            workA.reconcile(initial)
            workB.reconcile(initial)
            await { publishedA == 1 && publishedB == 1 }
            settle()
            for (update in listOf(checkNotNull(latestA), checkNotNull(latestB))) {
                val lookup = (update.result as AnalysisResult.Available).view
                assertEquals(8, checkNotNull(lookup.activePairAt(10)).openOffset)
            }
            workA.close()
            editors.releaseEditor(editorA)
            assertTrue(editorA.isDisposed)
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "/*new*/") }
            workB.reconcile(initial.copy(revision = 1, guideRevision = 1, change = GuideChange.CONTENT))
            workA.refresh()
            await { publishedB == 2 }
            settle()
            assertEquals(1, publishedA)
            assertEquals(1L, checkNotNull(latestB).demandRevision)
            val lookup = (checkNotNull(latestB).result as AnalysisResult.Available).view
            assertEquals(15, checkNotNull(lookup.activePairAt(17)).openOffset)
        } finally {
            workA.close()
            workB.close()
            if (!editorA.isDisposed) editors.releaseEditor(editorA)
            editors.releaseEditor(editorB)
            Disposer.dispose(factory)
            await { parentJob.children.none() }
        }
        assertTrue(editorB.isDisposed)
        assertEquals(1, publishedA)
        assertEquals(2, publishedB)
    }
    fun testDocumentGenerationSurvivesStampResetAndListenerReacquisition() {
        open()
        val document = myFixture.editor.document
        val calculation = DocumentCalculation(document)
        calculation.acquire()
        try {
            val stamp = document.modificationStamp
            val before = calculation.contentRevision
            WriteCommandAction.runWriteCommandAction(project) {
                document.replaceString(10, 11, "\t")
                (document as com.intellij.openapi.editor.ex.DocumentEx).setModificationStamp(stamp)
            }
            assertTrue(calculation.contentRevision > before)
            val after = calculation.contentRevision
            calculation.release()
            calculation.acquire()
            assertTrue(calculation.contentRevision > after)
        } finally {
            calculation.release()
        }
    }
    private fun captureAcceptedPayload(): GCWatcher {
        var watcher: GCWatcher? = null
        onApply = { update -> watcher = GCWatcher.tracking((update.result as AnalysisResult.Available).view) }
        work.reconcile(initial)
        await { publications == 1 }
        settle()
        onApply = null
        return checkNotNull(watcher)
    }
    fun testHidingReleasesAcceptedPayloadAndReturnCapturesAgain() {
        open()
        val watcher = captureAcceptedPayload()
        val count = entered.get()
        work.reconcile(initial.copy(visible = false))
        work.refresh()
        settle()
        watcher.ensureCollected()
        assertEquals(count, entered.get())
        work.reconcile(initial.copy(revision = 1))
        await { publications == 2 }
        settle()
        assertTrue(entered.get() > count)
    }
    private fun hideAccepted(): Int {
        open()
        work.reconcile(initial)
        await { publications == 1 }
        settle()
        val count = entered.get()
        work.reconcile(initial.copy(visible = false))
        work.refresh()
        settle()
        assertEquals(count, entered.get())
        return count
    }
    fun testHiddenContentWithResetStampCannotResumeOldCoordinates() {
        val count = hideAccepted()
        val document = myFixture.editor.document as com.intellij.openapi.editor.ex.DocumentEx
        val stamp = document.modificationStamp
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(0, "/*new*/")
            document.setModificationStamp(stamp)
        }
        work.reconcile(initial.copy(visible = false, guideRevision = 1, change = GuideChange.CONTENT))
        var latest: AnalysisUpdate? = null
        onApply = { latest = it }
        work.reconcile(initial.copy(revision = 1, guideRevision = 1))
        assertEquals(1, publications)
        await { publications == 2 }
        settle()
        assertTrue(entered.get() > count)
        val lookup = (checkNotNull(latest).result as AnalysisResult.Available).view
        assertEquals(15, checkNotNull(lookup.activePairAt(17)).openOffset)
    }
    private fun invalidateFileTypeEnvironment() {
        WriteCommandAction.runWriteCommandAction(project) {
            val event = FileTypeEvent(FileTypeManager.getInstance(), null, null)
            val listener = ApplicationManager.getApplication().messageBus.syncPublisher(FileTypeManager.TOPIC)
            listener.beforeFileTypesChanged(event)
            listener.fileTypesChanged(event)
        }
    }
    fun testReturnEnvironmentChangedDuringApplyCannotAcceptOldResult() {
        val count = hideAccepted()
        onApply = {
            onApply = null
            invalidateFileTypeEnvironment()
        }
        work.reconcile(initial.copy(revision = 1))
        assertEquals(1, publications)
        await { publications == 3 }
        settle()
        assertTrue(entered.get() > count)
    }
    fun testRejectedReturnResultRemainsRetryable() {
        val count = hideAccepted()
        viewResponse = ViewApplication.OBSOLETE
        work.reconcile(initial.copy(revision = 1))
        await { publications == 2 }
        settle()
        assertTrue(entered.get() > count)
        val rejectedCount = entered.get()
        viewResponse = ViewApplication.APPLIED
        work.refresh()
        await { publications == 3 }
        settle()
        assertTrue(entered.get() > rejectedCount)
    }
    fun testFailedReturnPublicationRemainsRetryable() {
        hideAccepted()
        onApply = {
            onApply = null
            throw IllegalStateException("intentional publication failure")
        }
        work.reconcile(initial.copy(revision = 1))
        await { publications == 2 }
        settle()
        val failedCount = entered.get()
        work.refresh()
        await { publications == 3 }
        settle()
        assertTrue(entered.get() > failedCount)
    }
    fun testReturnReentrantHideThenVisibleCannotAcceptOldPublication() {
        val count = hideAccepted()
        onApply = {
            onApply = null
            work.reconcile(initial.copy(revision = 2, visible = false))
            work.reconcile(initial.copy(revision = 3))
        }
        work.reconcile(initial.copy(revision = 1))
        assertEquals(1, publications)
        await { publications == 3 }
        settle()
        assertTrue(entered.get() > count)
        val settledCount = entered.get()
        work.refresh()
        settle()
        assertEquals(settledCount, entered.get())
    }
    fun testReturnReentrantHideStopsWorkUntilVisible() {
        hideAccepted()
        onApply = {
            onApply = null
            work.reconcile(initial.copy(revision = 2, visible = false))
        }
        work.reconcile(initial.copy(revision = 1))
        await { publications == 2 }
        settle()
        assertEquals(2, publications)
        val hiddenCount = entered.get()
        work.refresh()
        settle()
        assertEquals(hiddenCount, entered.get())
        work.reconcile(initial.copy(revision = 3))
        await { publications == 3 }
        settle()
        assertTrue(entered.get() > hiddenCount)
    }
    fun testNoFacetDemandReleasesAcceptedPayloadAndWakeUpDoesNotRecapture() {
        open()
        val watcher = captureAcceptedPayload()
        val count = entered.get()
        work.reconcile(initial.copy(visible = false))
        work.reconcile(initial.copy(visible = false, coverage = AnalysisCoverage(false, false, false)))
        work.refresh()
        settle()
        watcher.ensureCollected()
        assertEquals(count, entered.get())
    }
    private class PayloadView(private val payload: ByteArray) : GuideView {
        override fun isApplied(result: AnalysisResult): Boolean = false

        override fun applyAnalysis(update: AnalysisUpdate): ViewApplication {
            payload[0] = 1
            return ViewApplication.APPLIED
        }
        override fun applyRepair(update: RepairUpdate) = ViewApplication.APPLIED
        override fun reportNativeConflict(evidence: NativeConflictEvidence) = Unit
    }
    private fun closeDetachedEditor(): GCWatcher {
        val editors = EditorFactory.getInstance()
        val editor = editors.createEditor(editors.createDocument("{}"), project)
        val payload = ByteArray(1024 * 1024)
        val view = PayloadView(payload)
        work = factory.attach(editor, view)
        val watcher = GCWatcher.tracking(editor, payload, view)
        work.close()
        editors.releaseEditor(editor)
        return watcher
    }
    fun testRetainedClosedWorkDoesNotRetainEditorViewOrPayload() {
        open()
        work.close()
        val watcher = closeDetachedEditor()
        settle()
        watcher.ensureCollected()
        work.close()
        work.refresh()
    }
    fun testImmediateCloseCancelsPendingPublication() {
        open()
        work.reconcile(initial)
        work.close()
        settle()
        assertEquals(0, publications)
    }
}
