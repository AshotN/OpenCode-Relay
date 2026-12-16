package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.OpenCodeExecutableResolutionState
import com.ashotn.opencode.relay.OpenCodeInfo
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.actions.ToggleSessionsSectionAction
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.terminal.TuiPanel
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.TestActionEvent
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Job
import java.nio.file.Files
import javax.swing.JPanel
import javax.swing.JSplitPane

class OpenCodeToolWindowFactoryTest : BasePlatformTestCase() {
    fun testRestartAndDisposalCancelPreparationWithoutStartingTheTerminal() {
        val root = Files.createTempDirectory("relay-terminal-preparation").toFile()
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        val originalCompanionEnabled = settings.relayCompanionEnabled
        val pidFile = root.resolve("pid")
        val executable = root.resolve("opencode").apply {
            writeText(
                """
                #!/bin/sh
                printf '%s' "${'$'}${'$'}" > "${'$'}RELAY_TEST_PID"
                exec /bin/sleep 30
            """.trimIndent()
            )
            setExecutable(true)
        }
        val terminal = RecordingTerminal()
        var panel: OpenCodeToolWindowPanel? = null
        val start = OpenCodeToolWindowPanel::class.java.getDeclaredMethod("startTerminal").apply { isAccessible = true }
        val jobField =
            OpenCodeToolWindowPanel::class.java.getDeclaredField("terminalStartJob").apply { isAccessible = true }

        try {
            onEdt {
                settings.relayCompanionEnabled = true
                settings.serverEnvironmentVariables =
                    listOf(OpenCodeSettings.EnvironmentVariable("RELAY_TEST_PID", pidFile.path))
                OpenCodePlugin.getInstance(project).setExecutableResolutionState(
                    OpenCodeExecutableResolutionState.Resolved(OpenCodeInfo(executable.path, "2.1.4")),
                )
                UIUtil.dispatchAllInvocationEvents()
                panel = panelWith(terminal)
            }
            for (dispose in listOf(false, true)) {
                pidFile.delete()
                lateinit var job: Job
                onEdt {
                    start.invoke(panel)
                    job = jobField.get(panel) as Job
                    start.invoke(panel)
                    assertSame("Repeated UI updates must not start another preparation", job, jobField.get(panel))
                }
                awaitCondition { pidFile.exists() && pidFile.readText().isNotEmpty() }
                val process = ProcessHandle.of(pidFile.readText().toLong()).orElseThrow()
                onEdt {
                    if (dispose) Disposer.dispose(panel!!) else panel!!.restartTerminal()
                }
                awaitCondition { job.isCompleted && !process.isAlive }
                assertFalse("Cancelled preparation must not launch the terminal", terminal.isStarted)
            }
        } finally {
            onEdt {
                panel?.let { Disposer.dispose(it) }
                settings.serverEnvironmentVariables = originalEnvironment
                settings.relayCompanionEnabled = originalCompanionEnabled
            }
            root.deleteRecursively()
        }
    }

    fun testReferencePasteDoesNotFocusOrRestartClientAndRejectsControlCharacters() {
        onEdt {
            val terminal = RecordingTerminal()
            val panel = panelWith(terminal)
            val reference = "@/private/work space/App.kt#1-3 "
            assertTrue(panel.pasteText(reference))
            for (invalid in listOf(" ", "@/private/evil\u001b[201~", "@/private/new\nline")) {
                assertFalse(panel.pasteText(invalid))
            }
            assertEquals(listOf(reference), terminal.pasted)
            assertFalse(terminal.isStarted)
        }
    }

    private class RecordingTerminal : TuiPanel {
        override val component = JPanel()
        override var isStarted = false
        val pasted = mutableListOf<String>()
        override fun startIfNeeded(environmentOverrides: Map<String, String>) { isStarted = true }
        override fun focusTerminal() = error("Unexpected focus change")
        override fun pasteText(text: String) = pasted.add(text)
        override fun stop() = Unit
        override fun dispose() = Unit
    }

    private fun panelWith(terminal: TuiPanel): OpenCodeToolWindowPanel {
        val panel = OpenCodeToolWindowPanel(project)
        Disposer.register(testRootDisposable, panel)
        val field = OpenCodeToolWindowPanel::class.java.getDeclaredField("tuiPanel").apply { isAccessible = true }
        Disposer.dispose(field.get(panel) as TuiPanel)
        field.set(panel, terminal)
        return panel
    }

    fun testShowingReviewRestoresThePreviousSplit() {
        onEdt {
            val panel = OpenCodeToolWindowPanel(project)
            Disposer.register(testRootDisposable, panel)
            val splitPane = panel.components.filterIsInstance<JSplitPane>().single()
            panel.setSize(800, 600)
            panel.doLayout()
            splitPane.doLayout()
            assertTrue("Review area must be visible on the first layout", splitPane.topComponent.height > 0)
            splitPane.dividerLocation = 180
            val toggle = ToggleSessionsSectionAction(project)
            val event = TestActionEvent.createTestEvent(toggle, DataContext.EMPTY_CONTEXT)
            toggle.setSelected(event, false)
            UIUtil.dispatchAllInvocationEvents()
            assertFalse(splitPane.topComponent.isVisible)
            toggle.setSelected(event, true)
            UIUtil.dispatchAllInvocationEvents()
            assertTrue(splitPane.topComponent.isVisible)
            assertEquals(180, splitPane.dividerLocation)
        }
    }
}
