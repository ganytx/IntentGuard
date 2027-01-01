package com.intentguard.app.ui.constellation

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.LabelOff
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.OpenWith
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.material.icons.outlined.UnfoldMore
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intentguard.app.data.demo.DemoConstellationData
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.overlay.Haptics
import com.intentguard.app.service.ContentUrlHelper
import com.intentguard.app.ui.MainViewModel
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.components.MacSegmentedControl
import com.intentguard.app.ui.components.MacSurfaceCard
import com.intentguard.app.ui.components.MinimalTextField
import com.intentguard.app.ui.components.StatusBadgePill
import com.intentguard.app.ui.components.TactilePillButton
import com.intentguard.app.ui.guard.AttentionStatsBuilder
import com.intentguard.app.ui.guard.editorialColor
import com.intentguard.app.ui.theme.IntentColors
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class TimeRange(val label: String) {
    TODAY("今日"),
    WEEK("本周"),
    ALL("全部")
}

enum class SeaInteractionMode(val label: String) {
    ROTATE("旋转"),
    PAN("平移")
}

// Pure white architectural light theme for the 3D Memory Graph
private val MemorySkyCenter = Color(0xFFFFFFFF)
private val MemorySkyMid = Color(0xFFFFFFFF)
private val MemorySkyEdge = Color(0xFFFFFFFF)
private val MemoryDepthFog = Color(0xFFD5DAE3)
private val MemoryChromeBg = Color(0xFFFFFFFF)
private val MemoryHairline = Color(0xFFE5E7EB)

/**
 * 净流 · 3D 记忆图谱（v5.1）：
 * - 淡蓝色纯净画布（与净流整体蓝白色调统一，彻底零无意义背景噪点，严格 clipToBounds 零穿模）；
 * - 保留顶部「今日 / 本周 / 全部」与底部统计栏，支持一键折叠收起无关 UI 获更大视野；
 * - 纯色锐利星点 + 清晰明显的星间连边（手动连边高亮区分）；
 * - 完整支持：图内实时搜索定位、点击连边直接选中断开、点击节点管理/新增连线、初开与静置 5 秒缓缓自转。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConstellationScreen(
    viewModel: MainViewModel,
    initialDomainFilter: KnowledgeDomain? = null,
    onConsumeInitialDomain: () -> Unit = {}
) {
    val context = LocalContext.current

    val settings by viewModel.settings.collectAsState()
    val realRecords by viewModel.realRecords.collectAsState()
    val recentEvents by viewModel.recentEvents.collectAsState()
    val reflection by viewModel.dailyReflection.collectAsState()
    val isGeneratingReflection by viewModel.isGeneratingReflection.collectAsState()

    var timeRange by remember { mutableStateOf(TimeRange.ALL) }
    var focusedDomain by remember { mutableStateOf<KnowledgeDomain?>(initialDomainFilter) }
    var focusedTag by remember { mutableStateOf<String?>(null) }
    var interactionMode by remember { mutableStateOf(SeaInteractionMode.ROTATE) }
    var expandedClusterIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedStarId by remember { mutableStateOf<String?>(null) }
    var selectedEdge by remember { mutableStateOf<MemoryEdge?>(null) }
    var detailSheetStar by remember { mutableStateOf<MemoryStar?>(null) }
    var manageEdgesStar by remember { mutableStateOf<MemoryStar?>(null) }
    var showLabels by remember { mutableStateOf(true) }
    var showAddSheet by remember { mutableStateOf(false) }

    // Collapsible chrome (filters + bottom stats) & in-graph search
    var chromeCollapsed by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var currentCamDist by remember { mutableFloatStateOf(Camera3D().dist) }

    LaunchedEffect(initialDomainFilter) {
        if (initialDomainFilter != null) {
            focusedDomain = initialDomainFilter
            focusedTag = null
            timeRange = TimeRange.ALL
            onConsumeInitialDomain()
        }
    }

    val now = remember { System.currentTimeMillis() }
    val todayStart = remember { ConstellationLayoutEngine.startOfDayMs(now) }
    val weekStart = remember { todayStart - 6 * 24 * 3_600_000L }

    val usingDemo = settings.showDemoConstellation && realRecords.isEmpty()
    val baseRecords = remember(realRecords, usingDemo) {
        if (usingDemo) DemoConstellationData.sampleRecords(now) else realRecords
    }

    val timeFilteredRecords = remember(baseRecords, timeRange) {
        when (timeRange) {
            TimeRange.TODAY -> baseRecords.filter { it.createdAt >= todayStart }
            TimeRange.WEEK -> baseRecords.filter { it.createdAt >= weekStart }
            TimeRange.ALL -> baseRecords
        }
    }

    val presentDomains = remember(timeFilteredRecords) {
        timeFilteredRecords
            .map { LocalTopicClassifier.resolveDomain(it.domain, it.title, it.topicLabel, it.author, it.tagsJson) }
            .distinct()
            .sortedBy { it.ordinal }
    }

    val domainScopedRecords = remember(timeFilteredRecords, focusedDomain) {
        if (focusedDomain == null) timeFilteredRecords
        else timeFilteredRecords.filter {
            LocalTopicClassifier.resolveDomain(it.domain, it.title, it.topicLabel, it.author, it.tagsJson) == focusedDomain
        }
    }

    val availableTagCounts = remember(domainScopedRecords) {
        val freq = LinkedHashMap<String, Int>()
        for (rec in domainScopedRecords) {
            MemorySeaEngine.extractEffectiveTags(rec).forEach { t ->
                freq[t] = (freq[t] ?: 0) + 1
            }
        }
        freq.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
            .take(18)
    }

    LaunchedEffect(availableTagCounts) {
        if (focusedTag != null && availableTagCounts.none { it.first == focusedTag }) {
            focusedTag = null
        }
    }

    val visibleRecords = remember(domainScopedRecords, focusedTag) {
        val tag = focusedTag
        if (tag == null) domainScopedRecords
        else domainScopedRecords.filter { rec ->
            tag in MemorySeaEngine.extractEffectiveTags(rec)
        }
    }

    val scene = remember(visibleRecords, expandedClusterIds, settings.manualEdgeOverrides) {
        MemorySeaEngine.buildScene(
            records = visibleRecords,
            expandedClusterIds = expandedClusterIds,
            todayStartMs = todayStart,
            manualEdgeOverrides = settings.manualEdgeOverrides
        )
    }

    val searchMatchedStarIds = remember(scene, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) emptySet()
        else scene.stars.filter { MemorySeaEngine.matchesSearchQuery(it, q) }.map { it.id }.toSet()
    }

    val searchMatchedStars = remember(scene, searchMatchedStarIds) {
        if (searchMatchedStarIds.isEmpty()) emptyList()
        else scene.stars.filter { it.id in searchMatchedStarIds }
    }

    val clusterExpandProgress = remember { mutableStateMapOf<String, Float>() }
    val expandAnimatables = remember { HashMap<String, Animatable<Float, *>>() }
    LaunchedEffect(expandedClusterIds) {
        for (cid in expandedClusterIds) {
            if (cid !in clusterExpandProgress) {
                clusterExpandProgress[cid] = 0f
                val anim = Animatable(0f)
                expandAnimatables[cid] = anim
                launch {
                    anim.animateTo(
                        targetValue = 1f,
                        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessLow)
                    ) {
                        clusterExpandProgress[cid] = value
                    }
                }
            }
        }
        val stale = clusterExpandProgress.keys.filter { it !in expandedClusterIds }
        stale.forEach {
            clusterExpandProgress.remove(it)
            expandAnimatables.remove(it)
        }
    }

    LaunchedEffect(scene) {
        if (selectedStarId != null && scene.stars.none { it.id == selectedStarId }) {
            selectedStarId = null
        }
        val curEdge = selectedEdge
        if (curEdge != null && scene.edges.none {
                (it.fromId == curEdge.fromId && it.toId == curEdge.toId) ||
                    (it.fromId == curEdge.toId && it.toId == curEdge.fromId)
            }
        ) {
            selectedEdge = null
        }
    }

    val selectedStar = remember(scene, selectedStarId) {
        scene.stars.firstOrNull { it.id == selectedStarId }
    }

    val realBlockedEventsToday = remember(recentEvents, todayStart) {
        recentEvents.filter {
            it.createdAt >= todayStart && it.action == GuardEventAction.BLOCKED_SKIPPED.name
        }
    }
    val blockedCountDisplay = if (usingDemo) DemoConstellationData.sampleBlockedDustCategories.size else realBlockedEventsToday.size
    val totalSeconds = remember(visibleRecords) { visibleRecords.sumOf { it.durationSeconds } }
    var cameraResetToken by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MemoryChromeBg)
            .statusBarsPadding()
    ) {
        // 1. Clean Light-Blue Coordinated Top Bar (今日/本周/全部 + Search + Collapsible Filters)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MemoryChromeBg)
                .padding(horizontal = 16.dp, vertical = 8.dp)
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
                        text = "记忆",
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp,
                        color = IntentColors.InkPrimary
                    )
                    if (usingDemo) {
                        Spacer(Modifier.width(8.dp))
                        StatusBadgePill(
                            label = "示例",
                            dotColor = IntentColors.InkSecondary,
                            backgroundColor = Color(0xFFE6EFFB)
                        )
                    }
                }

                IconButton(
                    onClick = {
                        Haptics.tick(context)
                        searchOpen = !searchOpen
                        if (!searchOpen) searchQuery = ""
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (searchOpen) Icons.Outlined.Close else Icons.Outlined.Search,
                        contentDescription = "搜索",
                        tint = if (searchOpen || searchQuery.isNotBlank()) IntentColors.Accent else IntentColors.InkPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(
                    onClick = {
                        Haptics.tick(context)
                        chromeCollapsed = !chromeCollapsed
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (chromeCollapsed) Icons.Outlined.UnfoldMore else Icons.Outlined.UnfoldLess,
                        contentDescription = if (chromeCollapsed) "展开面板" else "收起面板",
                        tint = IntentColors.InkSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(
                    onClick = { showAddSheet = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "新增记录", tint = IntentColors.Accent, modifier = Modifier.size(22.dp))
                }
            }

            // Inline Search Box inside Graph
            AnimatedVisibility(
                visible = searchOpen,
                enter = fadeIn(tween(130)) + expandVertically(),
                exit = fadeOut(tween(100)) + shrinkVertically()
            ) {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MinimalTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = "搜索标题、标签、作者或笔记",
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        if (searchQuery.isNotBlank()) {
                            Text(
                                text = "${searchMatchedStars.size} 条",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (searchMatchedStars.isNotEmpty()) IntentColors.Accent else IntentColors.InkTertiary,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                        }
                    }
                    if (searchMatchedStars.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            searchMatchedStars.take(10).forEach { hit ->
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (selectedStarId == hit.id) IntentColors.Accent else Color.White)
                                        .border(0.5.dp, MemoryHairline, RoundedCornerShape(7.dp))
                                        .clickable {
                                            Haptics.tick(context)
                                            selectedEdge = null
                                            selectedStarId = hit.id
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(if (selectedStarId == hit.id) Color.White else hit.domain.editorialColor())
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        text = hit.title.take(14),
                                        fontSize = 11.5.sp,
                                        color = if (selectedStarId == hit.id) Color.White else IntentColors.InkPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible Time Range + Domain + Tag Filter Rows (keep 今日/本周/全部 intact & collapsible!)
            AnimatedVisibility(
                visible = !chromeCollapsed,
                enter = fadeIn(tween(140)) + expandVertically(),
                exit = fadeOut(tween(110)) + shrinkVertically()
            ) {
                Column {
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
                                text = if (usingDemo) "隐藏示例" else "示例",
                                fontSize = 12.5.sp,
                                color = IntentColors.Accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        Haptics.tick(context)
                                        viewModel.setShowDemoConstellation(!settings.showDemoConstellation)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }
                    }

                    val expandedAnchors = scene.clusterAnchors.filter { it.clusterId in expandedClusterIds }
                    if (presentDomains.size >= 2 || expandedAnchors.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            expandedAnchors.forEach { anchor ->
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(IntentColors.InkPrimary)
                                        .clickable {
                                            Haptics.tick(context)
                                            expandedClusterIds = expandedClusterIds - anchor.clusterId
                                            selectedStarId = null
                                        }
                                        .padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Outlined.UnfoldLess, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "收起 ${anchor.label} (${anchor.count})",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color.White,
                                        style = TextStyle(fontFeatureSettings = "tnum")
                                    )
                                }
                            }

                            if (presentDomains.size >= 2) {
                                LightFilterChip("全部", null, focusedDomain == null && focusedTag == null) {
                                    Haptics.tick(context)
                                    focusedDomain = null
                                    focusedTag = null
                                    selectedStarId = null
                                }
                                presentDomains.forEach { d ->
                                    LightFilterChip(d.displayName, d.editorialColor(), focusedDomain == d) {
                                        Haptics.tick(context)
                                        focusedDomain = if (focusedDomain == d) null else d
                                        focusedTag = null
                                        selectedStarId = null
                                    }
                                }
                            }
                        }
                    }

                    if (availableTagCounts.size >= 2) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            availableTagCounts.forEach { (tag, count) ->
                                val active = focusedTag == tag
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (active) IntentColors.Accent else Color.White)
                                        .border(
                                            width = 0.5.dp,
                                            color = if (active) Color.Transparent else MemoryHairline,
                                            shape = RoundedCornerShape(6.dp)
                                        )
                                        .clickable {
                                            Haptics.tick(context)
                                            focusedTag = if (active) null else tag
                                            selectedStarId = null
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "#$tag",
                                        fontSize = 11.5.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (active) Color.White else IntentColors.InkSecondary
                                    )
                                    if (count > 1) {
                                        Spacer(Modifier.width(3.dp))
                                        Text(
                                            text = "$count",
                                            fontSize = 10.5.sp,
                                            color = if (active) Color.White.copy(alpha = 0.82f) else IntentColors.InkTertiary,
                                            style = TextStyle(fontFeatureSettings = "tnum")
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = MemoryHairline)

        // 2. Pale-Blue Solid-Star 3D Viewport (strictly clipped to bounds — ZERO top-bar/bottom-bar bleed!)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
        ) {
            MemorySea3DCanvas(
                scene = scene,
                selectedStarId = selectedStarId,
                selectedEdge = selectedEdge,
                searchMatchedIds = searchMatchedStarIds,
                showLabels = showLabels,
                interactionMode = interactionMode,
                clusterExpandProgress = clusterExpandProgress,
                resetToken = cameraResetToken,
                pauseAutoOrbit = searchQuery.isNotBlank() || manageEdgesStar != null,
                onCameraDistChanged = { dist -> currentCamDist = dist },
                onTapStar = { star ->
                    Haptics.tick(context)
                    selectedEdge = null
                    if (star.isBigStar) {
                        expandedClusterIds = expandedClusterIds + star.clusterId
                        selectedStarId = null
                    } else if (selectedStarId == star.id) {
                        detailSheetStar = star
                    } else {
                        selectedStarId = star.id
                    }
                },
                onTapEdge = { edge ->
                    Haptics.tick(context)
                    selectedStarId = null
                    selectedEdge = edge
                },
                onTapEmpty = {
                    if (selectedStarId != null) selectedStarId = null
                    if (selectedEdge != null) selectedEdge = null
                },
                onStarDragStart = {
                    Haptics.tick(context)
                    selectedEdge = null
                },
                modifier = Modifier.fillMaxSize()
            )

            // Quiet, unobtrusive right-side compact tools (旋转/平移, 标签, 复位)
            if (visibleRecords.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 10.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CompactCanvasSidePill(
                        icon = if (interactionMode == SeaInteractionMode.ROTATE) {
                            Icons.AutoMirrored.Outlined.RotateRight
                        } else {
                            Icons.Outlined.OpenWith
                        },
                        label = interactionMode.label,
                        active = interactionMode == SeaInteractionMode.PAN,
                        onClick = {
                            Haptics.tick(context)
                            interactionMode = if (interactionMode == SeaInteractionMode.ROTATE) {
                                SeaInteractionMode.PAN
                            } else {
                                SeaInteractionMode.ROTATE
                            }
                        }
                    )
                    CompactCanvasSidePill(
                        icon = if (showLabels) Icons.AutoMirrored.Outlined.Label else Icons.AutoMirrored.Outlined.LabelOff,
                        label = "标签",
                        active = showLabels,
                        onClick = {
                            Haptics.tick(context)
                            showLabels = !showLabels
                        }
                    )
                    CompactCanvasSidePill(
                        icon = Icons.Outlined.Refresh,
                        label = "复位",
                        active = false,
                        onClick = {
                            Haptics.tick(context)
                            focusedDomain = null
                            focusedTag = null
                            selectedStarId = null
                            selectedEdge = null
                            searchQuery = ""
                            cameraResetToken++
                        }
                    )
                }
            }

            if (visibleRecords.isEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("暂无记忆", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkPrimary)
                    Spacer(Modifier.height(4.dp))
                    Text("在已守护应用中专注浏览，或点右上角 + 记一笔", fontSize = 13.sp, color = IntentColors.InkSecondary)
                }
            }

            // Bottom floating star card / edge disconnect card / subtle gesture hint
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                val activeOverlayState: Any? = selectedStar ?: selectedEdge
                AnimatedContent(
                    targetState = activeOverlayState,
                    transitionSpec = {
                        (fadeIn(tween(150)) + slideInVertically { it / 3 })
                            .togetherWith(fadeOut(tween(120)) + slideOutVertically { it / 3 })
                    },
                    label = "memoryFloatingOverlay"
                ) { state ->
                    when (state) {
                        is MemoryStar -> {
                            MemoryStarFloatingCard(
                                star = state,
                                canDelete = !usingDemo && state.primaryRecord != null && !state.isBigStar,
                                onOpenLink = {
                                    Haptics.tick(context)
                                    val rec = state.primaryRecord
                                    val opened = ContentUrlHelper.openContentUrl(
                                        context = context,
                                        sourceUrl = state.sourceUrl,
                                        sourceApp = rec?.sourceApp ?: state.sourceApp,
                                        title = rec?.title ?: state.title,
                                        author = rec?.author.orEmpty()
                                    )
                                    if (!opened) {
                                        Toast.makeText(context, "暂无可用跳转链接", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onFilterByTag = { tag ->
                                    Haptics.tick(context)
                                    focusedTag = tag
                                    selectedStarId = null
                                },
                                onDelete = {
                                    val ids = state.records.map { it.id }.filter { it > 0L }
                                    if (ids.isEmpty()) return@MemoryStarFloatingCard
                                    Haptics.tick(context)
                                    ids.forEach { viewModel.deleteRecord(it) }
                                    selectedStarId = null
                                    Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                                },
                                onManageEdges = {
                                    Haptics.tick(context)
                                    manageEdgesStar = state
                                },
                                onOpenDetail = {
                                    Haptics.tick(context)
                                    detailSheetStar = state
                                },
                                onCollapseCluster = if (state.expandedFromBigStar) {
                                    {
                                        Haptics.tick(context)
                                        expandedClusterIds = expandedClusterIds - state.clusterId
                                        selectedStarId = null
                                    }
                                } else null,
                                onClose = { selectedStarId = null }
                            )
                        }

                        is MemoryEdge -> {
                            val fromStar = scene.stars.firstOrNull { it.id == state.fromId }
                            val toStar = scene.stars.firstOrNull { it.id == state.toId }
                            if (fromStar != null && toStar != null) {
                                EdgeActionFloatingCard(
                                    fromStar = fromStar,
                                    toStar = toStar,
                                    isManual = state.isManual,
                                    onDisconnect = {
                                        Haptics.tick(context)
                                        viewModel.disconnectMemoryStars(fromStar.stableKey, toStar.stableKey)
                                        selectedEdge = null
                                        Toast.makeText(context, "已断开连线", Toast.LENGTH_SHORT).show()
                                    },
                                    onClose = { selectedEdge = null }
                                )
                            }
                        }

                        else -> {
                            if (visibleRecords.isNotEmpty()) {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val modeHint = if (interactionMode == SeaInteractionMode.ROTATE) "拖动旋转" else "拖动平移"
                                    val lodHint = if (showLabels && currentCamDist > MemorySeaEngine.LABEL_LOD_START_DIST) " · 放大看标题" else ""
                                    Text(
                                        text = "$modeHint · 双指缩放 · 点星/点边编辑连线$lodHint",
                                        fontSize = 11.sp,
                                        color = Color(0xFF64748B)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Collapsible Bottom Summary Strip (内容 / 专注 / 过滤 / 总结)
        AnimatedVisibility(
            visible = !chromeCollapsed,
            enter = fadeIn(tween(140)) + expandVertically(),
            exit = fadeOut(tween(110)) + shrinkVertically()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(thickness = 0.5.dp, color = MemoryHairline)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MetricItem("${scene.totalVideoCount}", "内容", Modifier.weight(1f))
                        MetricItem(AttentionStatsBuilder.formatCompactDuration(totalSeconds), "专注", Modifier.weight(1f))
                        MetricItem("$blockedCountDisplay", "过滤", Modifier.weight(1f))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFEAF2FC))
                                .clickable(enabled = !isGeneratingReflection && visibleRecords.isNotEmpty()) {
                                    Haptics.tick(context)
                                    viewModel.requestDailyReflection(visibleRecords, blockedCountDisplay)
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
        }
    }

    manageEdgesStar?.let { targetStar ->
        // Re-resolve live star in case edges changed while sheet is open
        val liveStar = scene.stars.firstOrNull { it.stableKey == targetStar.stableKey } ?: targetStar
        ManageStarEdgesSheet(
            star = liveStar,
            scene = scene,
            onConnect = { other ->
                Haptics.tick(context)
                viewModel.connectMemoryStars(liveStar.stableKey, other.stableKey)
            },
            onDisconnect = { other ->
                Haptics.tick(context)
                viewModel.disconnectMemoryStars(liveStar.stableKey, other.stableKey)
            },
            onDismiss = { manageEdgesStar = null }
        )
    }

    detailSheetStar?.let { star ->
        MemoryStarDetailSheet(
            star = star,
            isDemo = usingDemo,
            onDismiss = { detailSheetStar = null },
            onOpenManageEdges = {
                detailSheetStar = null
                manageEdgesStar = star
            },
            onSaveNote = { recId, note -> viewModel.updateRecordNote(recId, note) },
            onSaveUrl = { recId, url -> viewModel.updateRecordUrl(recId, url) },
            onDeleteRecord = { recId ->
                viewModel.deleteRecord(recId)
                detailSheetStar = null
                selectedStarId = null
            }
        )
    }

    if (showAddSheet) {
        AddAttentionRecordSheet(
            onDismiss = { showAddSheet = false },
            onConfirm = { title, author, domain, topic, mins, note, url, tagsRaw ->
                viewModel.addManualAttentionRecord(title, author, domain, topic, mins, note, url, tagsRaw)
                showAddSheet = false
            }
        )
    }
}

@Composable
private fun CompactCanvasSidePill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val bg = if (active) IntentColors.Accent else Color.White.copy(alpha = 0.88f)
    val fg = if (active) Color.White else Color(0xFF475569)
    val borderColor = if (active) Color.Transparent else MemoryHairline
    Row(
        modifier = Modifier
            .shadow(3.dp, RoundedCornerShape(9.dp), ambientColor = Color(0x140F172A), spotColor = Color(0x160F172A))
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(0.5.dp, borderColor, RoundedCornerShape(9.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = fg, modifier = Modifier.size(13.5.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = fg
        )
    }
}

@Composable
private fun LightFilterChip(label: String, dotColor: Color?, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (selected) IntentColors.Accent else Color.White)
            .border(0.5.dp, if (selected) Color.Transparent else MemoryHairline, RoundedCornerShape(7.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (selected) Color.White else dotColor)
            )
            Spacer(Modifier.width(5.dp))
        }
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
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = IntentColors.InkPrimary,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
        Text(text = label, fontSize = 11.5.sp, color = IntentColors.InkTertiary)
    }
}

@Composable
private fun EdgeActionFloatingCard(
    fromStar: MemoryStar,
    toStar: MemoryStar,
    isManual: Boolean,
    onDisconnect: () -> Unit,
    onClose: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(10.dp, RoundedCornerShape(14.dp), ambientColor = Color(0x160F172A), spotColor = Color(0x1A0F172A))
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(0.5.dp, MemoryHairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (isManual) "手动连线" else "关联连线",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = if (isManual) IntentColors.Accent else IntentColors.InkTertiary
            )
            Text(
                text = "${fromStar.title.take(14)}  —  ${toStar.title.take(14)}",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = IntentColors.InkPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(10.dp))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(IntentColors.MutedRoseSoft)
                .clickable { onDisconnect() }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.LinkOff, contentDescription = "断开连线", tint = IntentColors.MutedRose, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text("断开", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = IntentColors.MutedRose)
        }
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .clickable { onClose() },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = IntentColors.InkTertiary, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun MemoryStarFloatingCard(
    star: MemoryStar,
    canDelete: Boolean,
    onOpenLink: () -> Unit,
    onFilterByTag: (String) -> Unit,
    onDelete: () -> Unit,
    onManageEdges: () -> Unit,
    onOpenDetail: () -> Unit,
    onCollapseCluster: (() -> Unit)?,
    onClose: () -> Unit
) {
    val rec = star.primaryRecord
    val dateFmt = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }
    val domainColor = star.domain.editorialColor()
    val hasDirectLink = ContentUrlHelper.isExactContentUrl(star.sourceUrl) ||
        (star.sourceUrl.isNotBlank() && !ContentUrlHelper.isSearchFallbackUrl(star.sourceUrl))
    val canSearchFallback = !hasDirectLink &&
        (star.sourceApp.contains("bili", ignoreCase = true) || star.sourceApp.contains("知乎", ignoreCase = true))
    val openLabel = when {
        hasDirectLink && star.sourceApp.contains("知乎", ignoreCase = true) -> "打开原帖"
        hasDirectLink && star.sourceApp.contains("bili", ignoreCase = true) -> "打开视频"
        hasDirectLink -> "打开链接"
        else -> "搜同标题"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(10.dp, RoundedCornerShape(14.dp), ambientColor = Color(0x160F172A), spotColor = Color(0x1A0F172A))
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(0.5.dp, MemoryHairline, RoundedCornerShape(14.dp))
            .clickable { onOpenDetail() }
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(domainColor)
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = "${star.domain.displayName} · ${star.clusterLabel}",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = IntentColors.InkSecondary,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = AttentionStatsBuilder.formatCompactDuration(star.totalSeconds),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = IntentColors.InkPrimary,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = IntentColors.InkTertiary, modifier = Modifier.size(15.dp))
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = star.title,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 20.sp,
            color = IntentColors.InkPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        if (star.tags.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                star.tags.take(4).forEach { tag ->
                    Text(
                        text = "#$tag",
                        fontSize = 11.sp,
                        color = IntentColors.InkSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(0xFFEEF4FC))
                            .clickable { onFilterByTag(tag) }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }

        if (rec != null && rec.userNote.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = rec.userNote,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = IntentColors.InkSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val meta = buildString {
                val appTag = star.sourceApp.substringBefore(" ·").trim()
                if (appTag.isNotBlank() && appTag != "手动记录") append("$appTag · ")
                if (rec != null && rec.author.isNotBlank()) append("${rec.author} · ")
                append(dateFmt.format(Date(star.latestTimestamp)))
            }
            Text(
                text = meta,
                fontSize = 11.sp,
                color = IntentColors.InkTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFeatureSettings = "tnum"),
                modifier = Modifier.weight(1f)
            )

            Spacer(Modifier.width(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onCollapseCluster != null) {
                    Text(
                        text = "收起",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = IntentColors.InkSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(IntentColors.SurfaceField)
                            .clickable { onCollapseCluster() }
                            .padding(horizontal = 7.dp, vertical = 4.dp)
                    )
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFEAF2FC))
                        .clickable { onManageEdges() }
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Link, contentDescription = "连线", tint = IntentColors.Accent, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("连线", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = IntentColors.Accent)
                }
                if (canDelete) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(IntentColors.MutedRoseSoft)
                            .clickable { onDelete() }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除", tint = IntentColors.MutedRose, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(2.dp))
                        Text("删除", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = IntentColors.MutedRose)
                    }
                }
                if (hasDirectLink || canSearchFallback) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (hasDirectLink) IntentColors.Accent else IntentColors.SurfaceField)
                            .clickable { onOpenLink() }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            tint = if (hasDirectLink) Color.White else IntentColors.InkSecondary,
                            modifier = Modifier.size(11.5.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = openLabel,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (hasDirectLink) Color.White else IntentColors.InkSecondary
                        )
                    }
                }
                Text(
                    text = "详情",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = IntentColors.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(IntentColors.AccentSoft)
                        .clickable { onOpenDetail() }
                        .padding(horizontal = 7.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * 淡蓝色 3D 记忆星图 Canvas（v5.2）：
 * - 还原 v4.8 经典星图视觉：空气透视远淡近深、大星双环呼吸光圈、前景白雾隔边、纤细建筑感连线；
 * - 保留淡蓝渐变底色（零背景噪点）、点击连边断开、手动增删连线、图内搜索高亮与 5 秒静置缓缓自转。
 */
@Composable
private fun MemorySea3DCanvas(
    scene: MemorySeaScene,
    selectedStarId: String?,
    selectedEdge: MemoryEdge?,
    searchMatchedIds: Set<String>,
    showLabels: Boolean,
    interactionMode: SeaInteractionMode,
    clusterExpandProgress: Map<String, Float>,
    resetToken: Int,
    pauseAutoOrbit: Boolean,
    onCameraDistChanged: (Float) -> Unit,
    onTapStar: (MemoryStar) -> Unit,
    onTapEdge: (MemoryEdge) -> Unit,
    onTapEmpty: () -> Unit,
    onStarDragStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    var cam by remember { mutableStateOf(Camera3D()) }
    var velYaw by remember { mutableFloatStateOf(0f) }
    var velPitch by remember { mutableFloatStateOf(0f) }
    var velPanX by remember { mutableFloatStateOf(0f) }
    var velPanY by remember { mutableFloatStateOf(0f) }
    var canvasWidthPx by remember { mutableFloatStateOf(0f) }
    var canvasHeightPx by remember { mutableFloatStateOf(0f) }

    var lastInteractionMs by remember { mutableLongStateOf(0L) }
    var isPointerDown by remember { mutableStateOf(false) }
    var autoOrbitBlend by remember { mutableFloatStateOf(0f) }

    val dragOffsets = remember { mutableStateMapOf<String, Vec3>() }
    var activeDragStarId by remember { mutableStateOf<String?>(null) }
    var animTimeSec by remember { mutableFloatStateOf(0f) }
    var lastEmptyTapMs by remember { mutableLongStateOf(0L) }

    val framing = remember(scene, canvasWidthPx, canvasHeightPx) {
        MemorySeaEngine.computeAdaptiveCameraFraming(
            stars = scene.stars,
            viewportW = if (canvasWidthPx > 0f) canvasWidthPx else 1080f,
            viewportH = if (canvasHeightPx > 0f) canvasHeightPx else 1600f
        )
    }
    val starScopeKey = remember(scene.stars) {
        scene.stars.map { it.id }.sorted().joinToString("|")
    }

    val lastProjected = remember { HashMap<String, ProjectedStar>() }
    val latestScene = remember { mutableStateOf(scene) }.apply { value = scene }
    val latestCam = remember { mutableStateOf(cam) }.apply { value = cam }
    val latestFraming = remember { mutableStateOf(framing) }.apply { value = framing }
    val latestMode = remember { mutableStateOf(interactionMode) }.apply { value = interactionMode }
    val latestPauseAuto = remember { mutableStateOf(pauseAutoOrbit) }.apply { value = pauseAutoOrbit }

    val adjacency = remember(scene) {
        val m = HashMap<String, MutableSet<String>>()
        scene.edges.forEach { e ->
            m.getOrPut(e.fromId) { mutableSetOf() }.add(e.toId)
            m.getOrPut(e.toId) { mutableSetOf() }.add(e.fromId)
        }
        m
    }

    // Automatically fit initial camera distance to the real 3D bounding sphere whenever the visible star set or layout changes
    val canvasMeasured = canvasWidthPx > 0f && canvasHeightPx > 0f
    LaunchedEffect(starScopeKey, canvasMeasured) {
        if (canvasMeasured && scene.stars.isNotEmpty()) {
            velYaw = 0f
            velPitch = 0f
            velPanX = 0f
            velPanY = 0f
            cam = cam.copy(
                dist = framing.idealDist,
                panX = 0f,
                panY = 0f
            )
        }
    }

    LaunchedEffect(cam.dist) {
        onCameraDistChanged(cam.dist)
    }

    LaunchedEffect(resetToken) {
        if (resetToken > 0) {
            velYaw = 0f
            velPitch = 0f
            velPanX = 0f
            velPanY = 0f
            dragOffsets.clear()
            cam = Camera3D(dist = latestFraming.value.idealDist)
            lastInteractionMs = SystemClock.uptimeMillis()
        }
    }

    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                val dt = if (lastNanos == 0L) 0.016f else ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.004f, 0.033f)
                lastNanos = frameNanos
                animTimeSec += dt

                val hasRotVel = abs(velYaw) > 0.0004f || abs(velPitch) > 0.0004f
                val hasPanVel = abs(velPanX) > 0.25f || abs(velPanY) > 0.25f
                val hasInertia = hasRotVel || hasPanVel

                val nowUptime = SystemClock.uptimeMillis()
                val allowAutoOrbit = !latestPauseAuto.value && MemorySeaEngine.shouldAutoOrbit(
                    nowMs = nowUptime,
                    lastInteractionMs = lastInteractionMs,
                    isPointerDown = isPointerDown || activeDragStarId != null,
                    hasInertia = hasInertia
                )

                val targetBlend = if (allowAutoOrbit) 1f else 0f
                val blendRate = if (allowAutoOrbit) 0.75f else 5.5f
                autoOrbitBlend = (autoOrbitBlend + (targetBlend - autoOrbitBlend) * (dt * blendRate).coerceAtMost(1f))
                    .coerceIn(0f, 1f)

                if (hasInertia) {
                    val panLimit = max(2400f, latestFraming.value.idealDist * 2.5f)
                    cam = cam.copy(
                        yaw = cam.yaw + velYaw,
                        pitch = (cam.pitch + velPitch).coerceIn(-1.35f, 1.35f),
                        panX = (cam.panX + velPanX).coerceIn(-panLimit, panLimit),
                        panY = (cam.panY + velPanY).coerceIn(-panLimit, panLimit)
                    )
                    velYaw *= 0.91f
                    velPitch *= 0.91f
                    velPanX *= 0.87f
                    velPanY *= 0.87f
                    if (abs(velYaw) < 0.0004f) velYaw = 0f
                    if (abs(velPitch) < 0.0004f) velPitch = 0f
                    if (abs(velPanX) < 0.25f) velPanX = 0f
                    if (abs(velPanY) < 0.25f) velPanY = 0f
                } else if (autoOrbitBlend > 0.004f) {
                    val dYaw = MemorySeaEngine.AUTO_ORBIT_YAW_RAD_PER_SEC * dt * autoOrbitBlend
                    cam = cam.copy(yaw = cam.yaw + dYaw)
                }
            }
        }
    }

    val labelPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }
    val bigCountPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
    }
    val clusterTitlePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    Canvas(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { sz ->
                canvasWidthPx = sz.width.toFloat()
                canvasHeightPx = sz.height.toFloat()
            }
            .pointerInput(scene) {
                val touchSlop = viewConfiguration.touchSlop
                val edgeHitRadiusPx = 16.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    val curScene = latestScene.value

                    isPointerDown = true
                    lastInteractionMs = SystemClock.uptimeMillis()
                    velYaw = 0f
                    velPitch = 0f
                    velPanX = 0f
                    velPanY = 0f

                    val hitStar = curScene.stars
                        .mapNotNull { s -> lastProjected[s.id]?.let { p -> s to p } }
                        .filter { (s, p) ->
                            val visualR = max(6f, s.baseRadius * p.scaleFactor * 1.65f)
                            val hitR = max(visualR + 18.dp.toPx(), if (s.isBigStar) 34.dp.toPx() else 26.dp.toPx())
                            hypot(p.screenX - downPos.x, p.screenY - downPos.y) <= hitR
                        }
                        .minByOrNull { (_, p) -> p.depth }
                        ?.first

                    var moved = false
                    var multiTouch = false
                    var draggingStar = false
                    var lastSinglePos = downPos
                    var lastDx = 0f
                    var lastDy = 0f

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            lastInteractionMs = SystemClock.uptimeMillis()

                            if (pressed.size >= 2) {
                                multiTouch = true
                                if (draggingStar) {
                                    draggingStar = false
                                    activeDragStarId = null
                                }
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (zoomChange != 1f || panChange != Offset.Zero) {
                                    moved = true
                                    val c = latestCam.value
                                    val f = latestFraming.value
                                    val panLimit = max(2400f, f.idealDist * 2.5f)
                                    val nextDist = (c.dist / zoomChange).coerceIn(f.minDist, f.maxDist)
                                    cam = c.copy(
                                        dist = nextDist,
                                        panX = (c.panX + panChange.x).coerceIn(-panLimit, panLimit),
                                        panY = (c.panY + panChange.y).coerceIn(-panLimit, panLimit)
                                    )
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            } else if (!multiTouch) {
                                val ch = pressed.first()
                                val pos = ch.position
                                val totalDist = hypot(pos.x - downPos.x, pos.y - downPos.y)
                                if (!moved && totalDist > touchSlop) {
                                    moved = true
                                    if (hitStar != null) {
                                        draggingStar = true
                                        activeDragStarId = hitStar.id
                                        onStarDragStart()
                                    }
                                }
                                if (moved) {
                                    val dx = pos.x - lastSinglePos.x
                                    val dy = pos.y - lastSinglePos.y
                                    lastSinglePos = pos
                                    lastDx = dx
                                    lastDy = dy

                                    if (draggingStar && hitStar != null) {
                                        val proj = lastProjected[hitStar.id]
                                        val f = proj?.scaleFactor ?: 1f
                                        val delta3d = MemorySeaEngine.screenDeltaToWorldDelta(dx, dy, f, latestCam.value)
                                        val curOff = dragOffsets[hitStar.id] ?: Vec3(0f, 0f, 0f)
                                        dragOffsets[hitStar.id] = Vec3(
                                            (curOff.x + delta3d.x).coerceIn(-360f, 360f),
                                            (curOff.y + delta3d.y).coerceIn(-360f, 360f),
                                            (curOff.z + delta3d.z).coerceIn(-360f, 360f)
                                        )
                                        val neighbors = adjacency[hitStar.id].orEmpty()
                                        for (nid in neighbors) {
                                            val nOff = dragOffsets[nid] ?: Vec3(0f, 0f, 0f)
                                            dragOffsets[nid] = Vec3(
                                                (nOff.x + delta3d.x * 0.18f).coerceIn(-320f, 320f),
                                                (nOff.y + delta3d.y * 0.18f).coerceIn(-320f, 320f),
                                                (nOff.z + delta3d.z * 0.18f).coerceIn(-320f, 320f)
                                            )
                                        }
                                    } else if (latestMode.value == SeaInteractionMode.PAN) {
                                        val c = latestCam.value
                                        val panLimit = max(2400f, latestFraming.value.idealDist * 2.5f)
                                        cam = c.copy(
                                            panX = (c.panX + dx).coerceIn(-panLimit, panLimit),
                                            panY = (c.panY + dy).coerceIn(-panLimit, panLimit)
                                        )
                                    } else {
                                        val c = latestCam.value
                                        val dYaw = dx * 0.0055f
                                        val dPitch = dy * 0.0055f
                                        cam = c.copy(
                                            yaw = c.yaw + dYaw,
                                            pitch = (c.pitch + dPitch).coerceIn(-1.35f, 1.35f)
                                        )
                                    }
                                    ch.consume()
                                }
                            }
                        }
                    } finally {
                        isPointerDown = false
                        lastInteractionMs = SystemClock.uptimeMillis()
                    }

                    if (draggingStar) {
                        activeDragStarId = null
                    } else if (moved && !multiTouch) {
                        if (latestMode.value == SeaInteractionMode.PAN) {
                            velPanX = lastDx.coerceIn(-48f, 48f)
                            velPanY = lastDy.coerceIn(-48f, 48f)
                        } else {
                            velYaw = (lastDx * 0.0055f).coerceIn(-0.08f, 0.08f)
                            velPitch = (lastDy * 0.0055f).coerceIn(-0.06f, 0.06f)
                        }
                    } else if (!moved && !multiTouch) {
                        if (hitStar != null) {
                            onTapStar(hitStar)
                        } else {
                            // Hit-test visible edges so user can tap any edge directly to select & disconnect!
                            var bestEdge: MemoryEdge? = null
                            var bestDist = edgeHitRadiusPx
                            for (e in curScene.edges) {
                                val pa = lastProjected[e.fromId] ?: continue
                                val pb = lastProjected[e.toId] ?: continue
                                val d = MemorySeaEngine.distancePointToSegment(
                                    downPos.x, downPos.y,
                                    pa.screenX, pa.screenY,
                                    pb.screenX, pb.screenY
                                )
                                if (d < bestDist) {
                                    bestDist = d
                                    bestEdge = e
                                }
                            }
                            if (bestEdge != null) {
                                onTapEdge(bestEdge)
                            } else {
                                val nowTap = System.currentTimeMillis()
                                if (nowTap - lastEmptyTapMs < 280L) {
                                    lastEmptyTapMs = 0L
                                    velYaw = 0f
                                    velPitch = 0f
                                    velPanX = 0f
                                    velPanY = 0f
                                    dragOffsets.clear()
                                    cam = Camera3D(dist = latestFraming.value.idealDist)
                                } else {
                                    lastEmptyTapMs = nowTap
                                    onTapEmpty()
                                }
                            }
                        }
                    }
                }
            }
    ) {
        val w = size.width
        val h = size.height
        val t = animTimeSec
        val curCam = cam

        // 1. Clean Pure White Canvas (zero fake decorative background dots!)
        drawRect(color = MemorySkyCenter)

        if (scene.stars.isEmpty()) return@Canvas

        // 2. Project all real memory stars in true 3D (exact v4.8 breathing drift + Big-Star blossom + drag offsets)
        lastProjected.clear()
        val starById = HashMap<String, MemoryStar>(scene.stars.size * 2)

        for (star in scene.stars) {
            starById[star.id] = star
            val expandT = if (star.expandedFromBigStar) {
                (clusterExpandProgress[star.clusterId] ?: 1f).coerceIn(0f, 1f)
            } else 1f
            val baseX = star.clusterCenter.x + (star.x - star.clusterCenter.x) * expandT
            val baseY = star.clusterCenter.y + (star.y - star.clusterCenter.y) * expandT
            val baseZ = star.clusterCenter.z + (star.z - star.clusterCenter.z) * expandT

            val drag = dragOffsets[star.id]
            val driftScale = if (activeDragStarId == star.id) 0f else 1f
            val wx = baseX + (drag?.x ?: 0f) + sin(t / 3.2f + star.phase) * 5.5f * driftScale
            val wy = baseY + (drag?.y ?: 0f) + cos(t / 4.1f + star.phase) * 4.2f * driftScale
            val wz = baseZ + (drag?.z ?: 0f) + sin(t / 2.7f + star.phase * 1.3f) * 5.5f * driftScale

            lastProjected[star.id] = MemorySeaEngine.project(wx, wy, wz, curCam, w, h)
        }

        val activeFocusId = activeDragStarId ?: selectedStarId
        val activeNeighbors = if (activeFocusId != null) adjacency[activeFocusId].orEmpty() else emptySet()
        val hasSearchFilter = searchMatchedIds.isNotEmpty()
        val selectedEdgeEndpoints = if (selectedEdge != null) setOf(selectedEdge.fromId, selectedEdge.toId) else emptySet()

        // 3. Draw 3D depth-faded similarity edges (restored to v4.8 delicate architectural hairlines, plus tap-select & manual-edge highlight)
        for (edge in scene.edges) {
            val a = lastProjected[edge.fromId] ?: continue
            val b = lastProjected[edge.toId] ?: continue
            val isSelectedEdge = selectedEdge != null &&
                ((edge.fromId == selectedEdge.fromId && edge.toId == selectedEdge.toId) ||
                    (edge.fromId == selectedEdge.toId && edge.toId == selectedEdge.fromId))
            val touchesFocus = activeFocusId != null && (edge.fromId == activeFocusId || edge.toId == activeFocusId)
            val touchesSearch = hasSearchFilter && (edge.fromId in searchMatchedIds || edge.toId in searchMatchedIds)
            val near = (a.scaleFactor + b.scaleFactor) * 0.5f

            val baseAlpha = min(0.36f, (0.04f + edge.score * 0.16f) * near * 1.35f)
            val color = when {
                isSelectedEdge -> IntentColors.MutedRose.copy(alpha = 0.88f)
                touchesFocus -> {
                    val focusStar = starById[activeFocusId]
                    (focusStar?.domain?.editorialColor() ?: IntentColors.Accent).copy(alpha = 0.58f)
                }
                hasSearchFilter && !touchesSearch -> Color(0xFF94A3B8).copy(alpha = baseAlpha * 0.30f)
                activeFocusId != null -> Color(0xFF94A3B8).copy(alpha = baseAlpha * 0.35f)
                selectedEdge != null -> Color(0xFF94A3B8).copy(alpha = baseAlpha * 0.35f)
                edge.isManual -> IntentColors.Accent.copy(alpha = min(0.54f, baseAlpha * 1.45f).coerceAtLeast(0.24f))
                edge.isSameTopic -> Color(0xFF475569).copy(alpha = baseAlpha)
                else -> Color(0xFF94A3B8).copy(alpha = baseAlpha * 0.72f)
            }
            val strokeW = when {
                isSelectedEdge -> 2.4.dp.toPx()
                touchesFocus -> 1.4.dp.toPx()
                edge.isManual -> 1.15.dp.toPx()
                else -> 0.85.dp.toPx()
            }
            drawLine(
                color = color,
                start = Offset(a.screenX, a.screenY),
                end = Offset(b.screenX, b.screenY),
                strokeWidth = strokeW,
                cap = StrokeCap.Round
            )
        }

        // Subtle cluster centroid labels for expanded clusters (v4.8)
        val expandedGroups = HashMap<String, Triple<Float, Float, Int>>()
        val expandedNear = HashMap<String, Float>()
        for (star in scene.stars) {
            if (!star.expandedFromBigStar) continue
            val p = lastProjected[star.id] ?: continue
            val prev = expandedGroups[star.clusterId] ?: Triple(0f, 0f, 0)
            expandedGroups[star.clusterId] = Triple(prev.first + p.screenX, prev.second + p.screenY, prev.third + 1)
            expandedNear[star.clusterId] = max(expandedNear[star.clusterId] ?: 0f, p.scaleFactor)
        }
        clusterTitlePaint.textSize = 12.sp.toPx()
        for (anchor in scene.clusterAnchors) {
            val acc = expandedGroups[anchor.clusterId] ?: continue
            if (acc.third < 4) continue
            val near = expandedNear[anchor.clusterId] ?: 0.8f
            val alpha = (0.38f * min(1f, near * 1.2f)).coerceIn(0.12f, 0.48f)
            clusterTitlePaint.color = Color(0xFF475569).copy(alpha = alpha).toArgb()
            drawContext.canvas.nativeCanvas.drawText(
                "${anchor.label} · ${anchor.count}",
                acc.first / acc.third,
                acc.second / acc.third,
                clusterTitlePaint
            )
        }

        // 4. Far -> Near Painter's Algorithm Depth Sorting (exact v4.8 aerial perspective & sculptural stars)
        val sortedFarToNear = scene.stars.sortedByDescending { lastProjected[it.id]?.depth ?: 0f }
        for (star in sortedFarToNear) {
            val p = lastProjected[star.id] ?: continue
            val center = Offset(p.screenX, p.screenY)
            val isSelected = star.id == activeFocusId
            val isNeighbor = star.id in activeNeighbors
            val isEdgeEndpoint = star.id in selectedEdgeEndpoints
            val isSearchHit = star.id in searchMatchedIds
            val isHighlighted = isSelected || isSearchHit || isEdgeEndpoint
            val isDimmed = (activeFocusId != null && !isSelected && !isNeighbor) ||
                (hasSearchFilter && !isSearchHit && !isSelected) ||
                (selectedEdge != null && !isEdgeEndpoint)

            val depthClarity = ((p.scaleFactor - 0.38f) / 0.82f).coerceIn(0f, 1f)
            val baseColor = star.domain.editorialColor()
            // v4.8 aerial perspective adapted seamlessly to the pale-blue canvas
            val aerialColor = lerp(MemoryDepthFog, baseColor, if (isHighlighted) 1f else (0.28f + depthClarity * 0.72f))
            val alpha = when {
                isHighlighted -> 1f
                isDimmed -> 0.22f
                else -> (0.35f + depthClarity * 0.65f).coerceIn(0.28f, 1f)
            }

            val rawR = star.baseRadius * p.scaleFactor * 1.65f * (if (isSelected || isSearchHit) 1.22f else 1f)
            val drawR = if (star.isBigStar) {
                rawR.coerceIn(5.dp.toPx(), 54.dp.toPx())
            } else {
                rawR.coerceIn(1.4.dp.toPx(), 26.dp.toPx())
            }

            if (star.isBigStar) {
                // Big Star (>10 merged videos): v4.8 sculptural concentric architectural halo + crisp count inside
                val breath = 1f + 0.045f * sin(t * 1.8f + star.phase)
                val ringTint = if (isEdgeEndpoint) IntentColors.MutedRose else baseColor
                drawCircle(
                    color = ringTint.copy(alpha = 0.09f * alpha),
                    radius = drawR * 1.95f * breath,
                    center = center
                )
                drawCircle(
                    color = ringTint.copy(alpha = (if (isHighlighted) 0.62f else 0.36f) * alpha),
                    radius = drawR * 1.38f * breath,
                    center = center,
                    style = Stroke(width = if (isHighlighted) 1.3.dp.toPx() else 1.dp.toPx())
                )
                drawCircle(
                    color = MemorySkyMid,
                    radius = drawR + 2.dp.toPx(),
                    center = center
                )
                drawCircle(
                    color = aerialColor.copy(alpha = alpha),
                    radius = drawR,
                    center = center
                )
                if (drawR >= 11.dp.toPx()) {
                    bigCountPaint.textSize = (drawR * 0.76f).coerceIn(9.5.sp.toPx(), 15.sp.toPx())
                    bigCountPaint.color = Color.White.copy(alpha = (0.95f * alpha).coerceIn(0f, 1f)).toArgb()
                    val baseY = center.y - (bigCountPaint.descent() + bigCountPaint.ascent()) * 0.5f
                    drawContext.canvas.nativeCanvas.drawText("${star.mergedCount}", center.x, baseY, bigCountPaint)
                }
            } else {
                // Single Video Star: v4.8 clean separation halo + pure solid perspective circle
                if (isHighlighted) {
                    val ringColor = if (isEdgeEndpoint) IntentColors.MutedRose else baseColor
                    val ringPulse = 1f + 0.10f * sin(t * 3.2f)
                    drawCircle(
                        color = ringColor.copy(alpha = 0.14f),
                        radius = drawR * 2.8f,
                        center = center
                    )
                    drawCircle(
                        color = ringColor.copy(alpha = 0.58f),
                        radius = drawR * 1.85f * ringPulse,
                        center = center,
                        style = Stroke(width = 1.15.dp.toPx())
                    )
                }
                if (depthClarity > 0.35f || isHighlighted) {
                    drawCircle(
                        color = MemorySkyMid.copy(alpha = 0.85f),
                        radius = drawR + 1.4.dp.toPx(),
                        center = center
                    )
                }
                drawCircle(
                    color = aerialColor.copy(alpha = alpha),
                    radius = drawR,
                    center = center
                )
                // Crisp pinpoint dot for videos carrying user notes
                if (star.hasNote && !isDimmed && drawR >= 4.dp.toPx()) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.92f),
                        radius = drawR * 0.36f,
                        center = center
                    )
                }
            }
        }

        // 5. Continuous Per-Star Perspective-Scale LOD + True Pixel AABB Bounding-Box Collision (v4.8 typography + search/edge focus)
        if (showLabels || hasSearchFilter || activeFocusId != null || selectedEdge != null) {
            val budget = MemorySeaEngine.computeLabelBudget(curCam)
            val ranked = scene.stars
                .mapNotNull { s ->
                    val p = lastProjected[s.id] ?: return@mapNotNull null
                    val forceShow = s.id == activeFocusId || s.id in searchMatchedIds || s.id in selectedEdgeEndpoints
                    val alpha = if (forceShow) 0.96f else if (!showLabels) 0f else {
                        MemorySeaEngine.computeLabelVisibilityAlpha(
                            star = s,
                            projected = p,
                            cam = curCam,
                            isFocused = false,
                            isNeighborOfFocus = s.id in activeNeighbors
                        )
                    }
                    if (alpha <= 0.02f) null else Triple(s, p, alpha)
                }
                .sortedByDescending { (s, p, _) ->
                    val hotBonus = when {
                        s.id == activeFocusId -> 120f
                        s.id in searchMatchedIds -> 90f
                        s.id in selectedEdgeEndpoints -> 80f
                        s.isBigStar -> 40f
                        s.id in activeNeighbors -> 20f
                        else -> 0f
                    }
                    hotBonus + p.scaleFactor * 12f + s.baseRadius * 0.9f
                }

            val padX = 15.dp.toPx()
            val padY = 11.dp.toPx()
            val placedBoxes = ArrayList<RectF>(budget + 6)
            var drawnCount = 0

            for ((star, p, lodAlpha) in ranked) {
                val hot = star.id == activeFocusId || star.id in searchMatchedIds || star.id in selectedEdgeEndpoints || star.isBigStar
                val isNeighbor = star.id in activeNeighbors
                if (activeFocusId != null && !hot && !isNeighbor) continue
                if (hasSearchFilter && !hot) continue
                if (!hot && drawnCount >= budget) break

                val drawR = if (star.isBigStar) {
                    (star.baseRadius * p.scaleFactor * 1.65f).coerceIn(5.dp.toPx(), 54.dp.toPx())
                } else {
                    (star.baseRadius * p.scaleFactor * 1.65f).coerceIn(1.4.dp.toPx(), 26.dp.toPx())
                }
                val label = MemorySeaEngine.computeVisibleLabelText(
                    star = star,
                    projected = p,
                    cam = curCam,
                    isFocused = star.id == activeFocusId || star.id in searchMatchedIds
                )

                labelPaint.textSize = if (hot) 11.5.sp.toPx() else 10.5.sp.toPx()
                labelPaint.typeface = Typeface.create("sans-serif", if (hot) Typeface.BOLD else Typeface.NORMAL)

                val lxBase = p.screenX + drawR + 6.dp.toPx()
                val availRight = (w - 10.dp.toPx() - lxBase).coerceAtLeast(0f)
                val maxLineW = availRight.coerceIn(84.dp.toPx(), 186.dp.toPx())
                val lines = wrapLabelLines(label, labelPaint, maxLineW, maxLines = if (label.length > 16) 3 else 1)
                if (lines.isEmpty()) continue
                val blockW = lines.maxOf { labelPaint.measureText(it) }
                val drawLeftOfStar = lxBase + blockW > w - 8.dp.toPx() && (p.screenX - drawR - 6.dp.toPx() - blockW) >= 8.dp.toPx()
                val lx = if (drawLeftOfStar) p.screenX - drawR - 6.dp.toPx() - blockW else lxBase
                val lineHeight = labelPaint.textSize * 1.28f
                val firstBaselineY = p.screenY + 3.5.dp.toPx() - ((lines.size - 1) * lineHeight * 0.5f)
                val boxTop = firstBaselineY - labelPaint.textSize
                val boxBottom = firstBaselineY + (lines.size - 1) * lineHeight + 3.dp.toPx()

                if (lx < 6f || lx + blockW > w - 6f || boxTop < 8f || boxBottom > h - 22f) continue

                val candidateBox = RectF(lx - padX * 0.5f, boxTop - padY * 0.5f, lx + blockW + padX * 0.5f, boxBottom + padY * 0.5f)
                val collides = placedBoxes.any { existing -> RectF.intersects(existing, candidateBox) }
                if (!hot && collides) continue
                placedBoxes.add(candidateBox)
                drawnCount++

                val textColor = when {
                    hot -> Color(0xFF111827).copy(alpha = lodAlpha.coerceIn(0f, 0.96f))
                    isNeighbor -> Color(0xFF334155).copy(alpha = lodAlpha.coerceIn(0f, 0.88f))
                    else -> Color(0xFF475569).copy(alpha = lodAlpha.coerceIn(0f, 0.88f))
                }
                labelPaint.color = textColor.toArgb()

                if (hot) {
                    val tickX = if (drawLeftOfStar) lx + blockW + 3.dp.toPx() else lx - 3.dp.toPx()
                    drawLine(
                        color = star.domain.editorialColor().copy(alpha = 0.65f * lodAlpha),
                        start = Offset(tickX, firstBaselineY - 9.dp.toPx()),
                        end = Offset(tickX, firstBaselineY + (lines.size - 1) * lineHeight + 1.5.dp.toPx()),
                        strokeWidth = 1.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
                lines.forEachIndexed { lineIdx, lineText ->
                    drawContext.canvas.nativeCanvas.drawText(lineText, lx, firstBaselineY + lineIdx * lineHeight, labelPaint)
                }
            }
        }
    }
}

private fun wrapLabelLines(
    text: String,
    paint: Paint,
    maxLineWidthPx: Float,
    maxLines: Int
): List<String> {
    if (text.isBlank()) return emptyList()
    if (maxLines <= 1 || paint.measureText(text) <= maxLineWidthPx) return listOf(text)

    val out = ArrayList<String>(maxLines)
    var start = 0
    while (start < text.length && out.size < maxLines) {
        val remaining = text.substring(start)
        val count = paint.breakText(remaining, true, maxLineWidthPx, null).coerceAtLeast(1)
        if (out.size == maxLines - 1 && start + count < text.length) {
            val clipped = remaining.take((count - 1).coerceAtLeast(1)) + "…"
            out.add(clipped)
            break
        } else {
            out.add(remaining.substring(0, count))
            start += count
        }
    }
    return out
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManageStarEdgesSheet(
    star: MemoryStar,
    scene: MemorySeaScene,
    onConnect: (MemoryStar) -> Unit,
    onDisconnect: (MemoryStar) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var filterText by remember { mutableStateOf("") }

    val connectedIds = remember(scene, star.id) {
        val ids = LinkedHashSet<String>()
        scene.edges.forEach { e ->
            if (e.fromId == star.id) ids.add(e.toId)
            else if (e.toId == star.id) ids.add(e.fromId)
        }
        ids
    }
    val connectedStars = remember(scene, connectedIds) {
        scene.stars.filter { it.id in connectedIds }
    }
    val candidateStars = remember(scene, connectedIds, star.id, filterText) {
        val others = scene.stars.filter { it.id != star.id && it.id !in connectedIds }
        if (filterText.isBlank()) others
        else others.filter { MemorySeaEngine.matchesSearchQuery(it, filterText) }
    }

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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(star.domain.editorialColor())
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "管理连线",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = IntentColors.InkPrimary
                )
            }
            Text(
                text = star.title,
                fontSize = 13.5.sp,
                color = IntentColors.InkSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            // Current connections
            Text(
                text = "已连线 (${connectedStars.size})",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = IntentColors.InkSecondary,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
            if (connectedStars.isEmpty()) {
                Text("当前暂无连线，可在下方添加", fontSize = 12.5.sp, color = IntentColors.InkTertiary)
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 170.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(connectedStars, key = { it.id }) { target ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White)
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(target.domain.editorialColor())
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = target.title,
                                fontSize = 13.5.sp,
                                color = IntentColors.InkPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "断开",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = IntentColors.MutedRose,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(IntentColors.MutedRoseSoft)
                                    .clickable { onDisconnect(target) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            HairlineDivider()

            Text(
                text = "添加新连线",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = IntentColors.InkSecondary
            )
            MinimalTextField(
                value = filterText,
                onValueChange = { filterText = it },
                placeholder = "筛选要连接的记忆节点",
                singleLine = true
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(candidateStars.take(30), key = { it.id }) { cand ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White)
                            .clickable { onConnect(cand) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(cand.domain.editorialColor())
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = cand.title,
                                fontSize = 13.5.sp,
                                color = IntentColors.InkPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${cand.domain.displayName} · ${cand.clusterLabel}",
                                fontSize = 11.sp,
                                color = IntentColors.InkTertiary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "+ 连线",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = IntentColors.Accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(IntentColors.AccentSoft)
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemoryStarDetailSheet(
    star: MemoryStar,
    isDemo: Boolean,
    onDismiss: () -> Unit,
    onOpenManageEdges: () -> Unit,
    onSaveNote: (Long, String) -> Unit,
    onSaveUrl: (Long, String) -> Unit,
    onDeleteRecord: (Long) -> Unit
) {
    val context = LocalContext.current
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
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(star.domain.editorialColor())
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = star.clusterLabel,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = IntentColors.InkPrimary,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(IntentColors.AccentSoft)
                        .clickable { onOpenManageEdges() }
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Link, contentDescription = null, tint = IntentColors.Accent, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("设置连边", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = IntentColors.Accent)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = AttentionStatsBuilder.formatCompactDuration(star.totalSeconds),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = IntentColors.InkSecondary,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }
            Spacer(Modifier.height(12.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                items(star.records, key = { it.id }) { rec ->
                    var noteDraft by remember(rec.id, rec.userNote) { mutableStateOf(rec.userNote) }
                    val resolvedUrl = remember(rec.id, rec.sourceUrl, rec.sourceApp, rec.title) {
                        ContentUrlHelper.resolveDisplayUrl(rec.sourceUrl, rec.sourceApp, rec.title, rec.author)
                    }
                    var urlDraft by remember(rec.id, rec.sourceUrl) { mutableStateOf(rec.sourceUrl) }
                    val recTags = remember(rec.id, rec.tagsJson, rec.topicLabel) {
                        MemorySeaEngine.extractEffectiveTags(rec)
                    }

                    MacSurfaceCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = rec.title,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = IntentColors.InkPrimary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = "${rec.sourceApp} · ${(rec.durationSeconds / 60).coerceAtLeast(1)}m · ${dateFmt.format(Date(rec.createdAt))}",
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

                        if (recTags.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                recTags.forEach { tag ->
                                    Text(
                                        text = "#$tag",
                                        fontSize = 11.sp,
                                        color = IntentColors.InkSecondary,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(IntentColors.SurfaceField)
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }

                        val directUrl = urlDraft.trim().takeIf { it.isNotBlank() && !ContentUrlHelper.isSearchFallbackUrl(it) }
                            ?: resolvedUrl
                        val hasDirect = directUrl.isNotBlank()
                        val hasFallbackSearch = !hasDirect &&
                            (rec.sourceApp.contains("bili", ignoreCase = true) || rec.sourceApp.contains("知乎", ignoreCase = true))

                        if (hasDirect || hasFallbackSearch) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (hasDirect) IntentColors.AccentSoft else IntentColors.SurfaceField)
                                    .clickable {
                                        Haptics.tick(context)
                                        val ok = ContentUrlHelper.openContentUrl(
                                            context = context,
                                            sourceUrl = directUrl,
                                            sourceApp = rec.sourceApp,
                                            title = rec.title,
                                            author = rec.author
                                        )
                                        if (!ok) Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.OpenInNew,
                                    contentDescription = null,
                                    tint = if (hasDirect) IntentColors.Accent else IntentColors.InkSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = if (hasDirect) "直达原视频 / 原帖" else "暂未匹配到直链 · 站内搜索标题",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (hasDirect) IntentColors.Accent else IntentColors.InkSecondary,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = rec.sourceApp.substringBefore(" ·"),
                                    fontSize = 11.5.sp,
                                    color = if (hasDirect) IntentColors.Accent.copy(alpha = 0.78f) else IntentColors.InkTertiary
                                )
                            }
                        }

                        if (!isDemo) {
                            Spacer(Modifier.height(8.dp))
                            MinimalTextField(
                                value = urlDraft,
                                onValueChange = { urlDraft = it },
                                placeholder = "附带链接（如 https://www.bilibili.com/video/BV...）",
                                singleLine = true
                            )
                        }

                        Spacer(Modifier.height(8.dp))
                        MinimalTextField(
                            value = noteDraft,
                            onValueChange = { if (!isDemo) noteDraft = it },
                            placeholder = if (isDemo) "示例记录不可编辑" else "记录一句思考",
                            singleLine = false,
                            maxLines = 4
                        )
                        if (!isDemo && (noteDraft != rec.userNote || urlDraft != rec.sourceUrl)) {
                            Spacer(Modifier.height(8.dp))
                            TactilePillButton(
                                text = "保存",
                                onClick = {
                                    if (noteDraft != rec.userNote) onSaveNote(rec.id, noteDraft)
                                    if (urlDraft != rec.sourceUrl) onSaveUrl(rec.id, urlDraft)
                                },
                                modifier = Modifier.align(Alignment.End)
                            )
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
    onConfirm: (title: String, author: String, domain: KnowledgeDomain, topic: String, mins: Int, note: String, url: String, tagsRaw: String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var tagsRaw by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("新增记录", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)
            MinimalTextField(value = title, onValueChange = { title = it }, placeholder = "视频、问答或学习内容标题")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MinimalTextField(value = topic, onValueChange = { topic = it }, placeholder = "主标签（如 Linux内核）", modifier = Modifier.weight(1f))
                MinimalTextField(value = author, onValueChange = { author = it }, placeholder = "作者/来源（选填）", modifier = Modifier.weight(1f))
            }
            MinimalTextField(value = tagsRaw, onValueChange = { tagsRaw = it }, placeholder = "细粒度标签（逗号分隔，选填）")
            MinimalTextField(value = url, onValueChange = { url = it }, placeholder = "原内容链接（选填）")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                KnowledgeDomain.entries.forEach { d ->
                    LightFilterChip(d.displayName, d.editorialColor(), d == domain) { domain = d }
                }
            }
            Column {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text("时长", fontSize = 14.sp, color = IntentColors.InkSecondary)
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "$mins 分钟",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = IntentColors.Accent,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                }
                Slider(
                    value = mins.toFloat(),
                    onValueChange = { mins = it.toInt() },
                    valueRange = 5f..180f,
                    colors = SliderDefaults.colors(thumbColor = IntentColors.Accent, activeTrackColor = IntentColors.Accent)
                )
            }
            MinimalTextField(value = note, onValueChange = { note = it }, placeholder = "笔记（选填）", singleLine = false, maxLines = 3)
            TactilePillButton(
                text = "保存",
                enabled = title.isNotBlank(),
                onClick = { onConfirm(title, author, domain, topic, mins, note, url, tagsRaw) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
