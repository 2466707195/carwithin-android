package com.carwithin.receiver

import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.carwithin.receiver.ui.ConnectScreen
import com.carwithin.receiver.ui.PlayerScreen

class MainActivity : ComponentActivity() {

    private var receiver: ReceiverViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            val vm: ReceiverViewModel = viewModel()
            receiver = vm
            val state by vm.state.collectAsStateWithLifecycle()

            LaunchedEffect(Unit) { reportDisplay(vm) }

            Root(vm, state)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        receiver?.let { reportDisplay(it) }
    }

    override fun onResume() {
        super.onResume()
        receiver?.resumeIfNeeded()
    }

    private fun reportDisplay(vm: ReceiverViewModel) {
        val metrics = resources.displayMetrics
        @Suppress("DEPRECATION")
        val hz = windowManager.defaultDisplay.refreshRate
        vm.attachDisplay(
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.density,
            if (hz > 1f) hz else 60f
        )
    }
}

@Composable
private fun Root(vm: ReceiverViewModel, state: UiState) {
    if (state.active) {
        PlayerScreen(vm, state)
    } else {
        ConnectScreen(vm, state)
    }
}
