import assert from "node:assert/strict"
import test from "node:test"
import {mkdtemp, rm, writeFile} from "node:fs/promises"
import {tmpdir} from "node:os"
import {join} from "node:path"
import serverPlugin from "../../main/resources/opencode-relay/session-sync/server.js"

async function location() {
    const hooks = new Map()
    let rpc
    await serverPlugin.setup({
        rpc: {register: async (_definition, handlers) => { rpc = handlers }},
        session: {hook: async (name, callback) => hooks.set(name, callback)},
    })
    return {hooks, rpc}
}

test("guidance stays in its project even when another project disables it", async () => {
    const first = await location()
    const second = await location()
    await first.rpc.setGuidance("First project")
    await second.rpc.setGuidance("Second project")

    async function prompt(project) {
        const event = {system: []}
        await project.hooks.get("context")(event)
        return event.system
    }

    assert.deepEqual(await prompt(first), [{type: "text", text: "First project"}])
    await first.rpc.setGuidance(null)
    assert.deepEqual(await prompt(first), [])
    assert.deepEqual(await prompt(second), [{type: "text", text: "Second project"}])
    await first.rpc.setGuidance("Updated guidance")
    assert.deepEqual(await prompt(first), [{type: "text", text: "Updated guidance"}])
})

test("each hook preserves native instructions and adds the current guidance only once", async () => {
    const {hooks, rpc} = await location()
    const native = {type: "text", text: "Native instructions", metadata: {source: "native"}}
    for (const name of ["context", "compaction", "generate"]) {
        const inject = hooks.get(name)
        const event = {system: [{...native}]}
        await inject(event)
        assert.deepEqual(event.system, [native])

        await rpc.setGuidance("IDE guidance")
        await inject(event)
        await inject(event)
        assert.deepEqual(event.system, [{...native, text: "Native instructions\n\nIDE guidance"}])
        await rpc.setGuidance(null)
    }
})

test("Git detection uses PATH and times out on a stuck executable", {
    skip: process.platform === "win32",
    timeout: 5000,
}, async () => {
    const {rpc} = await location()
    const bin = await mkdtemp(join(tmpdir(), "relay-git-check-"))
    const git = join(bin, "git")
    const path = process.env.PATH
    try {
        process.env.PATH = bin
        assert.equal(await rpc.checkGit(null), false)
        await writeFile(git, '#!/bin/sh\n[ "$1" = "--version" ]\n', {mode: 0o700})
        assert.equal(await rpc.checkGit(null), true)
        await writeFile(git, "#!/bin/sh\ntrap '' TERM\nexec /bin/sleep 10\n")
        assert.equal(await rpc.checkGit(null), false)
    } finally {
        if (path === undefined) delete process.env.PATH
        else process.env.PATH = path
        await rm(bin, {recursive: true, force: true})
    }
})
