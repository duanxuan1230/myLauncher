package com.github.mytv.feature.harness

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun HarnessMcpScreen(
    state: HarnessMcpViewState,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectPermission: (String) -> Unit,
    onResetToken: () -> Unit,
    onRefreshEndpoints: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showToken by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }

    LaunchedEffect(state.enabled, state.running) {
        if (state.running) onRefreshEndpoints()
    }

    fun copyText(label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        notice = "已复制$label"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 58.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HarnessTitle("局域网 MCP 服务")
                Text(
                    "无状态 Streamable HTTP（POST /mcp）· 仅允许局域网或内网隧道访问，永不暴露 logcat 或卸载权限",
                    color = HarnessMuted,
                    fontSize = 13.sp,
                )
            }
            HarnessButton("mcp:back", "返回", onBack, primary = false)
        }

        if (notice.isNotBlank()) {
            Text(notice, color = HarnessLight, fontSize = 13.sp)
        }

        HarnessValueRow(
            tag = "mcp:toggle",
            label = "服务状态",
            value = when {
                state.running -> "已开启 · 运行中（端口 ${state.port}）"
                state.error.isNotBlank() -> "启动失败：${state.error}"
                state.enabled -> "正在启动（端口 ${state.port}）…"
                else -> "已关闭（默认关闭 · 端口 ${state.port}）"
            },
            onClick = {
                val next = !state.enabled
                onToggleEnabled(next)
                notice = if (next) "正在启动 MCP 服务…" else "已关闭 MCP 服务"
            },
        )

        if (state.running) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(HarnessPanel)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("连接地址", color = HarnessInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                val urls = state.endpoints.ifEmpty { listOf("http://127.0.0.1:${state.port}/mcp") }
                urls.forEachIndexed { idx, url ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            url,
                            color = HarnessLight,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f).padding(top = 6.dp),
                        )
                        HarnessButton(
                            tag = "mcp:copy_url:$idx",
                            label = "复制地址",
                            onClick = { copyText("地址", url) },
                            primary = false,
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(HarnessPanel)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Bearer 令牌", color = HarnessInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            val displayToken = when {
                state.token.isBlank() -> "开启服务后自动生成"
                showToken -> state.token
                else -> "${state.token.take(6)}••••••••••••${state.token.takeLast(4)}"
            }
            Text(
                displayToken,
                color = HarnessMuted,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.token.isNotBlank()) {
                    HarnessButton(
                        tag = "mcp:token_show",
                        label = if (showToken) "隐藏令牌" else "显示令牌",
                        onClick = { showToken = !showToken },
                        primary = false,
                    )
                    HarnessButton(
                        tag = "mcp:token_copy",
                        label = "复制令牌",
                        onClick = { copyText("令牌", state.token) },
                        primary = true,
                    )
                }
                HarnessButton(
                    tag = "mcp:token_reset",
                    label = "重置令牌",
                    onClick = {
                        onResetToken()
                        showToken = true
                        notice = "已重置 Bearer 令牌，旧令牌立即失效"
                    },
                    primary = false,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(HarnessPanel)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("开放权限级别", color = HarnessInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (state.permissionSummary.isNotBlank()) {
                Text(state.permissionSummary, color = HarnessMuted, fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(
                    "read_only" to "只读",
                    "control" to "桌面控制",
                    "admin" to "管理",
                ).forEach { (wire, label) ->
                    HarnessButton(
                        tag = "mcp:perm:$wire",
                        label = label,
                        onClick = {
                            onSelectPermission(wire)
                            notice = "已切换为「$label」权限"
                        },
                        primary = state.permissionWire == wire,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
