package com.sijunyang.bracketpairguides.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.sijunyang.bracketpairguides.runtime.bootstrap.RuntimeGuideWorkFactory;
import com.sijunyang.bracketpairguides.ui.editor.EditorGuide;
import com.sijunyang.bracketpairguides.ui.editor.highlighting.NativeGuideAdvisory;
import com.sijunyang.bracketpairguides.ui.policy.EditorActivity;
import com.sijunyang.bracketpairguides.ui.policy.EditorCapabilities;
import com.sijunyang.bracketpairguides.ui.preferences.BracketGuidePreferences;
import com.sijunyang.bracketpairguides.ui.presentation.BracketGuideDrawing;
import com.sijunyang.bracketpairguides.ui.presentation.DocumentChange;
import java.util.Arrays;
import java.util.List;
import kotlinx.coroutines.CoroutineScopeKt;
import kotlinx.coroutines.Dispatchers;

/** Real UI and runtime with explicit headless activity and actual editor markup. */
public class EditorLayoutIdeContractTest extends BasePlatformTestCase {
    public void testColorsSurviveTabSizeChangeWhenFocusChangesBeforeViewport() {
        checkTabSizeChange(EditorCapabilities.Companion.getCOLORS_ONLY(), false);
    }

    public void testColorsSurviveTabSizeChangeWhenViewportChangesBeforeFocus() {
        checkTabSizeChange(EditorCapabilities.Companion.getCOLORS_ONLY(), true);
    }

    public void testTabSizeChangeKeepsTokenMarkupWhileGuidePositionsAreRecalculated() {
        checkTabSizeChange(EditorCapabilities.Companion.getMAIN(), false);
    }

    public void testLargeBlockTracksRepeatedEditsBeforeBackgroundPublication() {
        myFixture.configureByText(
                "Large.java",
                "class Large {\n    void run() {\n"
                        + "            // body\n".repeat(10_000)
                        + "        <caret>}\n}");
        Editor editor = myFixture.getEditor();
        var document = editor.getDocument();
        var factory =
                new RuntimeGuideWorkFactory(
                        CoroutineScopeKt.CoroutineScope(Dispatchers.getDefault()));
        try (var guide =
                new EditorGuide(
                        editor,
                        new BracketGuidePreferences(),
                        EditorCapabilities.Companion.getMAIN(),
                        EditorActivity.Companion.getACTIVE(),
                        new NativeGuideAdvisory(),
                        factory)) {
            guide.start();
            PlatformTestUtil.waitWithEventsDispatching(
                    "Initial indexed guide", () -> guideColumns(editor).equals(List.of(8)), 15);
            document.addDocumentListener(
                    new DocumentListener() {
                        @Override
                        public void documentChanged(DocumentEvent event) {
                            guide.documentChanged(DocumentChange.Companion.from(event));
                        }
                    },
                    factory);
            WriteCommandAction.runWriteCommandAction(
                    getProject(),
                    () -> {
                        int close = document.getLineStartOffset(document.getLineCount() - 2);
                        document.insertString(close, "        ");
                        assertThat(guideColumns(editor)).containsExactly(12);
                        int middle = document.getLineStartOffset(5000);
                        document.deleteString(middle, middle + 8);
                        assertThat(guideColumns(editor)).containsExactly(4);
                        document.insertString(middle, "        ");
                        assertThat(guideColumns(editor)).containsExactly(12);
                        document.deleteString(close, close + 8);
                        assertThat(guideColumns(editor)).containsExactly(8);
                    });
        } finally {
            Disposer.dispose(factory);
        }
    }

    private void checkTabSizeChange(EditorCapabilities capabilities, boolean viewportFirst) {
        myFixture.configureByText(
                "Example.java", "class Example {\n\tvoid run() {\n\t\t<caret>int i = 0;\n\t}\n}");
        Editor editor = myFixture.getEditor();
        int original = editor.getSettings().getTabSize(getProject());
        int next = original == 2 ? 4 : 2;
        var factory =
                new RuntimeGuideWorkFactory(
                        CoroutineScopeKt.CoroutineScope(Dispatchers.getDefault()));
        try (var guide =
                new EditorGuide(
                        editor,
                        new BracketGuidePreferences(),
                        capabilities,
                        EditorActivity.Companion.getACTIVE(),
                        new NativeGuideAdvisory(),
                        factory)) {
            guide.start();
            PlatformTestUtil.waitWithEventsDispatching(
                    "Initial bracket colors", () -> !tokens(editor).isEmpty(), 15);
            var before = tokens(editor);
            assertThat(before).hasSize(6);
            if (capabilities.getVerticalGuide())
                assertThat(guideColumns(editor)).containsExactly(original);
            editor.getSettings().setTabSize(next);
            assertThat(editor.getSettings().getTabSize(getProject())).isEqualTo(next);
            if (viewportFirst) guide.visibleAreaChanged();
            guide.updateSurface(capabilities, new EditorActivity(true, false));
            if (!viewportFirst) guide.visibleAreaChanged();
            assertThat(tokens(editor)).containsExactlyInAnyOrderElementsOf(before);

            guide.updateSurface(capabilities, EditorActivity.Companion.getACTIVE());
            if (capabilities.getVerticalGuide()) {
                assertThat(guideColumns(editor)).isEmpty();
                PlatformTestUtil.waitWithEventsDispatching(
                        "Guide at the new tab width", () -> !guideColumns(editor).isEmpty(), 15);
                assertThat(guideColumns(editor)).containsExactly(next);
            }
            assertThat(tokens(editor)).containsExactlyInAnyOrderElementsOf(before);
        } finally {
            Disposer.dispose(factory);
            editor.getSettings().setTabSize(original);
        }
    }

    private static List<Integer> guideColumns(Editor editor) {
        return Arrays.stream(editor.getMarkupModel().getAllHighlighters())
                .filter(RangeHighlighter::isValid)
                .map(RangeHighlighter::getCustomRenderer)
                .filter(BracketGuideDrawing.class::isInstance)
                .map(renderer -> ((BracketGuideDrawing) renderer).getGuide().getGuideColumn())
                .toList();
    }

    private static List<RangeHighlighter> tokens(Editor editor) {
        return Arrays.stream(editor.getMarkupModel().getAllHighlighters())
                .filter(RangeHighlighter::isValid)
                .filter(
                        mark ->
                                mark.getTextAttributesKey() != null
                                        && mark.getTextAttributesKey()
                                                .getExternalName()
                                                .startsWith("BRACKET_PAIR_GUIDES_BRACKET_DEPTH_"))
                .toList();
    }
}
