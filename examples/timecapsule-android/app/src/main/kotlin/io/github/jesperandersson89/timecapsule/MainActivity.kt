package io.github.jesperandersson89.timecapsule

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import io.github.jesperandersson89.timecapsule.ui.CapsuleApp
import io.github.jesperandersson89.timecapsule.ui.CapsuleViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: CapsuleViewModel by viewModels { CapsuleViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Opening-day reminders are the app's only notifications; the app works without them.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { CapsuleApp(viewModel) }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }
}
