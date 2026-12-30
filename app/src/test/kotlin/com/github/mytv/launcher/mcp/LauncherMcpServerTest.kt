package com.github.mytv.launcher.mcp

import com.github.mytv.core.harness.JObject
import com.github.mytv.core.harness.Json
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherMcpServerTest {

    private class FakeExecutor : LauncherMcpToolExecutor {
        override fun listTools(): List<LauncherMcpToolDef> = listOf(
            LauncherMcpToolDef("app.get_context", "get context", JObject().put("type", "object")),
            LauncherMcpToolDef("apps.launch", "launch app", JObject().put("type", "object")),
        )

        override suspend fun callTool(name: String, arguments: JObject): LauncherMcpCallOutcome = when (name) {
            "app.get_context" -> {
                val data = JObject().put("page", "home")
                LauncherMcpCallOutcome(text = data.toString(), structuredContent = data, isError = false)
            }
            "apps.launch" -> {
                val pkg = arguments.optString("packageName")
                if (pkg.isBlank()) {
                    LauncherMcpCallOutcome(text = "missing packageName", isError = true)
                } else {
                    val data = JObject().put("ok", true).put("packageName", pkg)
                    LauncherMcpCallOutcome(text = data.toString(), structuredContent = data, isError = false)
                }
            }
            else -> LauncherMcpCallOutcome(text = "unknown: $name", isError = true)
        }
    }

    @Test
    fun protocolHandshakeDiscoverAndTools() = runBlocking {
        val handler = LauncherMcpProtocolHandler("myLauncher", "1.0", FakeExecutor())

        val initReply = handler.handlePost(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""",
        )
        assertEquals(200, initReply.statusCode)
        val initObj = Json.parse(initReply.body!!) as JObject
        assertEquals("2025-11-25", initObj.getJSONObject("result").optString("protocolVersion"))

        val notifReply = handler.handlePost("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, notifReply.statusCode)
        assertNull(notifReply.body)

        val discoverReply = handler.handlePost("""{"jsonrpc":"2.0","id":2,"method":"server/discover"}""")
        val discoverRes = (Json.parse(discoverReply.body!!) as JObject).getJSONObject("result")
        assertEquals("myLauncher", discoverRes.getJSONObject("serverInfo").optString("name"))

        val callReply = handler.handlePost(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"apps.launch","arguments":{"packageName":"com.example.app"}}}""",
        )
        val callRes = (Json.parse(callReply.body!!) as JObject).getJSONObject("result")
        assertFalse(callRes.optBoolean("isError"))
        assertEquals("com.example.app", callRes.getJSONObject("structuredContent").optString("packageName"))
    }

    @Test
    fun permissionMatrixAndIpFiltering() {
        assertEquals(LauncherMcpPermission.READ_ONLY, LauncherMcpToolBridge.requiredLevelFor("apps.list"))
        assertEquals(LauncherMcpPermission.CONTROL, LauncherMcpToolBridge.requiredLevelFor("apps.launch"))
        assertEquals(LauncherMcpPermission.ADMIN, LauncherMcpToolBridge.requiredLevelFor("logs.app"))
        assertNull(LauncherMcpToolBridge.requiredLevelFor("logs.logcat"))
        assertTrue("logs.logcat" in LauncherMcpToolBridge.FORBIDDEN_TOOLS)

        assertTrue(LauncherMcpHttpServer.isTrustedLanAddress("127.0.0.1"))
        assertTrue(LauncherMcpHttpServer.isTrustedLanAddress("192.168.50.10"))
        assertTrue(LauncherMcpHttpServer.isTrustedLanAddress("100.100.10.20"))
        assertFalse(LauncherMcpHttpServer.isTrustedLanAddress("8.8.8.8"))
        assertFalse(LauncherMcpHttpServer.isTrustedLanAddress("100.128.0.1"))
    }

    @Test
    fun httpServerAuthOriginAndMethods() {
        val token = "fedcba9876543210fedcba9876543210"
        val server = LauncherMcpHttpServer(
            bindHost = "127.0.0.1",
            port = 0,
            tokenProvider = { token },
            handler = LauncherMcpProtocolHandler("myLauncher", "1.0", FakeExecutor()),
        )
        server.start(5000, false)
        val client = OkHttpClient()
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val url = "http://127.0.0.1:${server.listeningPort}/mcp"
        val pingBody = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""

        try {
            client.newCall(Request.Builder().url(url).post(pingBody.toRequestBody(mediaType)).build())
                .execute().use { assertEquals(401, it.code) }

            client.newCall(
                Request.Builder().url(url).header("Authorization", "Bearer $token")
                    .header("Origin", "https://evil.example")
                    .post(pingBody.toRequestBody(mediaType)).build(),
            ).execute().use { assertEquals(403, it.code) }

            client.newCall(
                Request.Builder().url(url).header("Authorization", "Bearer $token").get().build(),
            ).execute().use { assertEquals(405, it.code) }

            client.newCall(
                Request.Builder().url(url).header("Authorization", "Bearer $token")
                    .post(pingBody.toRequestBody(mediaType)).build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body!!.string()
                val res = (Json.parse(body) as JObject).getJSONObject("result")
                assertEquals("complete", res.optString("resultType"))
            }
        } finally {
            server.stop()
        }
    }
}
