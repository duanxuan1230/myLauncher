package com.github.mytv.launcher.mcp

import com.github.mytv.core.harness.JArray
import com.github.mytv.core.harness.JObject
import com.github.mytv.core.harness.Json

internal data class LauncherMcpToolDef(
    val name: String,
    val description: String,
    val inputSchema: JObject,
)

internal data class LauncherMcpCallOutcome(
    val text: String,
    val structuredContent: Any? = null,
    val isError: Boolean = false,
)

internal interface LauncherMcpToolExecutor {
    fun listTools(): List<LauncherMcpToolDef>
    suspend fun callTool(name: String, arguments: JObject): LauncherMcpCallOutcome
}

internal data class LauncherMcpHttpReply(
    val statusCode: Int,
    val body: String?,
)

/**
 * 无状态 MCP Streamable HTTP（JSON-RPC 2.0）协议处理器。
 * 复用 core:harness 内置的 JObject / JArray / Json，零新增第三方依赖。
 */
internal class LauncherMcpProtocolHandler(
    private val serverName: String = "myLauncher",
    private val serverVersion: String = "1.0",
    private val executor: LauncherMcpToolExecutor,
) {
    suspend fun handlePost(
        rawBody: String,
        headerMethod: String? = null,
        headerName: String? = null,
    ): LauncherMcpHttpReply {
        val root = runCatching { Json.parse(rawBody) }.getOrNull() as? JObject
            ?: return jsonRpcError(null, -32700, "Parse error: request body must be a JSON object")

        if (root.optString("jsonrpc") != "2.0") {
            return jsonRpcError(root.opt("id"), -32600, "Invalid Request: jsonrpc must be \"2.0\"")
        }

        val method = root.optString("method")
        if (method.isBlank()) {
            return jsonRpcError(root.opt("id"), -32600, "Invalid Request: missing method")
        }

        val hasId = root.has("id") && root.opt("id") != null
        val idValue = root.opt("id")

        if (!headerMethod.isNullOrBlank() && headerMethod.trim() != method) {
            return jsonRpcError(idValue, -32600, "Invalid Request: Mcp-Method header mismatch")
        }

        if (!hasId) {
            return LauncherMcpHttpReply(statusCode = 202, body = null)
        }

        val params = root.optJSONObject("params") ?: JObject()

        return when (method) {
            "initialize" -> handleInitialize(idValue, params)
            "ping" -> jsonRpcResult(idValue, JObject().put("resultType", "complete"))
            "server/discover" -> handleDiscover(idValue)
            "tools/list" -> handleToolsList(idValue)
            "tools/call" -> handleToolsCall(idValue, params, headerName)
            else -> jsonRpcError(idValue, -32601, "Method not found: $method")
        }
    }

    private fun handleInitialize(id: Any?, params: JObject): LauncherMcpHttpReply {
        val requested = params.optString("protocolVersion").takeIf { it.isNotBlank() }
        val negotiated = if (requested != null && requested in SUPPORTED_VERSIONS) requested else DEFAULT_VERSION
        val result = JObject()
            .put("protocolVersion", negotiated)
            .put("capabilities", JObject().put("tools", JObject().put("listChanged", false)))
            .put("serverInfo", JObject().put("name", serverName).put("version", serverVersion))
            .put("resultType", "complete")
        return jsonRpcResult(id, result)
    }

    private fun handleDiscover(id: Any?): LauncherMcpHttpReply {
        val versions = JArray()
        SUPPORTED_VERSIONS.forEach { versions.put(it) }
        val result = JObject()
            .put("supportedProtocolVersions", versions)
            .put("capabilities", JObject().put("tools", JObject().put("listChanged", false)))
            .put("serverInfo", JObject().put("name", serverName).put("version", serverVersion))
            .put("resultType", "complete")
        return jsonRpcResult(id, result)
    }

    private fun handleToolsList(id: Any?): LauncherMcpHttpReply {
        val arr = JArray()
        for (tool in executor.listTools()) {
            arr.put(
                JObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", tool.inputSchema),
            )
        }
        val result = JObject()
            .put("tools", arr)
            .put("ttlMs", 60_000)
            .put("cacheScope", "private")
            .put("resultType", "complete")
        return jsonRpcResult(id, result)
    }

    private suspend fun handleToolsCall(
        id: Any?,
        params: JObject,
        headerName: String?,
    ): LauncherMcpHttpReply {
        val name = params.optString("name").trim()
        if (name.isEmpty()) {
            return jsonRpcError(id, -32602, "Invalid params: missing tool name")
        }
        if (!headerName.isNullOrBlank() && headerName.trim() != name) {
            return jsonRpcError(id, -32600, "Invalid Request: Mcp-Name header mismatch")
        }

        val rawArgs = params.opt("arguments")
        val arguments = when (rawArgs) {
            null -> JObject()
            is JObject -> rawArgs
            else -> return jsonRpcError(id, -32602, "Invalid params: arguments must be a JSON object")
        }

        val outcome = try {
            executor.callTool(name, arguments)
        } catch (error: Exception) {
            LauncherMcpCallOutcome(
                text = error.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed",
                isError = true,
            )
        }

        val content = JArray().put(
            JObject()
                .put("type", "text")
                .put("text", outcome.text),
        )
        val result = JObject()
            .put("content", content)
            .put("isError", outcome.isError)
            .put("resultType", "complete")
        if (outcome.structuredContent != null) {
            result.put("structuredContent", outcome.structuredContent)
        }
        return jsonRpcResult(id, result)
    }

    private fun jsonRpcResult(id: Any?, result: JObject): LauncherMcpHttpReply {
        val payload = JObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
        return LauncherMcpHttpReply(200, payload.toString())
    }

    private fun jsonRpcError(id: Any?, code: Int, message: String): LauncherMcpHttpReply {
        val payload = JObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JObject().put("code", code).put("message", message))
        return LauncherMcpHttpReply(200, payload.toString())
    }

    companion object {
        const val DEFAULT_VERSION = "2025-11-25"
        val SUPPORTED_VERSIONS = listOf("2025-03-26", "2025-06-18", "2025-11-25", "2026-07-28")
    }
}
