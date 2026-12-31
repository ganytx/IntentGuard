package com.intentguard.app.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.ApiProviderPreset
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.BlurIntensity
import com.intentguard.app.data.model.DefaultPrompts
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.SupportedApp
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.overlay.Haptics
import com.intentguard.app.ui.MainViewModel
import com.intentguard.app.ui.components.AppleSwitch
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.components.MacSegmentedControl
import com.intentguard.app.ui.components.MacSurfaceCard
import com.intentguard.app.ui.components.MinimalTextField
import com.intentguard.app.ui.components.SectionHeader
import com.intentguard.app.ui.components.StatusBadgePill
import com.intentguard.app.ui.components.TactilePillButton
import com.intentguard.app.ui.guard.PermissionsSheet
import com.intentguard.app.ui.guard.isAccessibilityEnabled
import com.intentguard.app.ui.guard.isBatteryOptimizationIgnored
import com.intentguard.app.ui.theme.IntentColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class SettingsSheet {
    GUARDED_APPS,
    FILTER_RULES,
    API_CONFIG,
    PROMPT_EDITOR,
    LEDGER_REPORT,
    PERMISSIONS
}

/**
 * 参照 iOS 系统设置的分级目录架构（Inset Grouped + 二级 Sheet 抽屉）：
 * 主列表一目了然、零长表单堆砌，点开对应条目即刻编辑。
 */
@Composable
fun SettingsAndLedgerScreen(
    viewModel: MainViewModel,
    onOpenDebugInspector: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by viewModel.settings.collectAsState()
    val realRecords by viewModel.realRecords.collectAsState()
    val recentEvents by viewModel.recentEvents.collectAsState()
    val calibrationRules by viewModel.calibrationRules.collectAsState()

    var activeSheet by remember { mutableStateOf<SettingsSheet?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    var hasOverlayPerm by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAccessibilityPerm by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var isIgnoringBattery by remember { mutableStateOf(isBatteryOptimizationIgnored(context)) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                hasOverlayPerm = Settings.canDrawOverlays(context)
                hasAccessibilityPerm = isAccessibilityEnabled(context)
                isIgnoringBattery = isBatteryOptimizationIgnored(context)
                delay(1200L)
            }
        }
    }

    val allPermsReady = hasOverlayPerm && hasAccessibilityPerm && isIgnoringBattery

    val metrics = remember(recentEvents) {
        val total = recentEvents.size
        val blocked = recentEvents.count {
            it.action == GuardEventAction.BLOCKED_SKIPPED.name ||
                it.action == GuardEventAction.UNVEILED_HOLD.name ||
                it.action == GuardEventAction.CALIBRATED_FALSE_POSITIVE.name ||
                it.action == GuardEventAction.CALIBRATED_CONFIRMED.name
        }
        val unveiled = recentEvents.count { it.action == GuardEventAction.UNVEILED_HOLD.name }
        val falsePos = recentEvents.count { it.action == GuardEventAction.CALIBRATED_FALSE_POSITIVE.name }
        val cacheHits = recentEvents.count { it.verdictSource == VerdictSource.CACHE.name }
        val llmLatencies = recentEvents
            .filter { it.verdictSource == VerdictSource.LLM_API.name && it.latencyMs > 0 }
            .map { it.latencyMs }
            .sorted()
        VerificationMetrics(
            total = total,
            blocked = blocked,
            unveiled = unveiled,
            falsePos = falsePos,
            cacheHits = cacheHits,
            llmP50 = percentile(llmLatencies, 0.50),
            llmP95 = percentile(llmLatencies, 0.95)
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(IntentColors.Canvas)
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item {
            Text(
                text = "设置",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
                color = IntentColors.InkPrimary,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        // Group 1: Core Engine (Guarded Apps / Filter Rules / Model API / System Prompt)
        item {
            val enabledAppsSummary = settings.enabledApps
                .sortedBy { it.ordinal }
                .joinToString(" · ") { it.shortLabel }
                .ifBlank { "未开启" }
            MacSurfaceCard(paddingVertical = 4.dp) {
                SettingsDrillRow(
                    title = "守护应用",
                    value = enabledAppsSummary,
                    onClick = { activeSheet = SettingsSheet.GUARDED_APPS }
                )
                HairlineDivider()
                SettingsDrillRow(
                    title = "过滤规则",
                    value = "${settings.enabledCategories.size} 类",
                    onClick = { activeSheet = SettingsSheet.FILTER_RULES }
                )
                HairlineDivider()
                SettingsDrillRow(
                    title = "模型连接",
                    value = if (settings.hasValidApiConfig) settings.apiModel else "本地规则",
                    onClick = { activeSheet = SettingsSheet.API_CONFIG }
                )
                HairlineDivider()
                SettingsDrillRow(
                    title = "判定提示词",
                    value = if (settings.customSystemPrompt.isBlank()) "默认" else "自定义",
                    onClick = { activeSheet = SettingsSheet.PROMPT_EDITOR }
                )
            }
        }

        // Group 2: Veil Appearance & Tactile
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionHeader(title = "交互")
                MacSurfaceCard(paddingVertical = 10.dp) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("淡化强度", fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                        MacSegmentedControl(
                            items = BlurIntensity.entries,
                            selectedItem = settings.blurIntensity,
                            labelProvider = { it.displayName },
                            onSelected = { viewModel.setBlurIntensity(it) },
                            modifier = Modifier.width(164.dp)
                        )
                    }
                    HairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("点开强制退出", fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                        AppleSwitch(
                            checked = settings.autoExitBlockedVideo,
                            onCheckedChange = { viewModel.setAutoExitBlockedVideo(it) }
                        )
                    }
                    HairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("专注偏离温和提醒", fontSize = 16.sp, color = IntentColors.InkPrimary)
                            Text("专注模式下偏离超 20 秒在悬浮窗旁轻提示", fontSize = 12.sp, color = IntentColors.InkSecondary)
                        }
                        Spacer(Modifier.width(12.dp))
                        AppleSwitch(
                            checked = settings.gentleDriftReminderEnabled,
                            onCheckedChange = { viewModel.setGentleDriftReminderEnabled(it) }
                        )
                    }
                    HairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("触感反馈", fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                        AppleSwitch(checked = settings.hapticsEnabled, onCheckedChange = { viewModel.setHapticsEnabled(it) })
                    }
                    HairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("悬浮胶囊", fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                        AppleSwitch(checked = settings.floatingPillEnabled, onCheckedChange = { viewModel.setFloatingPillEnabled(it) })
                    }
                }
            }
        }

        // Group 3: Data, System & Debug
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionHeader(title = "数据与系统")
                MacSurfaceCard(paddingVertical = 4.dp) {
                    SettingsDrillRow(
                        title = "留痕与报告",
                        value = "${realRecords.size} 条",
                        onClick = { activeSheet = SettingsSheet.LEDGER_REPORT }
                    )
                    HairlineDivider()
                    SettingsDrillRow(
                        title = "系统权限",
                        value = if (allPermsReady) "正常" else "待设置",
                        valueColor = if (allPermsReady) IntentColors.SwitchGreen else IntentColors.AccentAmber,
                        onClick = { activeSheet = SettingsSheet.PERMISSIONS }
                    )
                    HairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("调试模式", fontSize = 16.sp, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                        AppleSwitch(
                            checked = settings.debugModeEnabled,
                            onCheckedChange = { viewModel.setDebugModeEnabled(it) }
                        )
                    }
                    if (settings.debugModeEnabled) {
                        HairlineDivider()
                        SettingsDrillRow(
                            title = "调试检视器",
                            value = "",
                            titleColor = IntentColors.Accent,
                            onClick = onOpenDebugInspector
                        )
                    }
                }
            }
        }

        // Group 4: Maintenance
        item {
            MacSurfaceCard(paddingVertical = 4.dp) {
                Text(
                    text = "清除缓存",
                    fontSize = 16.sp,
                    color = IntentColors.Accent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            Haptics.tick(context)
                            viewModel.clearCaches()
                        }
                        .padding(vertical = 12.dp)
                )
                HairlineDivider()
                Text(
                    text = "清空本地记录",
                    fontSize = 16.sp,
                    color = IntentColors.MutedRose,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showClearConfirm = true }
                        .padding(vertical = 12.dp)
                )
            }
        }
    }

    when (activeSheet) {
        SettingsSheet.GUARDED_APPS -> GuardedAppsSheet(
            settings = settings,
            onToggleApp = { app, enabled -> viewModel.toggleSupportedApp(app, enabled) },
            onDismiss = { activeSheet = null }
        )

        SettingsSheet.FILTER_RULES -> FilterRulesSheet(
            settings = settings,
            calibrationRules = calibrationRules,
            onToggleCategory = { cat, enabled -> viewModel.toggleCategory(cat, enabled) },
            onCustomRulesChange = { viewModel.setCustomRules(it) },
            onDeleteCalibration = { viewModel.deleteCalibrationRule(it) },
            onDismiss = { activeSheet = null }
        )

        SettingsSheet.API_CONFIG -> ApiConfigSheet(
            viewModel = viewModel,
            settings = settings,
            onDismiss = { activeSheet = null }
        )

        SettingsSheet.PROMPT_EDITOR -> PromptEditorSheet(
            initialPrompt = settings.effectiveBasePrompt,
            onResetDefault = { viewModel.saveCustomSystemPrompt("") },
            onSave = {
                viewModel.saveCustomSystemPrompt(it)
                activeSheet = null
            },
            onDismiss = { activeSheet = null }
        )

        SettingsSheet.LEDGER_REPORT -> LedgerAndReportSheet(
            metrics = metrics,
            realRecords = realRecords,
            settings = settings,
            onDeleteRecord = { viewModel.deleteRecord(it) },
            onDismiss = { activeSheet = null }
        )

        SettingsSheet.PERMISSIONS -> PermissionsSheet(
            hasOverlayPerm = hasOverlayPerm,
            hasAccessibilityPerm = hasAccessibilityPerm,
            isIgnoringBattery = isIgnoringBattery,
            onDismiss = { activeSheet = null }
        )

        null -> Unit
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = IntentColors.Surface,
            shape = RoundedCornerShape(14.dp),
            title = { Text("清空本地记录", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("删除全部留痕与缓存，保留模型配置。", fontSize = 14.sp, color = IntentColors.InkSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearAllLocalData()
                    showClearConfirm = false
                }) {
                    Text("清空", color = IntentColors.MutedRose, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消", color = IntentColors.Accent)
                }
            }
        )
    }
}

@Composable
private fun SettingsDrillRow(
    title: String,
    value: String,
    titleColor: Color = IntentColors.InkPrimary,
    valueColor: Color = IntentColors.InkSecondary,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, fontSize = 16.sp, color = titleColor, modifier = Modifier.weight(1f))
        if (value.isNotEmpty()) {
            Text(
                text = value,
                fontSize = 14.5.sp,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(start = 12.dp)
            )
            Spacer(Modifier.width(4.dp))
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = Color(0xFFC7C7CC), modifier = Modifier.size(18.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GuardedAppsSheet(
    settings: GuardSettings,
    onToggleApp: (SupportedApp, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val installedMap = remember {
        SupportedApp.entries.associateWith { app ->
            app.packages.any { pkg ->
                try {
                    context.packageManager.getPackageInfo(pkg, 0) != null
                } catch (_: Throwable) {
                    false
                }
            }
        }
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
            Text("守护应用", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)
            MacSurfaceCard(paddingVertical = 4.dp) {
                SupportedApp.entries.forEachIndexed { idx, app ->
                    val installed = installedMap[app] == true
                    val subtitle = when (app) {
                        SupportedApp.BILIBILI -> "首页推荐 · 播放页下方相关推荐 · 视频标签与链接沉淀"
                        SupportedApp.ZHIHU -> "主页推荐与热榜过滤 · 问答详情页保持纯净阅读"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(app.displayName, fontSize = 16.sp, color = IntentColors.InkPrimary)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (installed) "已安装" else "未安装",
                                    fontSize = 11.5.sp,
                                    color = if (installed) IntentColors.SwitchGreen else IntentColors.InkTertiary
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(subtitle, fontSize = 12.sp, color = IntentColors.InkSecondary)
                        }
                        Spacer(Modifier.width(12.dp))
                        AppleSwitch(
                            checked = app in settings.enabledApps,
                            onCheckedChange = { onToggleApp(app, it) }
                        )
                    }
                    if (idx < SupportedApp.entries.lastIndex) HairlineDivider()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRulesSheet(
    settings: GuardSettings,
    calibrationRules: List<CalibrationRuleEntity>,
    onToggleCategory: (BlockCategory, Boolean) -> Unit,
    onCustomRulesChange: (String) -> Unit,
    onDeleteCalibration: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var customRulesDraft by remember(settings.customRulesText) { mutableStateOf(settings.customRulesText) }
    val toggleable = remember { BlockCategory.entries.filter { it.isUserToggleable } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = IntentColors.Canvas,
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("过滤规则", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)

            MacSurfaceCard(paddingVertical = 4.dp) {
                toggleable.forEachIndexed { idx, cat ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(cat.displayName, fontSize = 16.sp, color = IntentColors.InkPrimary)
                            Text(cat.description, fontSize = 12.sp, color = IntentColors.InkSecondary)
                        }
                        Spacer(Modifier.width(12.dp))
                        AppleSwitch(
                            checked = cat in settings.enabledCategories,
                            onCheckedChange = { onToggleCategory(cat, it) }
                        )
                    }
                    if (idx < toggleable.lastIndex) HairlineDivider()
                }
            }

            MacSurfaceCard {
                FieldLabel("额外屏蔽词（逗号分隔）")
                MinimalTextField(
                    value = customRulesDraft,
                    onValueChange = {
                        customRulesDraft = it
                        onCustomRulesChange(it.trim())
                    },
                    placeholder = "例如：开箱,测评,抽卡",
                    singleLine = false,
                    maxLines = 2
                )
            }

            if (calibrationRules.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionHeader(title = "已放行 (${calibrationRules.size})")
                    MacSurfaceCard(paddingVertical = 4.dp) {
                        calibrationRules.forEachIndexed { idx, rule ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = rule.pattern,
                                    fontSize = 15.sp,
                                    color = IntentColors.InkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { onDeleteCalibration(rule.id) }, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除", tint = IntentColors.InkTertiary, modifier = Modifier.size(18.dp))
                                }
                            }
                            if (idx < calibrationRules.lastIndex) HairlineDivider()
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ApiConfigSheet(
    viewModel: MainViewModel,
    settings: GuardSettings,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val testResult by viewModel.apiTestResult.collectAsState()
    val isTesting by viewModel.isTestingApi.collectAsState()

    var preset by remember(settings.apiPreset) { mutableStateOf(settings.apiPreset) }
    var baseUrl by remember(settings.apiBaseUrl) { mutableStateOf(settings.apiBaseUrl) }
    var apiKey by remember(settings.apiKey) { mutableStateOf(settings.apiKey) }
    var model by remember(settings.apiModel) { mutableStateOf(settings.apiModel) }
    var keyVisible by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = IntentColors.Canvas,
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("模型连接", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)

            MacSurfaceCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ApiProviderPreset.entries.forEach { p ->
                        val active = p == preset
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) IntentColors.Accent else IntentColors.SurfaceField)
                                .clickable {
                                    Haptics.tick(context)
                                    preset = p
                                    if (p != ApiProviderPreset.CUSTOM) {
                                        baseUrl = p.defaultBaseUrl
                                        model = p.defaultModel
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = p.displayName,
                                fontSize = 13.sp,
                                color = if (active) Color.White else IntentColors.InkPrimary
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                FieldLabel("接口地址")
                MinimalTextField(value = baseUrl, onValueChange = { baseUrl = it }, placeholder = "https://api.deepseek.com/v1")

                Spacer(Modifier.height(10.dp))
                FieldLabel("API Key")
                MinimalTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    placeholder = "sk-...",
                    visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailing = {
                        Icon(
                            imageVector = if (keyVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = "显示密钥",
                            tint = IntentColors.InkTertiary,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { keyVisible = !keyVisible }
                        )
                    }
                )

                Spacer(Modifier.height(10.dp))
                FieldLabel("模型名称")
                MinimalTextField(value = model, onValueChange = { model = it }, placeholder = "deepseek-chat")

                if (isTesting) {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.6.dp, color = IntentColors.Accent)
                        Spacer(Modifier.width(8.dp))
                        Text("连接中", fontSize = 12.5.sp, color = IntentColors.InkSecondary)
                    }
                }

                testResult?.let { res ->
                    Spacer(Modifier.height(10.dp))
                    StatusBadgePill(
                        label = res.message,
                        dotColor = if (res.success) IntentColors.SwitchGreen else IntentColors.MutedRose,
                        backgroundColor = if (res.success) IntentColors.SageGreenSoft else IntentColors.MutedRoseSoft
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TactilePillButton(
                    text = if (isTesting) "测试中" else "测试连接",
                    containerColor = IntentColors.Surface,
                    contentColor = IntentColors.InkPrimary,
                    enabled = !isTesting,
                    onClick = { viewModel.testApiConnection(preset, baseUrl, apiKey, model) },
                    modifier = Modifier.weight(1f)
                )
                TactilePillButton(
                    text = "保存",
                    onClick = {
                        viewModel.saveApiConfig(preset, baseUrl, apiKey, model)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PromptEditorSheet(
    initialPrompt: String,
    onResetDefault: () -> Unit,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var promptDraft by remember(initialPrompt) { mutableStateOf(initialPrompt) }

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
            Text("判定提示词", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary)
            MacSurfaceCard {
                MinimalTextField(
                    value = promptDraft,
                    onValueChange = { promptDraft = it },
                    placeholder = "输入 System Prompt",
                    singleLine = false,
                    maxLines = 12,
                    modifier = Modifier.heightIn(min = 180.dp)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TactilePillButton(
                    text = "恢复默认",
                    containerColor = IntentColors.Surface,
                    contentColor = IntentColors.InkPrimary,
                    onClick = {
                        promptDraft = DefaultPrompts.BASE_SYSTEM_PROMPT
                        onResetDefault()
                    },
                    modifier = Modifier.weight(1f)
                )
                TactilePillButton(
                    text = "保存",
                    onClick = { onSave(promptDraft) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LedgerAndReportSheet(
    metrics: VerificationMetrics,
    realRecords: List<AttentionRecordEntity>,
    settings: GuardSettings,
    onDeleteRecord: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var ledgerQuery by remember { mutableStateOf("") }
    val dateFmt = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }

    val filteredRecords = remember(realRecords, ledgerQuery) {
        if (ledgerQuery.isBlank()) realRecords
        else {
            val q = ledgerQuery.trim().lowercase()
            realRecords.filter {
                it.title.lowercase().contains(q) ||
                    it.topicLabel.lowercase().contains(q) ||
                    it.author.lowercase().contains(q) ||
                    it.userNote.lowercase().contains(q)
            }
        }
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
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("留痕与报告", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary, modifier = Modifier.weight(1f))
                Text(
                    text = "导出报告",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = IntentColors.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            val md = buildVerificationMarkdown(metrics, realRecords.size, settings.apiModel, settings.hasValidApiConfig)
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "净流运行数据报告")
                                putExtra(Intent.EXTRA_TEXT, md)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, "导出报告"))
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            MacSurfaceCard {
                Row(modifier = Modifier.fillMaxWidth()) {
                    StatCell("${metrics.total}", "总判定", Modifier.weight(1f))
                    StatCell("${metrics.blocked}", "过滤数", Modifier.weight(1f))
                    StatCell("${pct(metrics.cacheHits, metrics.total)}%", "缓存命中", Modifier.weight(1f))
                }
                HairlineDivider(modifier = Modifier.padding(vertical = 12.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    StatCell("${pct(metrics.falsePos, metrics.blocked)}%", "误判放行", Modifier.weight(1f))
                    StatCell(if (metrics.llmP50 > 0) "${metrics.llmP50}ms" else "—", "LLM P50", Modifier.weight(1f))
                    StatCell(if (metrics.llmP95 > 0) "${metrics.llmP95}ms" else "—", "LLM P95", Modifier.weight(1f))
                }
            }

            MacSurfaceCard {
                MinimalTextField(value = ledgerQuery, onValueChange = { ledgerQuery = it }, placeholder = "搜索记录")
                Spacer(Modifier.height(8.dp))
                if (filteredRecords.isEmpty()) {
                    Text("暂无记录", fontSize = 13.5.sp, color = IntentColors.InkTertiary, modifier = Modifier.padding(vertical = 6.dp))
                } else {
                    filteredRecords.take(30).forEachIndexed { idx, rec ->
                        val domain = KnowledgeDomain.fromRaw(rec.domain)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rec.title, fontSize = 15.sp, color = IntentColors.InkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${domain.displayName} · ${(rec.durationSeconds / 60).coerceAtLeast(1)}m · ${dateFmt.format(Date(rec.createdAt))}",
                                    fontSize = 12.sp,
                                    color = IntentColors.InkTertiary,
                                    style = TextStyle(fontFeatureSettings = "tnum")
                                )
                            }
                            IconButton(onClick = { onDeleteRecord(rec.id) }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除", tint = IntentColors.InkTertiary, modifier = Modifier.size(18.dp))
                            }
                        }
                        if (idx < minOf(29, filteredRecords.lastIndex)) HairlineDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = IntentColors.InkSecondary,
        modifier = Modifier.padding(bottom = 5.dp, start = 2.dp)
    )
}

@Composable
private fun StatCell(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.Start) {
        Text(
            text = value,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = IntentColors.InkPrimary,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
        Text(text = label, fontSize = 12.sp, color = IntentColors.InkTertiary)
    }
}

private data class VerificationMetrics(
    val total: Int,
    val blocked: Int,
    val unveiled: Int,
    val falsePos: Int,
    val cacheHits: Int,
    val llmP50: Long,
    val llmP95: Long
)

private fun percentile(sorted: List<Long>, p: Double): Long {
    if (sorted.isEmpty()) return 0L
    return sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)]
}

private fun pct(part: Int, total: Int): Int =
    if (total <= 0) 0 else ((part * 100f) / total).toInt()

private fun buildVerificationMarkdown(
    m: VerificationMetrics,
    realAttentionCount: Int,
    model: String,
    hasApi: Boolean
): String {
    val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
    return buildString {
        appendLine("# 净流 · 运行数据报告")
        appendLine()
        appendLine("- 时间：$date")
        appendLine("- 引擎：${if (hasApi) model else "本地规则"}")
        appendLine("- 留痕记录：$realAttentionCount 条")
        appendLine()
        appendLine("| 指标 | 数值 |")
        appendLine("| --- | --- |")
        appendLine("| 总判定 | ${m.total} |")
        appendLine("| 过滤数 | ${m.blocked} |")
        appendLine("| 缓存命中 | ${pct(m.cacheHits, m.total)}% |")
        appendLine("| 长按解锁 | ${pct(m.unveiled, m.blocked)}% |")
        appendLine("| 误判放行 | ${pct(m.falsePos, m.blocked)}% |")
        appendLine("| P50 / P95 | ${if (m.llmP50 > 0) "${m.llmP50}ms / ${m.llmP95}ms" else "—"} |")
    }
}
