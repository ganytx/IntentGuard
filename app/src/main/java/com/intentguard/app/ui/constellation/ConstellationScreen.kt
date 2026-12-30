package com.intentguard.app.ui.constellation

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intentguard.app.data.demo.DemoConstellationData
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.overlay.Haptics
import com.intentguard.app.ui.MainViewModel
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.components.MacSegmentedControl
import com.intentguard.app.ui.components.MacSurfaceCard
import com.intentguard.app.ui.components.MinimalTextField
import com.intentguard.app.ui.components.StatusBadgePill
import com.intentguard.app.ui.components.TactilePillButton
import com.intentguard.app.ui.theme.IntentColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

enum class TimeRange(val label: String) {
    TODAY("今日"),
    WEEK("本周"),
    ALL("全部")
}

/**
 * 严格参照 Obsidian Graph View（浅色极简模式）+ Apple Notes 底部抽屉：
 * 纯白清透画布、细灰连线、清晰大小圆点（聚焦态与今日节点高亮为 Apple Blue #007AFF），
 * 去除一切花哨假刻度与多余圆环。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConstellationScreen(
    viewModel: MainViewModel
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val realRecords by viewModel.realRecords.collectAsState()
    val recentEvents by viewModel.recentEvents.collectAsState()
    val reflection by viewModel.dailyReflection.collectAsState()
    val isGeneratingReflection by viewModel.isGeneratingReflection.collectAsState()

    var timeRange by remember { mutableStateOf(TimeRange.ALL) }
    var focusedDomain by remember { mutableStateOf<KnowledgeDomain?>(null) }
    var selectedNode by remember { mutableStateOf<StarNode?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }

    val now = remember { System.currentTimeMillis() }
    val todayStart = remember { ConstellationLayoutEngine.startOfDayMs(now) }
    val weekStart = remember { todayStart - 6 * 24 * 3_600_000L }

    val usingDemo = settings.showDemoConstellation && realRecords.isEmpty()
    val baseRecords = remember(realRecords, usingDemo) {
        if (usingDemo) DemoConstellationData.sampleRecords(now) else realRecords
    }

    val filteredRecords = remember(baseRecords, timeRange) {
        when (timeRange) {
            TimeRange.TODAY -> baseRecords.filter { it.createdAt >= todayStart }
            TimeRange.WEEK -> baseRecords.filter { it.createdAt >= weekStart }
            TimeRange.ALL -> baseRecords
        }
    }

    val presentDomains = remember(filteredRecords) {
        filteredRecords.map { KnowledgeDomain.fromRaw(it.domain) }.distinct().sortedBy { it.ordinal }
    }

    val realBlockedEventsToday = remember(recentEvents, todayStart) {
        recentEvents.filter {
            it.createdAt >= todayStart && it.action == GuardEventAction.BLOCKED_SKIPPED.name
        }
    }

    val graph = remember(filteredRecords) {
        ConstellationLayoutEngine.buildGraph(
            records = filteredRecords,
            blockedDustCategories = emptyList(),
            todayStartMs = todayStart
        )
    }

    val displayRecords = remember(filteredRecords, focusedDomain) {
        if (focusedDomain == null) filteredRecords
        else filteredRecords.filter { KnowledgeDomain.fromRaw(it.domain) == focusedDomain }
    }
    val totalMinutes = remember(displayRecords) { displayRecords.sumOf { it.durationSeconds } / 60 }
    val blockedCountDisplay = if (usingDemo) DemoConstellationData.sampleBlockedDustCategories.size else realBlockedEventsToday.size

    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
            .statusBarsPadding()
    ) {
        // Apple-style clean navigation bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(IntentColors.SurfaceGlass)
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "星图",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp,
                        color = IntentColors.InkPrimary
                    )
                    if (usingDemo) {
                        Spacer(Modifier.width(8.dp))
                        StatusBadgePill(
                            label = "示例数据",
                            dotColor = IntentColors.InkSecondary,
                            backgroundColor = IntentColors.SurfaceField
                        )
                    }
                }
                IconButton(
                    onClick = {
                        Haptics.tick(context)
                        zoom = 1f
                        panOffset = Offset.Zero
                        focusedDomain = null
                    }
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "复位", tint = IntentColors.Accent, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = { showAddSheet = true }) {
                    Icon(Icons.Outlined.Add, contentDescription = "记一笔", tint = IntentColors.Accent, modifier = Modifier.size(24.dp))
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MacSegmentedControl(
                    items = TimeRange.entries,
                    selectedItem = timeRange,
                    labelProvider = { it.label },
                    onSelected = { timeRange = it },
                    modifier = Modifier.weight(1f)
                )
                if (realRecords.isEmpty()) {
                    Text(
                        text = if (usingDemo) "隐藏示例" else "显示示例",
                        fontSize = 13.sp,
                        color = IntentColors.Accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                Haptics.tick(context)
                                viewModel.setShowDemoConstellation(!settings.showDemoConstellation)
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    )
                }
            }

            if (presentDomains.size >= 2) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterTag("全部", focusedDomain == null) { focusedDomain = null }
                    presentDomains.forEach { d ->
                        FilterTag(d.displayName, focusedDomain == d) {
                            focusedDomain = if (focusedDomain == d) null else d
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = IntentColors.Hairline)

        // Pure Obsidian Light Graph canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFFFAFAFC))
        ) {
            ObsidianGraphCanvas(
                graph = graph,
                zoom = zoom,
                panOffset = panOffset,
                selectedNodeId = selectedNode?.id,
                focusedDomain = focusedDomain,
                onTransform = { panDelta, zoomChange ->
                    zoom = (zoom * zoomChange).coerceIn(0.65f, 2.5f)
                    panOffset += panDelta
                },
                onDoubleTapReset = {
                    zoom = 1f
                    panOffset = Offset.Zero
                    focusedDomain = null
                },
                onNodeTap = { node ->
                    Haptics.tick(context)
                    selectedNode = node
                },
                modifier = Modifier.fillMaxSize()
            )

            if (filteredRecords.isEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("暂无记录", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkPrimary)
                    Spacer(Modifier.height(4.dp))
                    Text("点右上角 + 添加", fontSize = 13.sp, color = IntentColors.InkSecondary)
                }
            }
        }

        // Clean Apple bottom summary strip
        HorizontalDivider(thickness = 0.5.dp, color = IntentColors.Hairline)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MetricItem("${totalMinutes}m", "专注", Modifier.weight(1f))
                MetricItem("${graph.nodes.size}", "节点", Modifier.weight(1f))
                MetricItem("$blockedCountDisplay", "过滤", Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(IntentColors.AccentSoft)
                        .clickable(enabled = !isGeneratingReflection && filteredRecords.isNotEmpty()) {
                            Haptics.tick(context)
                            viewModel.requestDailyReflection(displayRecords, blockedCountDisplay)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isGeneratingReflection) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.6.dp, color = IntentColors.Accent)
                    } else {
                        Text("总结", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = IntentColors.Accent)
                    }
                }
            }
            AnimatedVisibility(visible = !reflection.isNullOrBlank(), enter = fadeIn(), exit = fadeOut()) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = reflection.orEmpty(),
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = IntentColors.InkSecondary
                    )
                }
            }
        }
    }

    selectedNode?.let { node ->
        StarNodeDetailSheet(
            node = node,
            isDemo = usingDemo,
            onDismiss = { selectedNode = null },
            onSaveNote = { recId, note -> viewModel.updateRecordNote(recId, note) },
            onDeleteRecord = { recId ->
                viewModel.deleteRecord(recId)
                selectedNode = null
            }
        )
    }

    if (showAddSheet) {
        AddAttentionRecordSheet(
            onDismiss = { showAddSheet = false },
            onConfirm = { title, author, domain, topic, mins, note ->
                viewModel.addManualAttentionRecord(title, author, domain, topic, mins, note)
                showAddSheet = false
            }
        )
    }
}

@Composable
private fun FilterTag(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (selected) IntentColors.Accent else IntentColors.SurfaceField)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (selected) Color.White else IntentColors.InkSecondary
        )
    }
}

@Composable
private fun MetricItem(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = value,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = IntentColors.InkPrimary,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
        Text(text = label, fontSize = 11.5.sp, color = IntentColors.InkTertiary)
    }
}

/**
 * Obsidian Light Graph View 风格：纯极简点线拓扑，无多余装饰环与假文字。
 */
@Composable
private fun ObsidianGraphCanvas(
    graph: ConstellationGraph,
    zoom: Float,
    panOffset: Offset,
    selectedNodeId: String?,
    focusedDomain: KnowledgeDomain?,
    onTransform: (Offset, Float) -> Unit,
    onDoubleTapReset: () -> Unit,
    onNodeTap: (StarNode) -> Unit,
    modifier: Modifier = Modifier
) {
    val titlePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }
    }
    val subPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            fontFeatureSettings = "tnum"
        }
    }

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoomChange, _ -> onTransform(pan, zoomChange) }
            }
            .pointerInput(graph, zoom, panOffset) {
                detectTapGestures(
                    onDoubleTap = { onDoubleTapReset() },
                    onTap = { tapPos ->
                        val cx = size.width / 2f + panOffset.x
                        val cy = size.height / 2f + panOffset.y
                        val baseScale = (minOf(size.width, size.height) / 680f).coerceAtLeast(0.55f)
                        val effScale = baseScale * zoom
                        val wx = (tapPos.x - cx) / effScale
                        val wy = (tapPos.y - cy) / effScale

                        val hit = graph.nodes.minByOrNull { hypot(it.x - wx, it.y - wy) }
                        if (hit != null && hypot(hit.x - wx, hit.y - wy) <= hit.radius + 32f) {
                            onNodeTap(hit)
                        }
                    }
                )
            }
    ) {
        val cx = size.width / 2f + panOffset.x
        val cy = size.height / 2f + panOffset.y
        val baseScale = (minOf(size.width, size.height) / 680f).coerceAtLeast(0.55f)
        val scale = baseScale * zoom

        fun toScreen(wx: Float, wy: Float): Offset = Offset(cx + wx * scale, cy + wy * scale)

        // Straight, razor-clean Obsidian graph edges
        val nodeById = graph.nodes.associateBy { it.id }
        graph.edges.forEach { edge ->
            val a = nodeById[edge.fromId] ?: return@forEach
            val b = nodeById[edge.toId] ?: return@forEach
            val active = (focusedDomain == null || (a.domain == focusedDomain && b.domain == focusedDomain)) &&
                (selectedNodeId == null || a.id == selectedNodeId || b.id == selectedNodeId)
            val color = when {
                selectedNodeId != null && (a.id == selectedNodeId || b.id == selectedNodeId) -> IntentColors.Accent.copy(alpha = 0.55f)
                active -> Color(0xFFD6D6DC)
                else -> Color(0xFFECECF0)
            }
            drawLine(
                color = color,
                start = toScreen(a.x, a.y),
                end = toScreen(b.x, b.y),
                strokeWidth = if (selectedNodeId != null && active) 2.2f else 1.25f,
                cap = StrokeCap.Round
            )
        }

        // Clean Obsidian solid circles (size encodes duration; today / selected nodes take Apple System Blue)
        graph.nodes.forEach { node ->
            val isHighlighted = (focusedDomain == null || node.domain == focusedDomain) &&
                (selectedNodeId == null || node.id == selectedNodeId)
            val p = toScreen(node.x, node.y)
            val drawR = (node.radius * 0.58f * scale).coerceIn(6f, 22f)

            val fillColor = when {
                node.id == selectedNodeId -> IntentColors.Accent
                !isHighlighted -> Color(0xFFDCDCE2)
                node.isLitToday -> IntentColors.Accent
                else -> Color(0xFF8E8E93)
            }

            // Crisp white halo separates node cleanly from connecting lines
            drawCircle(color = Color(0xFFFAFAFC), radius = drawR + 3f, center = p)
            drawCircle(color = fillColor, radius = drawR, center = p)

            // Crisp label underneath
            val labelY = p.y + drawR + (22f * scale).coerceIn(17f, 28f)
            titlePaint.textSize = (24f * scale).coerceIn(19f, 32f)
            titlePaint.typeface = Typeface.create(
                Typeface.DEFAULT,
                if (node.id == selectedNodeId || (node.isLitToday && isHighlighted)) Typeface.BOLD else Typeface.NORMAL
            )
            titlePaint.color = (if (isHighlighted) IntentColors.InkPrimary else Color(0xFFC7C7CC)).toArgb()
            drawContext.canvas.nativeCanvas.drawText(node.label, p.x, labelY, titlePaint)

            if (isHighlighted) {
                val mins = (node.totalSeconds / 60).coerceAtLeast(1)
                subPaint.textSize = (18f * scale).coerceIn(14f, 22f)
                subPaint.color = IntentColors.InkTertiary.toArgb()
                drawContext.canvas.nativeCanvas.drawText("${mins}m", p.x, labelY + (20f * scale).coerceIn(15f, 24f), subPaint)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StarNodeDetailSheet(
    node: StarNode,
    isDemo: Boolean,
    onDismiss: () -> Unit,
    onSaveNote: (Long, String) -> Unit,
    onDeleteRecord: (Long) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val dateFmt = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = IntentColors.Canvas,
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(node.label, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                Text(
                    "${(node.totalSeconds / 60).coerceAtLeast(1)} 分钟",
                    fontSize = 13.sp,
                    color = IntentColors.InkSecondary,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }
            Spacer(Modifier.height(12.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                items(node.records, key = { it.id }) { rec ->
                    var noteDraft by remember(rec.id, rec.userNote) { mutableStateOf(rec.userNote) }
                    MacSurfaceCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rec.title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "${rec.sourceApp} · ${(rec.durationSeconds / 60).coerceAtLeast(1)}m · ${dateFmt.format(Date(rec.createdAt))}",
                                    fontSize = 12.sp,
                                    color = IntentColors.InkTertiary,
                                    style = TextStyle(fontFeatureSettings = "tnum")
                                )
                            }
                            if (!isDemo) {
                                IconButton(onClick = { onDeleteRecord(rec.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除", tint = IntentColors.InkTertiary, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        MinimalTextField(
                            value = noteDraft,
                            onValueChange = { if (!isDemo) noteDraft = it },
                            placeholder = if (isDemo) "示例记录不可编辑" else "记录一句思考",
                            singleLine = false,
                            maxLines = 4
                        )
                        if (!isDemo && noteDraft != rec.userNote) {
                            Spacer(Modifier.height(8.dp))
                            TactilePillButton(text = "保存", onClick = { onSaveNote(rec.id, noteDraft) }, modifier = Modifier.align(Alignment.End))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddAttentionRecordSheet(
    onDismiss: () -> Unit,
    onConfirm: (title: String, author: String, domain: KnowledgeDomain, topic: String, mins: Int, note: String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf(KnowledgeDomain.CS_ENGINEERING) }
    var mins by remember { mutableIntStateOf(25) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = IntentColors.Canvas,
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("新增记录", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)
            MinimalTextField(value = title, onValueChange = { title = it }, placeholder = "标题或主题")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MinimalTextField(value = topic, onValueChange = { topic = it }, placeholder = "短标签", modifier = Modifier.weight(1f))
                MinimalTextField(value = author, onValueChange = { author = it }, placeholder = "来源（选填）", modifier = Modifier.weight(1f))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                KnowledgeDomain.entries.forEach { d ->
                    FilterTag(d.displayName, d == domain) { domain = d }
                }
            }
            Column {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text("时长", fontSize = 14.sp, color = IntentColors.InkSecondary)
                    Spacer(Modifier.weight(1f))
                    Text("$mins 分钟", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = IntentColors.Accent, style = TextStyle(fontFeatureSettings = "tnum"))
                }
                Slider(
                    value = mins.toFloat(),
                    onValueChange = { mins = it.toInt() },
                    valueRange = 5f..180f,
                    colors = SliderDefaults.colors(thumbColor = IntentColors.Accent, activeTrackColor = IntentColors.Accent)
                )
            }
            MinimalTextField(value = note, onValueChange = { note = it }, placeholder = "笔记（选填）", singleLine = false, maxLines = 3)
            TactilePillButton(text = "保存", enabled = title.isNotBlank(), onClick = { onConfirm(title, author, domain, topic, mins, note) }, modifier = Modifier.fillMaxWidth())
        }
    }
}
