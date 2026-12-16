package com.ashotn.opencode.relay.terminal

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.concurrent.TimeUnit

class ClassicTuiPanelProcessLeakTest : BasePlatformTestCase() {

    fun `test disposal stops the client but leaves the detached server alive`() {
        val process = ProcessBuilder(
            "python3", "-c",
            "import subprocess,time; p=subprocess.Popen(['sleep','3600'], start_new_session=True); print(p.pid, flush=True); time.sleep(3600)",
        ).start()
        val serverPid = process.inputStream.bufferedReader().readLine().toLong()
        val disposable = Disposer.newDisposable()
        val panel = ClassicTuiPanel(project, disposable, processOverride = process)
        try {
            ApplicationManager.getApplication().invokeAndWait {
                panel.startIfNeeded()
                Disposer.dispose(disposable)
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertTrue("Shared daemon must outlive the TUI", ProcessHandle.of(serverPid).orElseThrow().isAlive)
        } finally {
            Disposer.dispose(disposable)
            process.destroyForcibly()
            ProcessHandle.of(serverPid).ifPresent { it.destroyForcibly() }
        }
    }

    fun `test stop kills the terminal process`() {
        val process = ProcessBuilder("sleep", "3600").start()
        try {
            val panel = ClassicTuiPanel(project, testRootDisposable, processOverride = process)
            ApplicationManager.getApplication().invokeAndWait { panel.startIfNeeded() }
            panel.stop()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
        }
    }
}
