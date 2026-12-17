<p align="center">
  <img src="src/main/resources/META-INF/pluginIcon.svg" width="72" height="72" alt="">
</p>

<h1 align="center">OpenCode Relay</h1>

<p align="center">
  Run OpenCode and review its changes in your JetBrains IDE.
</p>

<p align="center">
  <a href="https://plugins.jetbrains.com/plugin/30674-opencode-relay"><strong>Install from JetBrains Marketplace</strong></a> ·
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="https://github.com/AshotN/OpenCode-Relay/issues">Report an issue</a>
</p>

Relay runs the regular [OpenCode](https://opencode.ai) client beside your editor. Pick up a session you started
in the terminal, point OpenCode at a few lines of code, and watch the diff update in a JetBrains editor tab.

## Get started

1. Install [OpenCode CLI](https://opencode.ai/docs/) and check that `opencode --version` reports **2.x**.
2. In a JetBrains IDE **2025.3 or newer**, open **Settings → Plugins → Marketplace** and install **OpenCode Relay**.
3. Open a Git project, then choose **View → Tool Windows → OpenCode Relay**.

If the IDE can't find `opencode`, set **OpenCode path** under **Settings → Tools → OpenCode Relay**.
Still using OpenCode 1.x? Use [Relay 3.0.0](https://github.com/AshotN/OpenCode-Relay/releases/tag/v3.0.0).

## From selection to diff

### 1. Point OpenCode at the code

Select a function and press <kbd>Alt</kbd>+<kbd>X</kbd>. Relay inserts a file and line reference into the
embedded prompt without copying the source. Add your request, then press <kbd>Enter</kbd> to send it.

```text
@src/Retry.kt#18-34 Stop retrying when the caller cancels. Add a regression test.
```

With no selection, the shortcut references the line under the caret. In the **Project** view, it works
on multiple files and folders.

### 2. Review the edit

Select the session in **Sessions**. In **Files**, double-click a file to open a read-only **Before / After**
diff. Leave the tab open while OpenCode works. It keeps following that session even if you select another one.

| What you want to see                           | Where to look                                                                            |
|------------------------------------------------|------------------------------------------------------------------------------------------|
| The net changes across the conversation        | **Files → Whole session**                                                                |
| What changed in response to your last prompt   | **Files → Latest turn**                                                                  |
| Where OpenCode last edited the current project | Inline highlights in the editor                                                          |
| How your own edits compare with the original   | Right-click a file → **Compare Before with Current File**. The current side is editable. |

If you follow up with “Why did you change that?”, **Latest turn** can be empty. Inline highlights stay on
the last turn that changed files. Press <kbd>Esc</kbd> in **Sessions** to clear the selection and highlights.

## Switch sessions

**Sessions** shows recent conversations for the current project, with pinned sessions first. Expand a row
to see what a subagent did, or choose **All projects** to find a conversation from another directory.
Press <kbd>Shift</kbd>+<kbd>F12</kbd> in **Sessions** to start a new session in the current project.

By default, selecting a session also switches the embedded terminal, and vice versa. Use **Open in Terminal**
or **Open in Browser** on the toolbar to work outside the IDE. OpenCode's shared service keeps running when
you close the IDE.

## Give OpenCode access to IDE tools

Enable **Settings → Tools → MCP Server** with **Streamable HTTP**. Relay connects automatically, so you
don't need to edit `opencode.json`. Other OpenCode clients working in the same project directory can use
those tools while the IDE is connected.

To opt out, turn off **Automatically connect JetBrains MCP** under **Settings → Tools → OpenCode Relay**.

## Common questions

**Why are changes missing from Files?**

OpenCode needs Git to record snapshots. Make sure Git is available to OpenCode and the project is a Git
repository before the first edit. Initializing Git later won't recover earlier changes.

**Can I keep session sync without adding instructions to my prompts?**

Yes. In Relay settings, leave **Enable Relay companion** on and turn off **Inject JetBrains prompt guidance**.
Relay installs the companion in OpenCode's configuration directory when the embedded client starts.

