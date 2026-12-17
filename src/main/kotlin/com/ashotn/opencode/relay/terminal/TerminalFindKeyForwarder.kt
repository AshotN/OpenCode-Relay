package com.ashotn.opencode.relay.terminal

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import java.awt.AWTEvent
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

internal fun installTerminalFindKeyForwarder(
    parent: Disposable,
    inputComponent: () -> Component,
    sendText: (String) -> Unit,
) {
    IdeEventQueue.getInstance().addDispatcher(TerminalFindKeyForwarder(inputComponent, sendText), parent)
}

internal class TerminalFindKeyForwarder(
    private val inputComponent: () -> Component,
    private val sendText: (String) -> Unit,
) : IdeEventQueue.NonLockedEventDispatcher {
    override fun dispatch(e: AWTEvent): Boolean {
        val event = e as? KeyEvent ?: return false
        if (event.isConsumed || event.modifiersEx != InputEvent.CTRL_DOWN_MASK) return false
        // Native key events can still name the window before AWT retargets them to the focus owner.
        if (KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner !== inputComponent()) return false

        val isCtrlF = when (event.id) {
            KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED -> event.keyCode == KeyEvent.VK_F
            KeyEvent.KEY_TYPED -> event.keyChar == '\u0006'
            else -> false
        }
        if (!isCtrlF) return false

        // Send Ctrl+F ourselves on key press, before IDE Find can handle it.
        // Consume all original events; letting KEY_TYPED through would send Ctrl+F again.
        if (event.id == KeyEvent.KEY_PRESSED) sendText("\u0006")
        event.consume()
        return true
    }
}
