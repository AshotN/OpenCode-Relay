package com.ashotn.opencode.relay.terminal

import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Cursor
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JPanel

class TerminalDataProvidersTest : BasePlatformTestCase() {

    fun `test embedded terminal consumes only ctrl z key presses`() {
        val source = JPanel()
        fun consumed(id: Int, modifiers: Int) =
            consumeEmbeddedTerminalControlKey(KeyEvent(source, id, 0, modifiers, KeyEvent.VK_Z, 'Z'))
        assertTrue(consumed(KeyEvent.KEY_PRESSED, InputEvent.CTRL_DOWN_MASK))
        assertFalse(consumed(KeyEvent.KEY_RELEASED, InputEvent.CTRL_DOWN_MASK))
        assertFalse(consumed(KeyEvent.KEY_PRESSED, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK))
    }

    fun `test terminal hyperlink mouse guard suppresses press and release but preserves click`() {
        val root = JPanel()
        val link = JPanel().apply { cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
        root.add(link)
        val guard = TerminalHyperlinkMouseGuard(root)

        assertTrue(guard.dispatch(mouseEvent(link, MouseEvent.MOUSE_PRESSED)))
        assertTrue(guard.dispatch(mouseEvent(link, MouseEvent.MOUSE_RELEASED)))
        assertFalse(guard.dispatch(mouseEvent(link, MouseEvent.MOUSE_CLICKED)))

        link.cursor = Cursor.getDefaultCursor()
        assertFalse(guard.dispatch(mouseEvent(link, MouseEvent.MOUSE_PRESSED)))
        assertFalse(guard.dispatch(mouseEvent(link, MouseEvent.MOUSE_RELEASED)))
    }

    fun `test local file reference matcher contract`() {
        data class Case(
            val line: String,
            val target: String,
            val file: File,
            val lineNumber: Int?,
        )

        val readme = createProjectFile("README.md")
        val nested = createProjectFile("src/main/Example.kt")
        val route = "src/routes/-(parts)/[itemId]/page.tsx"
        val encoded = createProjectFile("encoded name.md")
        val punctuated = createProjectFile("literal!")
        val directory = File(project.basePath, "local-directory").apply { mkdirs() }
        assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))

        val cases = listOf(
            Case("See ./README.md", "./README.md", readme, null),
            Case("See ${readme.path}", readme.path, readme, null),
            Case("See src/main/Example.kt:42;", "src/main/Example.kt:42", nested, 42),
            Case("- ./$route:141", "./$route:141", createProjectFile(route), 141),
            Case("See ./encoded%20name.md", "./encoded%20name.md", encoded, null),
            Case("See ./literal!?", "./literal!", punctuated, null),
            Case("See [./README.md](https://example.test)", "./README.md", readme, null),
            Case("Open ./local-directory/.", "./local-directory/", directory, null),
        )

        val matcher = LocalFileReferenceMatcher(project)
        cases.forEach { case ->
            val result = matcher.findAll(case.line).single()
            assertEquals(case.file.path, result.virtualFile.path)
            assertEquals(case.lineNumber, result.lineNumberOneBased)
            assertEquals(case.line.indexOf(case.target), result.sourceStartOffset)
            assertEquals(case.line.indexOf(case.target) + case.target.length, result.sourceEndOffset)
        }

        listOf(
            "See ./missing.md:2",
            "See ./README.md:0",
            "See ${readme.toURI()}",
            "See https:/${readme.path}",
            "See @src/main/Example.kt#L2",
        ).forEach { line -> assertTrue(matcher.findAll(line).isEmpty()) }
    }

    fun `test Classic adapter maps local file reference to JediTerm link`() {
        val file = createProjectFile("classic.kt", "one\ntwo\n")
        val target = "./classic.kt:2"
        val line = "See $target."
        var navigatedFile: VirtualFileAndLine? = null

        val item = ClassicTerminalHyperlinkFilter(project) { virtualFile, lineNumber ->
            navigatedFile = VirtualFileAndLine(virtualFile.path, lineNumber)
        }.apply(line)!!.items.single()

        assertEquals(line.indexOf(target), item.startOffset)
        assertEquals(line.indexOf(target) + target.length, item.endOffset)
        item.linkInfo.navigate()
        assertEquals(VirtualFileAndLine(file.path, 2), navigatedFile)
    }

    fun `test Reworked adapter maps local file reference to platform hyperlink`() {
        val file = createProjectFile("reworked.kt", "one\ntwo\n")
        val target = "./reworked.kt:2"
        val line = "| Source | $target |"

        val item = createOpenCodeFileMentionFilter(project).applyFilter(line, line.length)!!.resultItems.single()

        assertEquals(line.indexOf(target), item.highlightStartOffset)
        assertEquals(line.indexOf(target) + target.length, item.highlightEndOffset)
        val hyperlink = item.hyperlinkInfo as OpenFileHyperlinkInfo
        assertEquals(file.path, hyperlink.virtualFile?.path)
        hyperlink.navigate(project)
        assertEquals(1, FileEditorManager.getInstance(project).selectedTextEditor!!.caretModel.logicalPosition.line)
    }

    fun `test OpenCode file mention filter resolves line ranges from the project root`() {
        val firstFile = createProjectFile("note.md", "one\ntwo\nthree\n")
        val secondFile = createProjectFile("src/routes/(list)/index.tsx")
        val line = "Review @note.md#L2-3, then @src/routes/(list)/index.tsx."

        val result = createOpenCodeFileMentionFilter(project).applyFilter(line, line.length)

        val items = result!!.resultItems
        assertEquals(
            listOf("@note.md#L2-3", "@src/routes/(list)/index.tsx"),
            items.map { line.substring(it.highlightStartOffset, it.highlightEndOffset) },
        )
        val firstHyperlink = items[0].hyperlinkInfo as OpenFileHyperlinkInfo
        assertEquals(firstFile.path, firstHyperlink.virtualFile?.path)
        assertEquals(secondFile.path, (items[1].hyperlinkInfo as OpenFileHyperlinkInfo).virtualFile?.path)
        firstHyperlink.navigate(project)
        assertEquals(1, FileEditorManager.getInstance(project).selectedTextEditor!!.caretModel.logicalPosition.line)
    }

    fun `test OpenCode file mention filter rejects malformed line anchors`() {
        createProjectFile("note.md")
        val filter = createOpenCodeFileMentionFilter(project)

        val line = "@note.md#L0 @note.md#L2-3foo @note.md#L99999999999999999999 @note.md#L2"
        val item = filter.applyFilter(line, line.length)!!.resultItems.single()
        assertEquals("@note.md#L2", line.substring(item.highlightStartOffset, item.highlightEndOffset))
    }

    fun `test OpenCode file mention filter resolves a trailing slash directory mention only`() {
        val directory = File(project.basePath, "src").apply { mkdirs() }
        val virtualDirectory = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory)
        assertNotNull(virtualDirectory)
        val filter = createOpenCodeFileMentionFilter(project)
        val mention = "@src/"
        val line = "Open $mention, ask @agent, or email dev@example.com."

        val item = filter.applyFilter(line, line.length)!!.resultItems.single()
        assertEquals(line.indexOf(mention), item.highlightStartOffset)
        assertEquals(line.indexOf(mention) + mention.length, item.highlightEndOffset)
        val hyperlink = item.hyperlinkInfo as OpenFileHyperlinkInfo
        assertEquals(virtualDirectory!!.path, hyperlink.virtualFile?.path)
        assertTrue(hyperlink.virtualFile!!.isDirectory)

        val projectRoot = filter.applyFilter("Open @./", "Open @./".length)!!.resultItems.single()
        val projectRootHyperlink = projectRoot.hyperlinkInfo as OpenFileHyperlinkInfo
        assertEquals(project.basePath, projectRootHyperlink.virtualFile?.path)
    }

    private fun createProjectFile(path: String, content: String = ""): File =
        File(project.basePath, path).apply {
            parentFile.mkdirs()
            writeText(content)
            assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(this))
        }

    private fun mouseEvent(source: JPanel, id: Int): MouseEvent =
        MouseEvent(source, id, 0, 0, 0, 0, 1, false, MouseEvent.BUTTON1)

    private data class VirtualFileAndLine(
        val path: String,
        val lineNumber: Int?,
    )
}
