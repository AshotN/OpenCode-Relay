package com.ashotn.opencode.relay.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.ui.UIUtil
import java.util.concurrent.TimeUnit
import kotlin.test.fail

internal fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeAndWait(block)

internal fun awaitCondition(message: String = "Timed out waiting for UI update", condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
        var done = false
        onEdt {
            UIUtil.dispatchAllInvocationEvents()
            done = condition()
        }
        if (done) return
        Thread.sleep(10)
    }
    fail(message)
}
