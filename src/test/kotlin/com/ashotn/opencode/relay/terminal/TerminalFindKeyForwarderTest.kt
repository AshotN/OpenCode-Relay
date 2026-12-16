package com.ashotn.opencode.relay.terminal

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.DefaultKeyboardFocusManager
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JPanel

class TerminalFindKeyForwarderTest : BasePlatformTestCase() {
    private val focusManager = object : DefaultKeyboardFocusManager() {
        var owner: Component? = null
        override fun getFocusOwner(): Component? = owner
    }
    private lateinit var originalFocusManager: KeyboardFocusManager

    override fun setUp() {
        super.setUp()
        originalFocusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        KeyboardFocusManager.setCurrentKeyboardFocusManager(focusManager)
    }

    override fun tearDown() {
        try {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(originalFocusManager)
        } finally {
            super.tearDown()
        }
    }

    fun `test ctrl f sends one control character per press and consumes the remaining events`() {
        val input = JPanel()
        focusManager.owner = input
        val sent = mutableListOf<String>()
        val forwarder = TerminalFindKeyForwarder({ input }, sent::add)
        // AWT may still report the window rather than the focused terminal as the source.
        val events = listOf(
            keyEvent(JPanel()),
            keyEvent(input, id = KeyEvent.KEY_TYPED, keyCode = KeyEvent.VK_UNDEFINED, keyChar = '\u0006'),
            keyEvent(input, id = KeyEvent.KEY_RELEASED),
        )

        events.forEach { event ->
            assertTrue(forwarder.dispatch(event))
            assertTrue(event.isConsumed)
        }
        assertEquals(listOf("\u0006"), sent)

        assertTrue(forwarder.dispatch(keyEvent(input)))
        assertEquals(listOf("\u0006", "\u0006"), sent)
    }

    fun `test only the focused current terminal receives ctrl f`() {
        val initialInput = JPanel()
        var input: Component = initialInput
        val sent = mutableListOf<String>()
        val forwarder = TerminalFindKeyForwarder({ input }, sent::add)

        focusManager.owner = JPanel()
        val event = keyEvent(initialInput)
        assertFalse(forwarder.dispatch(event))
        assertFalse(event.isConsumed)

        input = JPanel()
        focusManager.owner = initialInput
        assertFalse(forwarder.dispatch(keyEvent(initialInput)))
        focusManager.owner = input
        assertTrue(forwarder.dispatch(keyEvent(input)))
        assertEquals(listOf("\u0006"), sent)
    }

    fun `test other keys modifiers and consumed events keep their existing handling`() {
        val input = JPanel()
        focusManager.owner = input
        val sent = mutableListOf<String>()
        val forwarder = TerminalFindKeyForwarder({ input }, sent::add)
        val events = listOf(
            keyEvent(input, modifiers = 0),
            keyEvent(input, modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK),
            keyEvent(input, keyCode = KeyEvent.VK_G),
            keyEvent(input, id = KeyEvent.KEY_TYPED, keyCode = KeyEvent.VK_UNDEFINED, keyChar = 'f'),
            keyEvent(
                input, id = KeyEvent.KEY_TYPED, keyCode = KeyEvent.VK_UNDEFINED,
                modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK, keyChar = '\u0006',
            ),
            keyEvent(input).apply { consume() },
        )

        events.forEach { assertFalse(forwarder.dispatch(it)) }
        assertTrue(sent.isEmpty())
    }

    private fun keyEvent(
        source: Component,
        id: Int = KeyEvent.KEY_PRESSED,
        keyCode: Int = KeyEvent.VK_F,
        modifiers: Int = InputEvent.CTRL_DOWN_MASK,
        keyChar: Char = KeyEvent.CHAR_UNDEFINED,
    ): KeyEvent = KeyEvent(source, id, 0, modifiers, keyCode, keyChar)
}
