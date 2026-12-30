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
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Waves
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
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
    CONSTELLATION,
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

    val tabItems = listOf(
        DockItem(AppTab.GUARD, "净流", Icons.Outlined.Waves),
        DockItem(AppTab.CONSTELLATION, "星图", Icons.Outlined.BlurOn),
        DockItem(AppTab.SETTINGS, "设置", Icons.Outlined.Settings)
    )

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
                        onOpenDebugInspector = { showDebugInspector = true }
                    )
                    AppTab.CONSTELLATION -> ConstellationScreen(viewModel = viewModel)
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
