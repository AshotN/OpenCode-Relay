# API Architecture

Relay runs the OpenCode V2 terminal client (TUI) in the IDE project directory. OpenCode owns the shared
background service, sessions and workspace snapshots. Relay owns the embedded client, IDE connections and
review UI. Closing the tool window or IDE must not stop the service.

## Service discovery and authentication

`ManagedServiceClient.readConnection` runs off the IDE event dispatch thread (EDT). It resolves the project
environment and reads `$XDG_STATE_HOME/opencode/service.json`, falling back to `~/.local/state/opencode/service.json`.
A missing registration means the service is unavailable, which is normal during startup. A malformed registration,
failed authentication or mismatched service identity is an error.

- Use the registered URL. Replace a wildcard host of `0.0.0.0` with `127.0.0.1` in memory only.
- If the registration contains a password, use HTTP Basic authentication with username `opencode`.
  Never include credentials or raw registration contents in diagnostics.
- Check the PID and, when supplied, version against `GET /api/info`. This identifies the service, not the project.
  Carry the absolute IDE project directory on `OpenCodeConnection` and scope requests explicitly.

Client environment changes affect discovery and future launches. They do not change the environment of a
running service. In particular, changing the client's data directory alone does not isolate session history.

### External launch actions

The external terminal launches another regular client. The browser action pairs with the running service via
`POST /api/pair` and opens `/auth/connect/<code>` with the single-use code, never the service password.

## API boundaries

Keep network access under `com.ashotn.opencode.relay.api`. UI and project services call typed clients.

- `Endpoints` builds paths and encodes path segments and query parameters. Keep endpoint definitions out of
  `api.transport`.
- `OpenCodeHttpTransport` handles HTTP, timeouts and response errors. Domain clients decode successful responses
  into `ApiResult`. Use `withParseContext(endpoint)` to identify the method and path on parse failures.
  Preserve HTTP and network failures rather than treating them as empty results.
- Run blocking calls off the EDT. Cancel obsolete reads when the project environment or selection changes.
  Publish UI results on the EDT only if they still belong to the current request.

## Events and file synchronization

`OpenCodeEventService` shares one authenticated `GET /api/event` stream per IDE project while it has subscribers.
`EventStreamClient` reads server-sent events (SSE); `OpenCodeEventClient` decodes their type, data and directory.
The stream covers multiple projects. Each consumer filters by the session or directory it owns.

The service watches registration changes as well as connection failures. A replacement service can reuse the
same port while the old stream stays open and silent. Reconnect by reading and validating registration again.
Events have no replay: on `server.connected`, consumers reload current state and restore registrations.

`OpenCodeFileSync` refreshes IntelliJ's virtual file system on subscription, reconnect and project change events.
It coalesces bursts and refreshes the project tree because events do not list every changed path. It never saves
or forcibly reloads editor documents. This is separate from fetching recorded diffs.

## Sessions and navigation

`SessionTreeController` owns the tree, selection and mutations. `SessionsPanel` presents them. The initial query
loads the newest 50 roots. Expanding a branch reads all pages of direct children. **Current project** filters
both queries by exact directory; **All projects** omits that filter without changing the TUI's working directory.
New sessions still use the IDE project directory.

- Preserve selection by session ID across refreshes and collapsed branches. Newer rename, delete and activity
  events take precedence over older responses. A move's destination comes from `data.location.directory`,
  not the event publisher's directory.
- Explicit IDE selection navigates the embedded TUI. Following a TUI selection, rebuilding the tree or clearing
  the IDE selection must not send a navigation command back.
- `TuiSessionBridge` uses a private loopback socket and a per-launch token. After the first handshake, only the
  same client PID can reconnect. Command numbers prevent stale route updates from undoing newer navigation.

## Recorded changes and inline highlights

`SessionReviewController` tracks the selected Files view and open diff tabs by session ID and scope. Switching
the selection does not retarget an open tab. Tool and step events trigger coalesced reads; execution completion,
reconnect and manual refresh fetch the latest state. Events tell Relay **when** to read, not **what** changed.

All three views use `GET /api/session/{id}/diff`, but they choose different ranges:

| View | Range |
| --- | --- |
| Files → Whole session | First and last user message IDs as `from` and `to`. No user messages means no changes. |
| Files → Latest turn | Omit both bounds and let OpenCode select the turn. |
| Inline highlights | Walk user messages newest first, using the same ID for both bounds, until a turn has changes. |

A follow-up question can leave **Latest turn** empty while the editor still highlights the previous edit.
Inline review is local to the IDE project. Walk the unfiltered transcript so the search stops at the latest
`location-switched` marker, even if the session moved away and back. Never reuse an editing anchor across it.
If OpenCode rejects a range spanning locations, show it as unsupported. On a move, stop updating existing
tabs rather than pointing an editable comparison at another repository.

OpenCode compares workspace snapshots, not edit authorship. A parent snapshot can include changes from
children it waited for, other sessions or manual edits. Merging child patches would double-count changes.
Writes after the final snapshot are outside that range, and reverted edits can disappear from a net diff.

`SessionChangeDiff` uses IntelliJ's patch reader to reconstruct read-only **Before** and **After** text from
full-context patches. Binary or truncated patches may have counts but no usable text. Never substitute today's
file for a missing snapshot. **Compare Before with Current File** explicitly uses the editable document instead.
Resolve source paths against the session's Git root and reject absolute paths and paths that escape it.

`SessionInlineDiff` maps recorded changes onto the current document by aligning **After** with the editor text,
ignoring leading and trailing whitespace. Unrelated local edits stay unhighlighted. Discard results if the
document changed during comparison.

## Companion and IDE tools

On embedded client startup, `TuiSessionPlugin` installs the enabled companion under
`plugins/opencode-relay-session-sync` in OpenCode's configuration directory. Its TUI entry point connects
only when Relay supplies the launch credentials. Its server entry point stores optional prompt guidance in
memory per location. Other clients in that location share the guidance. Explicitly disabling it clears the
registration; closing one IDE must not clear it for other clients.

The companion checks for Git in the service's environment. After repository initialization, reloading locations
requires confirmation: `POST /api/location/reload` affects all loaded locations and cancels pending questions
and permission requests. Reloading cannot recover snapshots that were never taken.

`JetBrainsMcpClient` connects independently of the TUI. It checks for manual configuration first: an entry
named `relay_jetbrains` or one matching the IDE endpoint takes precedence, even if disabled. Otherwise,
`JetBrainsMcpBridge` forwards JSON-RPC between the local service's directory-scoped client MCP WebSocket and
the IDE's Streamable HTTP endpoint. Tools remain available to other clients in that location while the bridge
is connected. Relay does not write MCP entries to OpenCode configuration.

Auto Accept is a shared CLI preference, not a project permission decision. `NativeCliConfigFile` updates
`session.permissions` in the existing `cli.json` under the native lock. It replaces only the requested JSON
value and publishes the file atomically to preserve unrelated settings, comments and formatting.
