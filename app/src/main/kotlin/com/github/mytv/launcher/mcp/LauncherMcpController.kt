package com.github.mytv.launcher.mcp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.github.mytv.data.harness.SecretStore
import com.github.mytv.feature.harness.HarnessMcpViewState
import com.github.mytv.launcher.LauncherAppLog
import com.github.mytv.launcher.LauncherHarnessController
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * myLauncher 局域网 MCP 服务端生命周期与配置控制器。
 * 默认关闭，端口默认 10593（与 mytv 10591 / myMusic 10592 错开）。
 */
class LauncherMcpController(
    private val controller: LauncherHarnessController,
    private val scope: CoroutineScope,
) {
    private val context = controller.appContext
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secrets = SecretStore(context)
    private val lock = Any()
    private var server: LauncherMcpHttpServer? = null

    var state by mutableStateOf(loadInitialState())
        private set

    private val bridge by lazy {
        LauncherMcpToolBridge(
            controller = controller,
            permissionProvider = { LauncherMcpPermission.fromWire(state.permissionWire) },
        )
    }

    private val protocol by lazy {
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("1.0")
        LauncherMcpProtocolHandler(
            serverName = "myLauncher",
            serverVersion = version.ifBlank { "1.0" },
            executor = bridge,
        )
    }

    fun startIfEnabled() {
        if (state.enabled) {
            scope.launch(Dispatchers.IO) { startServer() }
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) {
            controller.model.localNetworkRequester?.invoke()
            ensureToken()
        }
        state = state.copy(enabled = enabled, error = "")
        scope.launch(Dispatchers.IO) {
            if (enabled) startServer() else stopServer()
        }
    }

    fun setPermission(wire: String) {
        val level = LauncherMcpPermission.fromWire(wire)
        prefs.edit().putString(KEY_PERMISSION, level.wire).apply()
        state = state.copy(
            permissionWire = level.wire,
            permissionLabel = level.label,
            permissionSummary = level.summary,
        )
    }

    fun resetToken(): String {
        val next = generateToken()
        secrets.save(TOKEN_SECRET_ID, next)
        state = state.copy(token = next)
        return next
    }

    fun refreshEndpoints() {
        if (!state.running) return
        state = state.copy(endpoints = discoverEndpoints(state.port))
    }

    fun stop() {
        scope.launch(Dispatchers.IO) { stopServer() }
    }

    private fun loadInitialState(): HarnessMcpViewState {
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val port = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        val level = LauncherMcpPermission.fromWire(prefs.getString(KEY_PERMISSION, null))
        val token = runCatching { secrets.read(TOKEN_SECRET_ID).orEmpty() }.getOrDefault("")
        return HarnessMcpViewState(
            enabled = enabled,
            running = false,
            port = port,
            token = token,
            permissionWire = level.wire,
            permissionLabel = level.label,
            permissionSummary = level.summary,
            endpoints = emptyList(),
            error = "",
        )
    }

    private fun ensureToken(): String {
        val existing = runCatching { secrets.read(TOKEN_SECRET_ID).orEmpty() }.getOrDefault("")
        if (existing.length >= 16) {
            state = state.copy(token = existing)
            return existing
        }
        return resetToken()
    }

    private fun startServer() {
        synchronized(lock) {
            if (server != null) {
                state = state.copy(running = true, endpoints = discoverEndpoints(state.port), error = "")
                return
            }
            val port = state.port
            runCatching {
                val token = ensureToken()
                val next = LauncherMcpHttpServer(
                    bindHost = null,
                    port = port,
                    tokenProvider = { runCatching { secrets.read(TOKEN_SECRET_ID).orEmpty() }.getOrDefault(token) },
                    handler = protocol,
                )
                next.start(SOCKET_TIMEOUT_MS, true)
                val actualPort = next.listeningPort
                server = next
                val urls = discoverEndpoints(actualPort)
                state = state.copy(running = true, port = actualPort, endpoints = urls, error = "")
                LauncherAppLog.i("McpServer", "started port=$actualPort endpoints=${urls.size}")
            }.onFailure { error ->
                stopServerLocked()
                val msg = error.message?.takeIf { it.isNotBlank() } ?: "启动失败"
                state = state.copy(running = false, endpoints = emptyList(), error = msg)
                LauncherAppLog.w("McpServer", "start failed port=$port: $msg")
            }
        }
    }

    private fun stopServer() {
        synchronized(lock) {
            stopServerLocked()
            state = state.copy(running = false, endpoints = emptyList(), error = "")
        }
    }

    private fun stopServerLocked() {
        runCatching { server?.stop() }
        server = null
    }

    private fun discoverEndpoints(port: Int): List<String> = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        val urls = LinkedHashSet<String>()
        for (net in Collections.list(interfaces)) {
            if (!net.isUp || net.isLoopback) continue
            for (addr in Collections.list(net.inetAddresses)) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val ip = addr.hostAddress ?: continue
                if (LauncherMcpHttpServer.isTrustedLanAddress(ip)) {
                    urls += "http://$ip:$port${LauncherMcpHttpServer.MCP_PATH}"
                }
            }
        }
        urls.toList()
    }.getOrDefault(emptyList())

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_PORT = 10593
        private const val SOCKET_TIMEOUT_MS = 20_000
        private const val PREFS_NAME = "harness_mcp"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_PERMISSION = "permission"
        private const val TOKEN_SECRET_ID = "launcher_mcp_bearer_token"
    }
}
