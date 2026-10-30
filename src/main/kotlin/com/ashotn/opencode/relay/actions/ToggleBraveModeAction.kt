package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.OpenCodeIcons
import com.ashotn.opencode.relay.settings.NativeCliConfig
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project

class ToggleBraveModeAction(project: Project) :
    ToggleAction(
        "Auto Accept",
        "Toggle native Auto Accept",
        OpenCodeIcons.Lightning,
    ),
    DumbAware {

    private val nativeConfig = project.service<NativeCliConfig>()
    private val permissionPath = listOf("session", "permissions")
    private val enabled: Boolean?
        get() {
            val config = nativeConfig.contents ?: return null
            val session = config.get("session") ?: return false
            if (!session.isJsonObject) return null

            return autoAccept(session.asJsonObject.get("permissions"))
        }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        val enabled = enabled
        e.presentation.isEnabled = enabled != null && !nativeConfig.changing
        e.presentation.icon = if (enabled == true) OpenCodeIcons.LightningFilled else OpenCodeIcons.Lightning
        e.presentation.selectedIcon = OpenCodeIcons.LightningFilled
        e.presentation.description = when (enabled) {
            null -> "Configuration is unavailable"
            true -> "Disable native Auto Accept"
            false -> "Enable native Auto Accept"
        }
    }

    override fun isSelected(e: AnActionEvent): Boolean = enabled == true

    override fun actionPerformed(e: AnActionEvent) {
        setSelected(e, !isSelected(e))
        update(e)
    }

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        nativeConfig.update(permissionPath) { current ->
            requireNotNull(autoAccept(current)) { "Invalid native permission mode" }
            JsonPrimitive(if (state) "autoaccept" else "prompt")
        }
    }

    private fun autoAccept(value: JsonElement?): Boolean? = when (value) {
        null, JsonPrimitive("prompt") -> false
        JsonPrimitive("autoaccept") -> true
        else -> null
    }
}
