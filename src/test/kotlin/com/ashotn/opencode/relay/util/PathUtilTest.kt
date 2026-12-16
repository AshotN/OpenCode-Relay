package com.ashotn.opencode.relay.util

import kotlin.test.Test
import kotlin.test.assertEquals

class PathUtilTest {
    @Test
    fun `outside path is returned unchanged when project base does not match`() {
        assertEquals(
            "D:\\other\\src\\Main.kt",
            "D:\\other\\src\\Main.kt".toProjectRelativePath("C:/Users/VM/project"),
        )
    }

    @Test
    fun `windows project relative path strips base case insensitively`() {
        assertEquals(
            "src/Main.kt",
            "c:\\users\\vm\\project\\src\\Main.kt".toProjectRelativePath("C:/Users/VM/project"),
        )
    }
}
