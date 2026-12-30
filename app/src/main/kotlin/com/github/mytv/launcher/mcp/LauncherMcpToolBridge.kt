package com.github.mytv.launcher.mcp

import android.content.Intent
import com.github.mytv.core.harness.HarnessCatalog
import com.github.mytv.core.harness.JArray
import com.github.mytv.core.harness.JObject
import com.github.mytv.core.harness.Json
import com.github.mytv.core.harness.PendingToolCall
import com.github.mytv.launcher.LauncherHarnessController
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class LauncherMcpPermission(val wire: String, val label: String, val summary: String) {
    READ_ONLY("read_only", "只读", "查看桌面状态、应用列表、频道、内容搜索、设备能力与历史统计"),
    CONTROL("control", "桌面控制", "包含只读，外加启动已安装应用、打开白名单页面与内容"),
    ADMIN("admin", "管理", "包含桌面控制，外加查看脱敏日志、整理应用与修改白名单设置");

    companion object {
        fun fromWire(value: String?): LauncherMcpPermission =
            entries.firstOrNull { it.wire == value } ?: CONTROL
    }
}

/**
 * 复用 [HarnessCatalog] 与 [LauncherHarnessTools] 的 MCP 工具桥接层。
 *
 * - 只读/控制/管理三级权限热切换；
 * - 额外补充 apps.launch（按已安装应用包名启动桌面应用，禁止任意 Intent）；
 * - 控制与写操作通过 Mutex 串行执行，单次总超时 15 秒；
 * - logs.logcat、network.probe、web.search 永不经 MCP 暴露。
 */
internal class LauncherMcpToolBridge(
    private val controller: LauncherHarnessController,
    private val permissionProvider: () -> LauncherMcpPermission,
) : LauncherMcpToolExecutor {
    private val actionMutex = Mutex()

    override fun listTools(): List<LauncherMcpToolDef> {
        val level = permissionProvider()
        val defs = mutableListOf<LauncherMcpToolDef>()

        for (name in READ_ONLY_TOOLS) {
            HarnessCatalog.tool(name)?.let { def ->
                val schema = runCatching { Json.parse(def.inputSchema) as? JObject }.getOrNull() ?: JObject()
                defs += LauncherMcpToolDef(def.name, def.description, schema)
            }
        }
        if (level.ordinal >= LauncherMcpPermission.CONTROL.ordinal) {
            defs += TOOL_APPS_LAUNCH
            for (name in CONTROL_TOOLS) {
                HarnessCatalog.tool(name)?.let { def ->
                    val schema = runCatching { Json.parse(def.inputSchema) as? JObject }.getOrNull() ?: JObject()
                    defs += LauncherMcpToolDef(def.name, def.description, schema)
                }
            }
        }
        if (level.ordinal >= LauncherMcpPermission.ADMIN.ordinal) {
            for (name in ADMIN_TOOLS) {
                HarnessCatalog.tool(name)?.let { def ->
                    val schema = runCatching { Json.parse(def.inputSchema) as? JObject }.getOrNull() ?: JObject()
                    defs += LauncherMcpToolDef(def.name, def.description, schema)
                }
            }
        }
        return defs
    }

    override suspend fun callTool(name: String, arguments: JObject): LauncherMcpCallOutcome {
        if (name in FORBIDDEN_TOOLS) {
            return LauncherMcpCallOutcome("工具 $name 不支持通过局域网 MCP 调用", isError = true)
        }
        val required = requiredLevelFor(name)
            ?: return LauncherMcpCallOutcome("未注册的 MCP 工具：$name", isError = true)

        val current = permissionProvider()
        if (!isAllowed(current, required)) {
            return LauncherMcpCallOutcome(
                "当前 MCP 权限级别为「${current.label}」，工具 $name 需要「${required.label}」权限。请在「我的 → 局域网 MCP」中调整。",
                isError = true,
            )
        }

        return withTimeout(TOOL_TIMEOUT_MS) {
            if (name == TOOL_APPS_LAUNCH.name) {
                actionMutex.withLock { handleAppsLaunch(arguments) }
            } else if (required != LauncherMcpPermission.READ_ONLY) {
                actionMutex.withLock { executeHarnessTool(name, arguments) }
            } else {
                executeHarnessTool(name, arguments)
            }
        }
    }

    private suspend fun executeHarnessTool(name: String, arguments: JObject): LauncherMcpCallOutcome {
        val call = PendingToolCall(
            callId = "mcp_" + UUID.randomUUID().toString().take(8),
            name = name,
            index = 0,
            argumentsJson = arguments.toString(),
        )
        val result = controller.tools.execute(call, arguments)
        val hasError = result.optJSONObject("error") != null
        return LauncherMcpCallOutcome(
            text = result.toString(),
            structuredContent = result,
            isError = hasError,
        )
    }

    private suspend fun handleAppsLaunch(arguments: JObject): LauncherMcpCallOutcome {
        val pkg = arguments.optString("packageName").trim()
        if (pkg.isEmpty()) {
            return LauncherMcpCallOutcome("缺少必填参数 packageName（可先通过 apps.list 查询）", isError = true)
        }

        return withContext(Dispatchers.Main.immediate) {
            val pm = controller.appContext.packageManager
            val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                return@withContext LauncherMcpCallOutcome("未找到可启动的应用：$pkg", isError = true)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                controller.appContext.startActivity(intent)
                val payload = JObject()
                    .put("ok", true)
                    .put("packageName", pkg)
                    .put("action", "launched")
                LauncherMcpCallOutcome(text = payload.toString(), structuredContent = payload, isError = false)
            }.getOrElse { error ->
                LauncherMcpCallOutcome("启动应用 $pkg 失败：${error.message}", isError = true)
            }
        }
    }

    companion object {
        private const val TOOL_TIMEOUT_MS = 15_000L

        val READ_ONLY_TOOLS = listOf(
            "app.get_context",
            "apps.list",
            "channels.list",
            "content.search",
            "settings.search",
            "device.get_capabilities",
            "playback.get_status",
            "playback.list_events",
            "history.query",
            "history.aggregate",
            "media.inspect",
        )

        val CONTROL_TOOLS = listOf(
            "ui.open",
            "content.open",
        )

        val ADMIN_TOOLS = listOf(
            "logs.app",
            "apps.organize",
            "channels.set_visibility",
            "watchlist.set",
            "settings.set",
        )

        val FORBIDDEN_TOOLS = setOf(
            "logs.logcat",
            "agent.select",
            "network.probe",
            "web.search",
        )

        val TOOL_APPS_LAUNCH = LauncherMcpToolDef(
            name = "apps.launch",
            description = "Launch an installed app by packageName (obtain packageName from apps.list).",
            inputSchema = JObject()
                .put("type", "object")
                .put("additionalProperties", false)
                .put(
                    "properties",
                    JObject().put(
                        "packageName",
                        JObject().put("type", "string").put("description", "Android application package name"),
                    ),
                )
                .put("required", JArray().put("packageName")),
        )

        internal fun requiredLevelFor(name: String): LauncherMcpPermission? = when {
            name in READ_ONLY_TOOLS -> LauncherMcpPermission.READ_ONLY
            name == TOOL_APPS_LAUNCH.name || name in CONTROL_TOOLS -> LauncherMcpPermission.CONTROL
            name in ADMIN_TOOLS -> LauncherMcpPermission.ADMIN
            else -> null
        }

        internal fun isAllowed(current: LauncherMcpPermission, required: LauncherMcpPermission): Boolean =
            current.ordinal >= required.ordinal
    }
}
