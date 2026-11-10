import {execFile} from "node:child_process"
import guidanceRpc from "./guidance-rpc.js"

export default {
    id: "opencode-relay",
    async setup(ctx) {
        let guidance = null
        let completeRegistration
        const registered = new Promise(resolve => { completeRegistration = resolve })
        await ctx.rpc.register(guidanceRpc, {
            async setGuidance(value) {
                guidance = value
                completeRegistration()
                return null
            },
            checkGit() {
                return new Promise(resolve => {
                    execFile("git", ["--version"], {timeout: 2000, killSignal: "SIGKILL", windowsHide: true}, error => {
                        resolve(!error)
                    })
                })
            },
        })
        async function injectGuidance(event) {
            // Registration RPC needs setup to finish, so wait only at the request hooks.
            await registered
            if (!guidance || event.system.some(part => part.text.includes(guidance))) return
            if (event.system.length) {
                event.system[0].text += `\n\n${guidance}`
            } else {
                event.system.push({type: "text", text: guidance})
            }
        }

        for (const hook of ["context", "compaction", "generate"]) {
            await ctx.session.hook(hook, injectGuidance)
        }
    },
}
