import {createConnection} from "node:net"
import guidanceRpc from "./guidance-rpc.js"

export default {
    id: "opencode-relay",
    async setup(ctx) {
        const port = Number(process.env.RELAY_TUI_BRIDGE_PORT)
        const token = process.env.RELAY_TUI_BRIDGE_TOKEN
        if (!Number.isInteger(port) || port < 1 || port > 65535 || !token) return

        if (process.env.RELAY_IDE_CONTEXT) {
            try {
                const {directory, guidance} = JSON.parse(process.env.RELAY_IDE_CONTEXT)
                await ctx.client.rpc(guidanceRpc).setGuidance(guidance, {location: {directory}})
            } catch {
                ctx.ui.toast.show({variant: "error", message: "Unable to register Relay prompt context."})
            }
        }

        // Use the host runtime: a bundled second Solid instance cannot observe the native router.
        const {createEffect} = await import("solid-js")
        let socket
        let retry
        let disposed = false
        let command = 0

        function sendCurrentRoute() {
            const route = ctx.ui.router.current()
            const type = route.type
            const sessionID = type === "session" ? route.sessionID : null
            if (!socket || socket.connecting || socket.destroyed) return
            socket.write(JSON.stringify({
                type,
                sessionID,
                command,
            }) + "\n")
        }

        function connect() {
            if (disposed) return
            const connection = createConnection({host: "127.0.0.1", port})
            socket = connection
            let pending = ""
            connection.setEncoding("utf8")
            connection.on("connect", () => {
                connection.write(JSON.stringify({token, pid: process.pid}) + "\n")
                sendCurrentRoute()
            })
            connection.on("data", (chunk) => {
                pending += chunk
                if (pending.length > 8192) return connection.destroy()
                let newline
                while ((newline = pending.indexOf("\n")) !== -1) {
                    const line = pending.slice(0, newline)
                    pending = pending.slice(newline + 1)
                    try {
                        const message = JSON.parse(line)
                        if (message.type !== "select" || !Number.isSafeInteger(message.command) || message.command < 1 ||
                            typeof message.sessionID !== "string" || !message.sessionID.length) {
                            connection.destroy()
                            return
                        }
                        command = message.command
                        ctx.ui.router.navigate({type: "session", sessionID: message.sessionID})
                        // Selecting the already-current route need not rerun the effect; still acknowledge it.
                        sendCurrentRoute()
                    } catch {
                        connection.destroy()
                        return
                    }
                }
            })
            connection.on("error", () => {
            })
            connection.on("close", () => {
                if (!disposed) retry = setTimeout(connect, 1000)
            })
        }

        const unregister = ctx.ui.slot({
            append: "app",
            render() {
                createEffect(sendCurrentRoute)
                return null
            },
        })
        connect()
        return () => {
            disposed = true
            clearTimeout(retry)
            socket?.destroy()
            unregister()
        }
    },
}
