package com.intentguard.app.ui.guard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.intentguard.app.data.demo.DemoConstellationData
import com.intentguard.app.data.model.BuiltInModes
import com.intentguard.app.data.model.FocusModeProfile
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.SupportedApp
import com.intentguard.app.overlay.Haptics
import com.intentguard.app.service.IntentAccessibilityService
import com.intentguard.app.service.OverlayForegroundService
import com.intentguard.app.ui.MainViewModel
import com.intentguard.app.ui.components.AppleSwitch
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.components.MacSurfaceCard
import com.intentguard.app.ui.components.MinimalTextField
import com.intentguard.app.ui.components.SectionHeader
import com.intentguard.app.ui.components.TactilePillButton
import com.intentguard.app.ui.theme.IntentColors
import kotlinx.coroutines.delay
import java.util.UUID

/**
 * 极简一屏日用主控台（参照 iOS 专注模式 Focus + Apple HIG）：
 * 打开即控开关、切模式、一键进 B 站；低频规则/模型/手势配置全归位「设置」页。
 */
@Composable
fun GuardScreen(
    viewModel: MainViewModel,
    onOpenDebugInspector: () -> Unit,
    onOpenConstellation: (KnowledgeDomain?) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by viewModel.settings.collectAsState()
    val serviceStatus by viewModel.serviceStatus.collectAsState()
    val realRecords by viewModel.realRecords.collectAsState()
    val recentEvents by viewModel.recentEvents.collectAsState()

    var hasOverlayPerm by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAccessibilityPerm by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var isIgnoringBattery by remember { mutableStateOf(isBatteryOptimizationIgnored(context)) }

    var showPermissionsSheet by remember { mutableStateOf(false) }
    var editingMode by remember { mutableStateOf<FocusModeProfile?>(null) }
    var creatingNewMode by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val overlayNow = Settings.canDrawOverlays(context)
                val accessNow = isAccessibilityEnabled(context)
                if (overlayNow && !hasOverlayPerm && settings.guardEnabled) {
                    OverlayForegroundService.sync(context, shouldRun = true)
                }
                hasOverlayPerm = overlayNow
                hasAccessibilityPerm = accessNow
                isIgnoringBattery = isBatteryOptimizationIgnored(context)
                delay(1000L)
            }
        }
    }

    val isPaused = settings.isCurrentlyPaused()
    val isActive = settings.guardEnabled && !isPaused
    val corePermsReady = hasOverlayPerm && hasAccessibilityPerm

    val todayStart = remember {
        java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    val todayBlocked = remember(recentEvents, todayStart) {
        recentEvents.count { it.createdAt >= todayStart && it.action == GuardEventAction.BLOCKED_SKIPPED.name }
    }
    val usingDemoRecords = settings.showDemoConstellation && realRecords.isEmpty()
    val displayRecords = remember(realRecords, usingDemoRecords) {
        if (usingDemoRecords) DemoConstellationData.sampleRecords(System.currentTimeMillis()) else realRecords
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(IntentColors.Canvas)
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header row: Large title + compact text actions
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "净流",
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp,
                    color = IntentColors.InkPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (settings.debugModeEnabled) {
                    Text(
                        text = "调试",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = IntentColors.Accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenDebugInspector() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // Compact single-line permission alert bar (completely hidden once core permissions are granted)
        if (!corePermsReady) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(IntentColors.AccentAmberSoft)
                        .clickable { showPermissionsSheet = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(IntentColors.AccentAmber)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "需开启悬浮窗与无障碍权限",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = IntentColors.InkPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Text("去开启", fontSize = 14.sp, color = IntentColors.Accent, fontWeight = FontWeight.Medium)
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = IntentColors.Accent, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Hero Control Card
        item {
            val statusDotColor = when {
                !settings.guardEnabled -> IntentColors.InkTertiary
                isPaused -> IntentColors.AccentAmber
                serviceStatus.isConnected -> IntentColors.SwitchGreen
                else -> IntentColors.AccentAmber
            }
            val statusTitle = when {
                !settings.guardEnabled -> "已关闭"
                isPaused -> "已暂停"
                else -> "运行中"
            }
            val enabledAppsLabel = settings.enabledApps
                .sortedBy { it.ordinal }
                .joinToString(" · ") { it.shortLabel }
                .ifBlank { "未选应用" }
            val statusSubtitle = when {
                !settings.guardEnabled -> "${settings.activeMode.name} · $enabledAppsLabel"
                isPaused -> "已临时放行"
                serviceStatus.isConnected -> "${settings.activeMode.name} · $enabledAppsLabel · 今日过滤 $todayBlocked 条"
                else -> "等待无障碍服务"
            }

            MacSurfaceCard(cornerRadius = 16.dp, paddingVertical = 16.dp, paddingHorizontal = 16.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(statusDotColor)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = statusTitle,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = IntentColors.InkPrimary
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = statusSubtitle,
                            fontSize = 13.5.sp,
                            color = IntentColors.InkSecondary,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                    AppleSwitch(
                        checked = isActive,
                        onCheckedChange = { enable ->
                            if (enable) {
                                viewModel.resumeNow()
                                OverlayForegroundService.sync(context, shouldRun = true)
                            } else {
                                viewModel.setGuardEnabled(false)
                            }
                        }
                    )
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TactilePillButton(
                        text = if (isPaused) "恢复过滤" else "暂停 15m",
                        containerColor = IntentColors.SurfaceField,
                        contentColor = IntentColors.InkPrimary,
                        onClick = { if (isPaused) viewModel.resumeNow() else viewModel.pauseForMinutes(15) },
                        modifier = Modifier.weight(1f)
                    )
                    val launchApps = settings.enabledApps.sortedBy { it.ordinal }
                        .ifEmpty { listOf(SupportedApp.BILIBILI) }
                    launchApps.forEachIndexed { idx, targetApp ->
                        val isPrimary = launchApps.size == 1 || idx == 0
                        TactilePillButton(
                            text = targetApp.shortLabel,
                            containerColor = if (isPrimary) IntentColors.Accent else IntentColors.AccentSoft,
                            contentColor = if (isPrimary) Color.White else IntentColors.Accent,
                            onClick = { launchSupportedApp(context, targetApp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Flighty × Opal Attention Time Visualization Card (visible immediately on Home!)
        item {
            AttentionTelemetryCard(
                records = displayRecords,
                events = recentEvents,
                isDemoPreview = usingDemoRecords,
                demoBlockedCount = DemoConstellationData.sampleBlockedDustCategories.size,
                onOpenConstellation = onOpenConstellation
            )
        }

        // Apple Focus-style 2-Column Symmetric Mode Grid
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader(title = "模式")

                val modeCells: List<FocusModeProfile?> = settings.modes + null // null = "+ 新建模式" tile
                val rows = modeCells.chunked(2)

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    rows.forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            pair.forEach { cell ->
                                if (cell != null) {
                                    FocusModeTile(
                                        mode = cell,
                                        selected = cell.id == settings.activeModeId,
                                        onSelect = {
                                            Haptics.tick(context)
                                            viewModel.setActiveMode(cell.id)
                                        },
                                        onEdit = { editingMode = cell },
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    AddModeTile(
                                        onClick = { creatingNewMode = true },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            if (pair.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPermissionsSheet) {
        PermissionsSheet(
            hasOverlayPerm = hasOverlayPerm,
            hasAccessibilityPerm = hasAccessibilityPerm,
            isIgnoringBattery = isIgnoringBattery,
            onDismiss = { showPermissionsSheet = false }
        )
    }

    if (creatingNewMode || editingMode != null) {
        FocusModeEditorSheet(
            initial = editingMode,
            onDismiss = {
                creatingNewMode = false
                editingMode = null
            },
            onSave = { profile ->
                viewModel.saveCustomMode(profile)
                creatingNewMode = false
                editingMode = null
            },
            onDelete = { id ->
                viewModel.deleteCustomMode(id)
                creatingNewMode = false
                editingMode = null
            }
        )
    }
}

@Composable
private fun FocusModeTile(
    mode: FocusModeProfile,
    selected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = if (selected) Color(0xFFEAF3FF) else IntentColors.Surface
    val titleColor = if (selected) IntentColors.Accent else IntentColors.InkPrimary
    val tagText = if (mode.strictExclusive) "仅相关内容" else "过滤噪声"

    Column(
        modifier = modifier
            .height(88.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .clickable { onSelect() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = mode.name,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (!mode.isBuiltIn) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable { onEdit() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = "编辑",
                        tint = if (selected) IntentColors.Accent.copy(alpha = 0.72f) else IntentColors.InkTertiary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            if (selected) {
                Spacer(Modifier.width(2.dp))
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "已启用",
                    tint = IntentColors.Accent,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Text(
            text = tagText,
            fontSize = 12.5.sp,
            color = if (selected) IntentColors.Accent.copy(alpha = 0.78f) else IntentColors.InkTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AddModeTile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .height(88.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(IntentColors.Surface)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.Add,
            contentDescription = "新建模式",
            tint = IntentColors.Accent,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "新建模式",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = IntentColors.Accent
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionsSheet(
    hasOverlayPerm: Boolean,
    hasAccessibilityPerm: Boolean,
    isIgnoringBattery: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
            Text("系统权限", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)
            MacSurfaceCard(paddingVertical = 4.dp) {
                PermissionRow(
                    title = "悬浮窗",
                    granted = hasOverlayPerm,
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                        )
                    }
                )
                HairlineDivider()
                PermissionRow(
                    title = "无障碍服务",
                    granted = hasAccessibilityPerm,
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
                HairlineDivider()
                PermissionRow(
                    title = "后台保活",
                    granted = isIgnoringBattery,
                    optional = true,
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        } catch (_: Throwable) {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    optional: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
        Text(
            text = when {
                granted -> "已开启"
                optional -> "建议开启"
                else -> "未开启"
            },
            fontSize = 14.5.sp,
            color = if (granted) IntentColors.SwitchGreen else IntentColors.InkSecondary
        )
        Spacer(Modifier.width(4.dp))
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = Color(0xFFC7C7CC), modifier = Modifier.size(18.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FocusModeEditorSheet(
    initial: FocusModeProfile?,
    onDismiss: () -> Unit,
    onSave: (FocusModeProfile) -> Unit,
    onDelete: (String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var desc by remember(initial) { mutableStateOf(initial?.description ?: "") }
    var allowKw by remember(initial) { mutableStateOf(initial?.allowKeywords ?: "") }
    var strictExclusive by remember(initial) { mutableStateOf(initial?.strictExclusive ?: true) }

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
            Text(
                text = if (initial == null) "新建模式" else "编辑模式",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = IntentColors.InkPrimary
            )

            MacSurfaceCard {
                Text("名称", fontSize = 12.sp, color = IntentColors.InkSecondary)
                Spacer(Modifier.height(6.dp))
                MinimalTextField(value = name, onValueChange = { name = it }, placeholder = "例如：学计算机")

                Spacer(Modifier.height(12.dp))
                Text("过滤规则", fontSize = 12.sp, color = IntentColors.InkSecondary)
                Spacer(Modifier.height(6.dp))
                MinimalTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    placeholder = "描述只放行哪些主题、屏蔽哪些内容",
                    singleLine = false,
                    maxLines = 4
                )

                Spacer(Modifier.height(12.dp))
                Text("放行关键词（选填）", fontSize = 12.sp, color = IntentColors.InkSecondary)
                Spacer(Modifier.height(6.dp))
                MinimalTextField(
                    value = allowKw,
                    onValueChange = { allowKw = it },
                    placeholder = "逗号分隔，离线快筛使用",
                    singleLine = false,
                    maxLines = 2
                )

                Spacer(Modifier.height(12.dp))
                HairlineDivider()
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("仅放行相关内容", fontSize = 15.5.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                    AppleSwitch(checked = strictExclusive, onCheckedChange = { strictExclusive = it })
                }
            }

            TactilePillButton(
                text = "保存并启用",
                enabled = name.isNotBlank() && desc.isNotBlank(),
                onClick = {
                    val profile = FocusModeProfile(
                        id = initial?.id ?: "mode_${UUID.randomUUID().toString().take(8)}",
                        name = name.trim(),
                        description = desc.trim(),
                        allowKeywords = allowKw.trim(),
                        strictExclusive = strictExclusive,
                        isBuiltIn = false
                    )
                    onSave(profile)
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (initial != null && !initial.isBuiltIn && initial.id != BuiltInModes.ID_STANDARD) {
                TactilePillButton(
                    text = "删除模式",
                    containerColor = IntentColors.MutedRoseSoft,
                    contentColor = IntentColors.MutedRose,
                    onClick = { onDelete(initial.id) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

private fun launchSupportedApp(context: Context, targetApp: SupportedApp) {
    val candidates = listOf(targetApp.primaryPackage) + targetApp.packages.filter { it != targetApp.primaryPackage }
    val pm = context.packageManager
    for (pkg in candidates) {
        val intent = pm.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        }
    }
    for (pkg in candidates) {
        try {
            val direct = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (direct.resolveActivity(pm) != null) {
                context.startActivity(direct)
                return
            }
        } catch (_: Throwable) {
        }
    }
    Toast.makeText(context, "未检测到${targetApp.displayName}", Toast.LENGTH_SHORT).show()
}

internal fun isBatteryOptimizationIgnored(context: Context): Boolean {
    return try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (_: Throwable) {
        true
    }
}

internal fun isAccessibilityEnabled(context: Context): Boolean {
    return try {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val target = ComponentName(context, IntentAccessibilityService::class.java).flattenToString()
        val shortTarget = "${context.packageName}/.service.IntentAccessibilityService"
        enabledServices.split(':').any {
            it.equals(target, ignoreCase = true) || it.equals(shortTarget, ignoreCase = true)
        }
    } catch (_: Throwable) {
        false
    }
}
