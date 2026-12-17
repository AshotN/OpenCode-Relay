package com.ashotn.opencode.relay.terminal

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jediterm.terminal.emulator.mouse.MouseMode
import org.jetbrains.plugins.terminal.JBTerminalSystemSettingsProvider
import org.jetbrains.plugins.terminal.TerminalOptionsProvider
import java.awt.event.InputEvent
import java.awt.event.MouseEvent

class ClassicTerminalWidgetTest : BasePlatformTestCase() {
    fun `test mouse reporting owns ordinary drags but shift still selects locally`() {
        val options = TerminalOptionsProvider.instance
        val originalReporting = options.mouseReporting
        try {
            options.mouseReporting = true
            val panel = ClassicTerminalWidget(project, JBTerminalSystemSettingsProvider(), testRootDisposable).terminalPanel
            val drag = MouseEvent(panel, MouseEvent.MOUSE_DRAGGED, 0, InputEvent.BUTTON1_DOWN_MASK, 10, 10, 0, false)

            panel.terminalMouseModeSet(MouseMode.MOUSE_REPORTING_BUTTON_MOTION)
            assertFalse(panel.isLocalMouseAction(drag))
            assertTrue("OpenCode must still receive drags", panel.isRemoteMouseAction(drag))

            val shiftDrag = MouseEvent(
                panel, MouseEvent.MOUSE_DRAGGED, 0,
                InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK, 10, 10, 0, false,
            )
            assertTrue(panel.isLocalMouseAction(shiftDrag))
            assertFalse(panel.isRemoteMouseAction(shiftDrag))

            panel.terminalMouseModeSet(MouseMode.MOUSE_REPORTING_NONE)
            assertTrue("Ordinary terminals must retain selection", panel.isLocalMouseAction(drag))

            panel.terminalMouseModeSet(MouseMode.MOUSE_REPORTING_BUTTON_MOTION)
            options.mouseReporting = false
            assertTrue("Disabling mouse reporting must retain local selection", panel.isLocalMouseAction(drag))
        } finally {
            options.mouseReporting = originalReporting
        }
    }
}
