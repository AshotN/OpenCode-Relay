package com.ashotn.opencode.relay

import org.junit.Test
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals

class OpenCodeStartupActivityTest {
    @Test
    fun `executable resolution does not wait for delayed background startup`() {
        val descriptor = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(Path.of("src/main/resources/META-INF/plugin.xml").toFile())
        val extensions = descriptor.getElementsByTagName("extensions").item(0).childNodes
        val registrations = (0 until extensions.length).map(extensions::item).filter {
            it.attributes?.getNamedItem("implementation")?.nodeValue == OpenCodeStartupActivity::class.java.name
        }
        assertEquals(listOf("postStartupActivity"), registrations.map { it.nodeName })
    }
}
