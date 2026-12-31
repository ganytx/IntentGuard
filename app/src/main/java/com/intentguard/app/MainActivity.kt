package com.intentguard.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BubbleChart
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.BubbleChart
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.ui.MainViewModel
import com.intentguard.app.ui.components.AppleTabBar
import com.intentguard.app.ui.components.DockItem
import com.intentguard.app.ui.constellation.ConstellationScreen
import com.intentguard.app.ui.guard.GuardScreen
import com.intentguard.app.ui.settings.DebugInspectorDialog
import com.intentguard.app.ui.settings.SettingsAndLedgerScreen
import com.intentguard.app.ui.theme.IntentColors
import com.intentguard.app.ui.theme.IntentGuardTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

enum class AppTab {
    GUARD,
    MEMORY_SEA,
    SETTINGS
}

class MainActivity : ComponentActivity() {

    private val openDebugSignal = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent?.getBooleanExtra(EXTRA_OPEN_DEBUG, false) == true) {
            openDebugSignal.value = true
        }
        setContent {
            IntentGuardTheme {
                IntentGuardRoot(
                    openDebugSignal = openDebugSignal,
                    onConsumeDebugSignal = { openDebugSignal.value = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_DEBUG, false)) {
            openDebugSignal.value = true
        }
    }

    override fun onResume() {
        super.onResume()
        val app = application as IntentGuardApplication
        lifecycleScope.launch {
            val s = app.latestSettingsSnapshot()
            app.syncOverlayService(s)
        }
    }

    companion object {
        const val EXTRA_OPEN_DEBUG = "extra_open_debug"
    }
}

@Composable
private fun IntentGuardRoot(
    openDebugSignal: MutableStateFlow<Boolean>,
    onConsumeDebugSignal: () -> Unit,
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val shouldOpenDebug by openDebugSignal.collectAsState()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.GUARD) }
    var pendingMemoryDomain by remember { mutableStateOf<KnowledgeDomain?>(null) }
    var showDebugInspector by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(shouldOpenDebug) {
        if (shouldOpenDebug) {
            showDebugInspector = true
            onConsumeDebugSignal()
        }
    }

    LaunchedEffect(settings.guardEnabled, settings.floatingPillEnabled) {
        val app = context.applicationContext as IntentGuardApplication
        app.syncOverlayService(settings)
    }

    val tabItems = remember {
        listOf(
            DockItem(
                value = AppTab.GUARD,
                label = "净流",
                icon = Icons.Outlined.Shield,
                selectedIcon = Icons.Rounded.Shield
            ),
            DockItem(
                value = AppTab.MEMORY_SEA,
                label = "记忆",
                icon = Icons.Outlined.BubbleChart,
                selectedIcon = Icons.Rounded.BubbleChart
            ),
            DockItem(
                value = AppTab.SETTINGS,
                label = "设置",
                icon = Icons.Outlined.Settings,
                selectedIcon = Icons.Rounded.Settings
            )
        )
    }

    Scaffold(
        containerColor = IntentColors.Canvas,
        bottomBar = {
            AppleTabBar(
                items = tabItems,
                selected = currentTab,
                onSelect = { currentTab = it }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(IntentColors.Canvas)
                .padding(bottom = innerPadding.calculateBottomPadding())
        ) {
            AnimatedContent(
                targetState = currentTab,
                transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(120))) },
                label = "appleTabSwitch"
            ) { tab ->
                when (tab) {
                    AppTab.GUARD -> GuardScreen(
                        viewModel = viewModel,
                        onOpenDebugInspector = { showDebugInspector = true },
                        onOpenConstellation = { domain ->
                            pendingMemoryDomain = domain
                            currentTab = AppTab.MEMORY_SEA
                        }
                    )
                    AppTab.MEMORY_SEA -> ConstellationScreen(
                        viewModel = viewModel,
                        initialDomainFilter = pendingMemoryDomain,
                        onConsumeInitialDomain = { pendingMemoryDomain = null }
                    )
                    AppTab.SETTINGS -> SettingsAndLedgerScreen(
                        viewModel = viewModel,
                        onOpenDebugInspector = { showDebugInspector = true }
                    )
                }
            }
        }
    }

    if (showDebugInspector) {
        DebugInspectorDialog(
            hasApiConfigured = settings.hasValidApiConfig,
            onDismiss = { showDebugInspector = false }
        )
    }
}
