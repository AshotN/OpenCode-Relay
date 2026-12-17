package com.ashotn.opencode.relay.terminal

import com.intellij.openapi.Disposable
import javax.swing.JPanel

/**
 * Common contract for the embeddable terminal panel that runs
 * the regular OpenCode client inside the tool window.
 *
 * Two implementations exist:
 * - [ClassicTuiPanel] backed by the classic JediTerm widget
 * - [ReworkedTuiPanel] backed by the TerminalToolWindowTabsManager API
 *
 * The active implementation is chosen by
 * [com.ashotn.opencode.relay.settings.OpenCodeSettings.terminalEngine].
 */
interface TuiPanel : Disposable {
    /** The Swing component to embed in the tool window. */
    val component: JPanel

    /** True while a terminal session is live. */
    val isStarted: Boolean

    /**
     * Creates and starts the terminal session if one is not already running.
     * Must be called on the EDT. Safe to call multiple times.
     */
    fun startIfNeeded(environmentOverrides: Map<String, String> = emptyMap())

    /** Stops the running session (if any). */
    fun stop()

    /** Requests focus for the terminal input widget. */
    fun focusTerminal()

    /** Sends a bracketed paste without requesting focus or submitting. Must be called on the EDT. */
    fun pasteText(text: String): Boolean
}
