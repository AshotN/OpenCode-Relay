package com.ashotn.opencode.relay.actions

import kotlin.test.Test
import kotlin.test.assertEquals

class SendProjectViewSelectionActionTest {
    @Test
    fun `only directory references end in a slash`() {
        assertEquals("@src/main/App.kt", formatProjectViewReference("src/main/App.kt", isDirectory = false))
        assertEquals("@src/", formatProjectViewReference("src", isDirectory = true))
        assertEquals("@./", formatProjectViewReference("", isDirectory = true))
    }
}
