package com.ashotn.opencode.relay.settings

import com.ashotn.opencode.relay.OpenCodeIcons
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.PlainSyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage

internal val REMOVED_LINES_ATTRIBUTES = TextAttributesKey.createTextAttributesKey("OPENCODE_RELAY_REMOVED_LINES")

class OpenCodeColorSettingsPage : ColorSettingsPage {
    override fun getDisplayName() = "OpenCode Relay"
    override fun getIcon() = OpenCodeIcons.Connected
    override fun getHighlighter() = PlainSyntaxHighlighter()
    override fun getDemoText() = "fun example() {\n<removed>    removedCall()</removed>\n    currentCall()\n}"
    override fun getAdditionalHighlightingTagToDescriptorMap() = mapOf("removed" to REMOVED_LINES_ATTRIBUTES)
    override fun getAttributeDescriptors() =
        arrayOf(AttributesDescriptor("Latest turn//Deleted lines", REMOVED_LINES_ATTRIBUTES))

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
}
