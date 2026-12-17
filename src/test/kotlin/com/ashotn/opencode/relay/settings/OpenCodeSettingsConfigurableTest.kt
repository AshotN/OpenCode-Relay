package com.ashotn.opencode.relay.settings

import com.ashotn.opencode.relay.OpenCodeInfo
import com.ashotn.opencode.relay.OpenCodePlugin
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.xmlb.XmlSerializer
import org.jdom.Element
import javax.swing.JCheckBox
import javax.swing.text.JTextComponent
import kotlin.test.assertFailsWith

class OpenCodeSettingsConfigurableTest : BasePlatformTestCase() {
    fun testLegacySettingsReturnToDiscoveryAndOnlyTheV2PathSurvivesReload() {
        val xml = Element("OpenCodeRelaySettings")
        xml.addContent(Element("option").setAttribute("name", "inlineDiffEnabled").setAttribute("value", "false"))
        xml.addContent(Element("option").setAttribute("name", "executablePath").setAttribute("value", "/old/opencode-v1"))
        val settings = OpenCodeSettings.getInstance(project)
        settings.loadState(XmlSerializer.deserialize(xml, OpenCodeSettings.State::class.java))
        assertEquals("", settings.executablePath)
        assertFalse(settings.inlineDiffEnabled)

        settings.executablePath = "/private/opencode-v2"
        val saved = XmlSerializer.serialize(settings.state)
        settings.loadState(XmlSerializer.deserialize(saved, OpenCodeSettings.State::class.java))
        assertEquals("/private/opencode-v2", settings.executablePath)
    }

    override fun tearDown() {
        try {
            OpenCodeSettings.getInstance(project).serverEnvironmentVariables = emptyList()
        } finally {
            super.tearDown()
        }
    }

    fun testEnvironmentEditsAreValidatedPersistedAndPassedToExecutableChecks() {
        val settings = OpenCodeSettings.getInstance(project)
        settings.executablePath = "/private/fake-opencode"
        settings.serverEnvironmentVariables =
            listOf(OpenCodeSettings.EnvironmentVariable("XDG_DATA_HOME", "/disposable/personal"))
        var probedEnvironment: Map<String, String>? = null
        val configurable = OpenCodeSettingsConfigurable(project).apply {
            executableResolver = { path, environment ->
                probedEnvironment = environment
                OpenCodeInfo(requireNotNull(path), "2.1.4")
            }
        }
        try {
            onEdt {
                configurable.createComponent()
                assertTrue(configurable.environmentTable.editCellAt(0, 1))
                (configurable.environmentTable.editorComponent as JTextComponent).text = "/disposable/work data"
                assertTrue(configurable.isModified)
                assertEquals("/disposable/personal", settings.serverEnvironmentVariables.single().value)
                configurable.apply()
                assertFalse(configurable.isModified)
            }
            assertEquals(mapOf("XDG_DATA_HOME" to "/disposable/work data"), probedEnvironment)
            assertEquals("/disposable/work data", settings.serverEnvironmentVariables.single().value)
        } finally {
            onEdt { configurable.disposeUIResources() }
        }
    }

    fun testInvalidEnvironmentDoesNotOverwriteSettingsOrProbe() {
        val settings = OpenCodeSettings.getInstance(project)
        val original = listOf(OpenCodeSettings.EnvironmentVariable("XDG_DATA_HOME", "/disposable/personal"))
        settings.serverEnvironmentVariables = original
        val configurable = OpenCodeSettingsConfigurable(project).apply {
            executableResolver = { _, _ -> error("Invalid environment must not be used for probes") }
        }
        try {
            onEdt {
                configurable.createComponent()
                for (invalid in listOf(
                    listOf(OpenCodeSettings.EnvironmentVariable("INVALID=NAME", "value")),
                    listOf(OpenCodeSettings.EnvironmentVariable("XDG_DATA_HOME", "bad\u0000value")),
                    listOf(
                        OpenCodeSettings.EnvironmentVariable(" PATH ", "/one"),
                        OpenCodeSettings.EnvironmentVariable("path", "/two"),
                    ),
                )) {
                    configurable.environmentModel.setItems(invalid)
                    assertFailsWith<ConfigurationException> { configurable.apply() }
                    assertEquals(original, settings.serverEnvironmentVariables)
                }
            }
        } finally {
            onEdt { configurable.disposeUIResources() }
        }
    }

    fun testInvalidExecutableKeepsTheLastValidatedPathAndResolution() {
        val settings = OpenCodeSettings.getInstance(project)
        val original = OpenCodeInfo("/private/opencode", "2.1.4")
        val configurable = OpenCodeSettingsConfigurable(project).apply {
            executableResolver = { path, _ -> original.takeIf { path == it.path } }
        }
        try {
            onEdt {
                configurable.createComponent()
                configurable.executablePathField.text = original.path
                configurable.apply()

                configurable.executablePathField.text = "/invalid/opencode"
                assertFailsWith<ConfigurationException> { configurable.apply() }
            }
            assertEquals(original.path, settings.executablePath)
            assertEquals(original, OpenCodePlugin.getInstance(project).openCodeInfo)
        } finally {
            onEdt { configurable.disposeUIResources() }
        }
    }

    fun testCompanionControlsGuidanceAvailabilityButNotAutomaticMcp() {
        val settings = OpenCodeSettings.getInstance(project)
        val original = settings.state.deepCopy()
        val configurable = OpenCodeSettingsConfigurable(project).apply {
            executableResolver = { _, _ -> error("Guidance settings must not probe executables") }
        }
        try {
            onEdt {
                settings.relayCompanionEnabled = true
                settings.relayPromptEnabled = true
                settings.autoConnectJetBrainsMcp = true
                val panel = configurable.createComponent()
                val checkBoxes = UIUtil.findComponentsOfType(panel, JCheckBox::class.java).associateBy { it.text }
                val guidance = checkBoxes.getValue("Inject JetBrains prompt guidance")
                val companion = checkBoxes.getValue("Enable Relay companion")
                val mcp = checkBoxes.getValue("Automatically connect JetBrains MCP")

                guidance.doClick()
                configurable.apply()
                assertFalse(settings.relayPromptEnabled)
                assertTrue(settings.relayCompanionEnabled)

                guidance.doClick()
                configurable.apply()
                companion.doClick()
                assertFalse(guidance.isEnabled)
                configurable.apply()
                assertFalse(settings.relayCompanionEnabled)
                assertTrue(settings.relayPromptEnabled)
                assertTrue(settings.autoConnectJetBrainsMcp)

                mcp.doClick()
                configurable.apply()
                assertFalse(settings.autoConnectJetBrainsMcp)
            }
        } finally {
            onEdt {
                configurable.disposeUIResources()
                settings.loadState(original)
            }
        }
    }

    private fun onEdt(action: () -> Unit) = ApplicationManager.getApplication().invokeAndWait(action)
}
