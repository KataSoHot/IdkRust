package com.shorts.rustplayer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.shorts.rustplayer.ui.ShortsApp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: ShortsViewModel by viewModels()
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState
                    .map { st ->
                        st.isInShortsMode &&
                            st.activeTab != AppTab.LIBRARY &&
                            st.activeFeed.currentVideo != null &&
                            !st.activeFeed.userPaused
                    }
                    .distinctUntilChanged()
                    .collect { keepOn ->
                        if (keepOn) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
            }
        }
        val refreshHz = requestHighestRefreshRate()
        val thermal = registerThermalMonitor()
        viewModel.updateDisplayTelemetry(refreshHz, thermal)

        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> viewModel.onAppPaused()
                Lifecycle.Event.ON_RESUME -> viewModel.onAppResumed()
                else -> Unit
            }
        })

        checkAndRequestPermission()

        setContent {
            ShortsApp(
                viewModel = viewModel,
                onRequestPermission = { checkAndRequestPermission() }
            )
        }
    }

    private fun requiredVideoPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    private fun checkAndRequestPermission() {
        val perm = requiredVideoPermission()
        val granted = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.onPermissionResult(true)
        } else {
            permissionLauncher.launch(perm)
        }
    }

    private fun requestHighestRefreshRate(): Float {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return 60f

        val currentMode = currentDisplay.mode
        val bestMode = currentDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: currentMode

        val attrs = window.attributes
        attrs.preferredDisplayModeId = bestMode.modeId
        window.attributes = attrs
        return bestMode.refreshRate
    }

    private fun registerThermalMonitor(): String {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return "Normal"
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            val hz = viewModel.uiState.value.refreshRateHz
            viewModel.updateDisplayTelemetry(hz, thermalLabel(status))
        }
        thermalListener = listener
        try {
            pm.addThermalStatusListener(listener)
        } catch (_: Exception) {
        }
        return thermalLabel(pm.currentThermalStatus)
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "Normal"
        PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "Hot"
        PowerManager.THERMAL_STATUS_CRITICAL,
        PowerManager.THERMAL_STATUS_EMERGENCY,
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "Critical"
        else -> "Normal"
    }

    override fun onDestroy() {
        thermalListener?.let { listener ->
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.removeThermalStatusListener(listener)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }
}
