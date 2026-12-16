package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.session.SessionChangeScope
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffTool
import com.intellij.diff.tools.simple.SimpleDiffTool
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.diff.util.DiffGutterRenderer
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorModificationUtil
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.TestActionEvent
import com.intellij.util.ui.UIUtil

class SessionDiffFileTest : BasePlatformTestCase() {
    fun testUnifiedWorkingFileTypingSurvivesRediffAndRecordedRefresh() {
        val source = myFixture.addFileToProject("UnifiedWorking.kt", "new\nkeep\nmanual\n").virtualFile
        lateinit var file: SessionDiffFile
        lateinit var processor: DiffRequestProcessor
        onEdt {
            file = SessionDiffFile(
                Any(), SessionListItem("session", "Review", project.basePath!!),
                SessionDiffContext("session", SessionChangeScope.LATEST_TURN), "UnifiedWorking.kt",
                compareWithCurrent = true,
            )
            file.putUserData(DiffUserDataKeysEx.FORCE_DIFF_TOOL, UnifiedDiffTool.INSTANCE)
            file.update(project, SessionChangeDiff("old\nkeep\n", "new\nkeep\n"), source)
            file.putUserData(
                FileEditorProvider.KEY,
                FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.single { it.editorTypeId == "DiffEditor" },
            )
            processor = (FileEditorManager.getInstance(project).openFile(file, false).single()
                    as DiffEditorViewerFileEditor).editorViewer as DiffRequestProcessor
            processor.updateRequest()
        }
        awaitCondition { processor.activeViewer is DiffViewerBase }
        onEdt {
            val viewer = processor.activeViewer as DiffViewerBase
            viewer.rediff(true)
            val editor = (viewer as EditorDiffViewer).editors.single()
            editor.caretModel.moveToOffset(editor.document.text.indexOf("new"))
            WriteCommandAction.runWriteCommandAction(project) {
                EditorModificationUtil.insertStringAtCaret(editor, "typed ")
            }
            val caret = editor.caretModel.logicalPosition
            UIUtil.dispatchAllInvocationEvents()
            viewer.rediff(true)
            UIUtil.dispatchAllInvocationEvents()
            val working = checkNotNull(FileDocumentManager.getInstance().getDocument(source))
            assertEquals("typed new\nkeep\nmanual\n", working.text)
            assertEquals(caret, editor.caretModel.logicalPosition)
            file.update(project, SessionChangeDiff("earlier\nkeep\n", "recorded after must be ignored\n"), source)
            viewer.rediff(true)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals("typed new\nkeep\nmanual\n", working.text)
            FileEditorManager.getInstance(project).closeFile(file)
        }
    }

    fun testWorkingFileComparisonAppliesOnlyTheChosenHunkAndCanUndo() {
        val unchanged = "keep 1\nkeep 2\nkeep 3\nkeep 4\n"
        val before = "old\n${unchanged}original tail\n"
        val recordedAfter = "new\n${unchanged}original tail\n"
        val workingText = "new\n${unchanged}manual edit\n"
        val source = myFixture.addFileToProject("Working.kt", workingText).virtualFile
        lateinit var file: SessionDiffFile
        lateinit var processor: DiffRequestProcessor
        onEdt {
            file = SessionDiffFile(
                Any(), SessionListItem("session", "Review", project.basePath!!),
                SessionDiffContext("session", SessionChangeScope.WHOLE_SESSION), "Working.kt",
                compareWithCurrent = true,
            )
            file.putUserData(DiffUserDataKeysEx.FORCE_DIFF_TOOL, SimpleDiffTool.INSTANCE)
            file.update(project, SessionChangeDiff(before, recordedAfter), source)
            file.putUserData(
                FileEditorProvider.KEY,
                FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList.single { it.editorTypeId == "DiffEditor" },
            )
            processor = (FileEditorManager.getInstance(project).openFile(file, false).single()
                    as DiffEditorViewerFileEditor).editorViewer as DiffRequestProcessor
            processor.updateRequest()
        }
        awaitCondition { processor.activeViewer is DiffViewerBase }
        onEdt {
            val viewer = processor.activeViewer as DiffViewerBase
            viewer.rediff(true)
            val (left, right) = (viewer as EditorDiffViewer).editors
            val working = checkNotNull(FileDocumentManager.getInstance().getDocument(source))
            assertTrue(left.isViewer)
            assertFalse(right.isViewer)
            assertFalse(left.document.isWritable)
            val arrow = left.markupModel.allHighlighters.sortedBy { it.startOffset }
                .mapNotNull { it.gutterIconRenderer as? DiffGutterRenderer }
                .first { it.icon == AllIcons.Diff.ArrowRight }
            val apply = checkNotNull(arrow.clickAction)
            apply.actionPerformed(TestActionEvent.createTestEvent(apply, DataContext.EMPTY_CONTEXT))
            UIUtil.dispatchAllInvocationEvents()
            assertEquals("old\n${unchanged}manual edit\n", working.text)

            val sourceEditor = FileEditorManager.getInstance(project).openFile(source, false).single()
            UndoManager.getInstance(project).undo(sourceEditor)
            assertEquals(workingText, working.text)

            file.update(project, SessionChangeDiff(before.replace("old", "earlier"), "must not replace working text\n"), source)
            assertEquals("earlier\n${unchanged}original tail\n", left.document.text)
            assertEquals(workingText, working.text)
            file.update(project, SessionChangeDiff(before, recordedAfter), null)
            assertTrue(file.request is MessageDiffRequest)
            assertEquals(workingText, working.text)
            FileEditorManager.getInstance(project).closeFile(file)
            assertTrue(working.isWritable)
        }
    }

    fun testRefreshingRecordedSnapshotsKeepsThemReadOnlyAndPreservesSource() {
        val source = myFixture.addFileToProject("Example.kt", "current\n").virtualFile
        onEdt {
            val file = SessionDiffFile(
                Any(), SessionListItem("session", "Review", project.basePath!!),
                SessionDiffContext("session", SessionChangeScope.LATEST_TURN), "Example.kt"
            )
            file.update(project, SessionChangeDiff("old\n", "new\n"), source)
            fun contents() = (file.request as ContentDiffRequest).contents.map { it as DocumentContent }
            file.update(project, SessionChangeDiff("old\n", "updated\n"), source)
            assertEquals("updated\n", contents()[1].document.text)
            assertTrue(contents().all { it.highlightFile == source && !it.document.isWritable })
            file.update(project, SessionChangeDiff("old\r\n", "updated\n"), source)
            assertEquals(com.intellij.util.LineSeparator.CRLF, contents()[0].lineSeparator)
            assertEquals(com.intellij.util.LineSeparator.LF, contents()[1].lineSeparator)
            assertEquals("current\n", FileDocumentManager.getInstance().getDocument(source)!!.text)
        }
    }
}
