package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.mcp.ClientMcpFixture
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.settings.snapshot
import com.ashotn.opencode.relay.util.JetBrainsMcpStatus
import com.google.gson.JsonParser
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.flow.MutableSharedFlow
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton

class JetBrainsMcpControllerTest : BasePlatformTestCase() {
    fun testTransientStartupFailureDoesNotFlashWarningAfterConnectionSucceeds() {
        val reads = AtomicInteger()
        val warnings = AtomicInteger()
        var banner: JetBrainsMcpBanner? = null
        var controller: JetBrainsMcpController? = null
        try {
            onEdt {
                banner = JetBrainsMcpBanner(project)
                controller = JetBrainsMcpController(project, banner, MutableSharedFlow(), {
                    if (reads.incrementAndGet() == 1) ApiResult.Failure(ApiError.NetworkError("Starting"))
                    else ApiResult.Success(null)
                }) { JetBrainsMcpStatus.Unknown }
                banner.addComponentListener(object : ComponentAdapter() {
                    override fun componentShown(e: ComponentEvent) {
                        warnings.incrementAndGet()
                    }
                })
            }
            awaitCondition { reads.get() == 1 }
            onEdt { assertFalse(banner!!.isVisible); controller!!.refresh() }
            awaitCondition { reads.get() >= 2 }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(700)
            while (System.nanoTime() < deadline) {
                onEdt { UIUtil.dispatchAllInvocationEvents() }
                Thread.sleep(10)
            }
            onEdt { assertFalse(banner!!.isVisible); assertEquals(0, warnings.get()) }
        } finally {
            onEdt {
                controller?.let(Disposer::dispose)
                banner?.let(Disposer::dispose)
            }
        }
    }

    fun testRetrySocketReconnectOptOutAndDisposal() = withTestServer { ide, port ->
        ClientMcpFixture().use { native ->
            ide.createContext("/stream") { exchange ->
                if (exchange.requestMethod == "GET") exchange.sendResponseHeaders(405, -1)
                else {
                    val message =
                        JsonParser.parseString(exchange.requestBody.bufferedReader().use { it.readText() }).asJsonObject
                    val result = when (message.get("method")?.asString) {
                        "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"ide","version":"1"}}"""
                        "tools/list" -> """{"tools":[]}"""
                        else -> null
                    }
                    if (result == null) exchange.sendResponseHeaders(202, -1)
                    else {
                        val bytes = """{"jsonrpc":"2.0","id":${message.get("id")},"result":$result}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                }
                exchange.close()
            }
            val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 8)
            val settings = OpenCodeSettings.getInstance(project)
            val originalEnabled = settings.autoConnectJetBrainsMcp
            val originalEnvironment = settings.serverEnvironmentVariables
            val ideEnabled = AtomicBoolean(false)
            val discoveryFails = AtomicBoolean(false)
            var banner: JetBrainsMcpBanner? = null
            var controller: JetBrainsMcpController? = null
            fun connected(count: Int) =
                native.peers.size == count && native.peers.last().ready.count == 0L && !native.peers.last().closed

            fun enable(value: Boolean) = onEdt {
                val before = settings.snapshot()
                settings.autoConnectJetBrainsMcp = value
                project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                    .onSettingsChanged(before, settings.snapshot())
            }
            try {
                onEdt {
                    settings.autoConnectJetBrainsMcp = true
                    banner = JetBrainsMcpBanner(project)
                    controller = JetBrainsMcpController(
                        project,
                        banner,
                        events,
                        {
                            if (discoveryFails.get()) ApiResult.Failure(ApiError.NetworkError("Discovery failed"))
                            else ApiResult.Success(native.connection(requireNotNull(project.basePath)))
                        }) {
                        JetBrainsMcpStatus.Available(
                            ideEnabled.get(),
                            port,
                            null,
                            if (ideEnabled.get()) "http://127.0.0.1:$port/stream" else null
                        )
                    }
                }
                awaitCondition { banner!!.isVisible && events.subscriptionCount.value == 1 }
                assertTrue(native.peers.isEmpty())
                ideEnabled.set(true)
                onEdt {
                    UIUtil.findComponentsOfType(banner!!, JButton::class.java).single { it.text == "Retry" }.doClick()
                }
                awaitCondition { connected(1) && !banner!!.isVisible }
                native.peers.single().close()
                awaitCondition { connected(2) }
                discoveryFails.set(true)
                onEdt { controller!!.refresh() }
                awaitCondition { banner!!.isVisible }
                assertTrue(connected(2))
                onEdt {
                    val before = settings.snapshot()
                    settings.serverEnvironmentVariables = originalEnvironment +
                            OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", "/disposable/other-environment")
                    project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                        .onSettingsChanged(before, settings.snapshot())
                    controller!!.refresh()
                }
                awaitCondition { native.peers.all { it.closed } }
                discoveryFails.set(false)
                onEdt { controller!!.refresh() }
                awaitCondition { connected(3) && !banner!!.isVisible }
                enable(false)
                awaitCondition { native.peers.all { it.closed } }
                enable(true)
                awaitCondition { connected(4) }
                onEdt { Disposer.dispose(controller!!) }
                awaitCondition { native.peers.all { it.closed } && events.subscriptionCount.value == 0 }
            } finally {
                onEdt {
                    controller?.let(Disposer::dispose)
                    banner?.let(Disposer::dispose)
                    settings.autoConnectJetBrainsMcp = originalEnabled
                    settings.serverEnvironmentVariables = originalEnvironment
                }
            }
        }
    }
}
