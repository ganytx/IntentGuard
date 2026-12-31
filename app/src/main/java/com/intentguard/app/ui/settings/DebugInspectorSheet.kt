package com.intentguard.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.intentguard.app.engine.DebugTraceStore
import com.intentguard.app.engine.LlmCallTrace
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.components.MacSegmentedControl
import com.intentguard.app.ui.components.MacSurfaceCard
import com.intentguard.app.ui.theme.IntentColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class InspectorTab(val label: String) {
    LLM("LLM 输入输出"),
    SCREEN("无障碍屏幕文本")
}

/**
 * 参照 macOS Console / Xcode Network Inspector 设计的调试检视器：
 * - 实时查看送给 LLM 的完整 System Prompt、User Prompt（卡片标题 JSON）、原始返回与解析结果；
 * - 实时查看无障碍服务在 B 站抓取到的所有原始屏幕文本与提取出的卡片坐标，排查「标题是否读到」。
 */
@Composable
fun DebugInspectorDialog(
    hasApiConfigured: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val llmTraces by DebugTraceStore.llmTraces.collectAsState()
    val lastScan by DebugTraceStore.lastScan.collectAsState()
    var tab by remember { mutableStateOf(InspectorTab.LLM) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(IntentColors.Canvas)
                .statusBarsPadding()
        ) {
            // macOS-style inspector toolbar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(IntentColors.SurfaceGlass)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "调试检视器",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = IntentColors.InkPrimary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    DebugTraceStore.clear()
                    Toast.makeText(context, "已清空调试日志", Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "清空", tint = IntentColors.InkSecondary, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = IntentColors.InkPrimary, modifier = Modifier.size(22.dp))
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = IntentColors.Hairline)

            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                MacSegmentedControl(
                    items = InspectorTab.entries,
                    selectedItem = tab,
                    labelProvider = { it.label },
                    onSelected = { tab = it },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            when (tab) {
                InspectorTab.LLM -> {
                    if (llmTraces.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = if (hasApiConfigured) "暂无 LLM 请求记录" else "未配置 API Key",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = IntentColors.InkPrimary
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = if (hasApiConfigured) {
                                        "打开 B 站、知乎等已守护应用滚动卡片后显示请求记录"
                                    } else {
                                        "在「设置 → 模型连接」填写 API Key 后启用"
                                    },
                                    fontSize = 13.5.sp,
                                    color = IntentColors.InkSecondary,
                                    lineHeight = 20.sp
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(llmTraces, key = { it.id }) { trace ->
                                LlmTraceCard(trace = trace, timeText = timeFmt.format(Date(trace.timestampMs)))
                            }
                        }
                    }
                }

                InspectorTab.SCREEN -> {
                    val scan = lastScan
                    if (scan == null) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "打开 B 站、知乎等已守护应用后显示屏幕采集节点",
                                fontSize = 13.5.sp,
                                color = IntentColors.InkSecondary
                            )
                        }
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            item {
                                MacSurfaceCard {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${scan.packageName} · ${scan.sceneLabel}",
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = IntentColors.InkPrimary
                                            )
                                            Text(
                                                text = "时间 ${timeFmt.format(Date(scan.timestampMs))} · 提取 ${scan.extractedCards.size} 张卡片 · 遮挡 ${scan.blockedCount} 张 · ${scan.scanLatencyMs}ms",
                                                fontSize = 12.sp,
                                                color = IntentColors.InkSecondary,
                                                style = TextStyle(fontFeatureSettings = "tnum")
                                            )
                                        }
                                        IconButton(onClick = {
                                            val dump = buildString {
                                                appendLine("包名: ${scan.packageName} (${scan.activityClass})")
                                                appendLine("提取卡片 (${scan.extractedCards.size}):")
                                                scan.extractedCards.forEach { appendLine("  - $it") }
                                                appendLine("原始屏幕文本 (${scan.rawTexts.size}):")
                                                scan.rawTexts.forEach { appendLine("  $it") }
                                            }
                                            copyToClipboard(context, "屏幕节点转储", dump)
                                        }) {
                                            Icon(Icons.Outlined.ContentCopy, contentDescription = "复制", tint = IntentColors.Accent, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }

                            item {
                                MacSurfaceCard {
                                    Text(
                                        text = "解析出的卡片（实际送入判定引擎 · ${scan.extractedCards.size}）",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = IntentColors.InkPrimary
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    if (scan.extractedCards.isEmpty()) {
                                        Text("未提取出卡片", fontSize = 12.5.sp, color = IntentColors.InkTertiary)
                                    } else {
                                        scan.extractedCards.forEachIndexed { idx, line ->
                                            Text(
                                                text = "${idx + 1}. $line",
                                                fontSize = 12.sp,
                                                lineHeight = 17.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = IntentColors.InkPrimary,
                                                modifier = Modifier.padding(vertical = 3.dp)
                                            )
                                            if (idx < scan.extractedCards.lastIndex) HairlineDivider()
                                        }
                                    }
                                }
                            }

                            item {
                                MacSurfaceCard {
                                    Text(
                                        text = "无障碍读到的全部原始文本（${scan.rawTexts.size} 条）",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = IntentColors.InkPrimary
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    if (scan.rawTexts.isEmpty()) {
                                        Text(
                                            text = "开启「设置 → 调试模式」开关后，将在每次扫描时自动抓取全量原始文本。",
                                            fontSize = 12.5.sp,
                                            color = IntentColors.InkTertiary
                                        )
                                    } else {
                                        Text(
                                            text = scan.rawTexts.joinToString("\n"),
                                            fontSize = 11.5.sp,
                                            lineHeight = 17.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = IntentColors.InkSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LlmTraceCard(trace: LlmCallTrace, timeText: String) {
    val context = LocalContext.current
    var showSystem by remember { mutableStateOf(false) }

    MacSurfaceCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${trace.model} · ${trace.latencyMs}ms",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = IntentColors.InkPrimary,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
                Text(
                    text = "$timeText · ${trace.statusText}",
                    fontSize = 12.sp,
                    color = if (trace.statusText.startsWith("失败")) IntentColors.MutedRose else IntentColors.InkSecondary,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }
            IconButton(onClick = {
                val full = buildString {
                    appendLine("Endpoint: ${trace.endpoint}")
                    appendLine("Model: ${trace.model} (${trace.latencyMs}ms) - ${trace.statusText}")
                    appendLine("\n=== SYSTEM ===\n${trace.systemPrompt}")
                    appendLine("\n=== USER (LLM 输入) ===\n${trace.userPrompt}")
                    appendLine("\n=== RAW RESPONSE ===\n${trace.rawResponse}")
                }
                copyToClipboard(context, "LLM 日志", full)
            }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = "复制", tint = IntentColors.Accent, modifier = Modifier.size(18.dp))
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("输入给 LLM 的内容（User Prompt）", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = IntentColors.Accent)
        Spacer(Modifier.height(4.dp))
        MonoBlock(trace.userPrompt)

        Spacer(Modifier.height(10.dp))
        Text("LLM 返回原文（Raw Response）", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkSecondary)
        Spacer(Modifier.height(4.dp))
        MonoBlock(trace.rawResponse)

        if (trace.parsedSummary.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text("解析结果", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkSecondary)
            Spacer(Modifier.height(4.dp))
            MonoBlock(trace.parsedSummary)
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = if (showSystem) "隐藏 System Prompt" else "展开 System Prompt",
            fontSize = 12.sp,
            color = IntentColors.Accent,
            modifier = Modifier.clickable { showSystem = !showSystem }
        )
        if (showSystem) {
            Spacer(Modifier.height(6.dp))
            MonoBlock(trace.systemPrompt)
        }
    }
}

@Composable
private fun MonoBlock(content: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF5F5F7))
            .padding(10.dp)
    ) {
        Text(
            text = content,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            color = IntentColors.InkPrimary
        )
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}
