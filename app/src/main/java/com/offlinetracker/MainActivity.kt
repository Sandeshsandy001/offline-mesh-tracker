package com.offlinetracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.ui.dashboard.DashboardViewModel
import com.offlinetracker.ui.dashboard.FamilyDashboardScreen
import com.offlinetracker.ui.onboarding.OnboardingScreen
import com.offlinetracker.ui.onboarding.OnboardingViewModel
import com.offlinetracker.ui.theme.OfflineTrackerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class AppScreen {
    Loading,
    Onboarding,
    Dashboard,
    Settings
}

class MainActivity : ComponentActivity() {

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // UI re-checks permission status automatically in ON_RESUME
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val fineGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            checkBackgroundLocationPermission()
        }
    }

    fun requestBackgroundLocation() {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            requestRequiredPermissions()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBg = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasBg) {
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    fun requestSmsPermissions() {
        val needed = listOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun checkBackgroundLocationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasFine = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val hasBg = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (hasFine && !hasBg) {
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRequiredPermissions()

        val db = OfflineMeshDatabase.get(applicationContext)
        val viewModelFactory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return when {
                    modelClass.isAssignableFrom(OnboardingViewModel::class.java) -> OnboardingViewModel(db) as T
                    modelClass.isAssignableFrom(DashboardViewModel::class.java) -> DashboardViewModel(db) as T
                    else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        }

        setContent {
            OfflineTrackerTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    var currentScreenName by rememberSaveable { mutableStateOf(AppScreen.Loading.name) }
                    val currentScreen = AppScreen.valueOf(currentScreenName)

                    LaunchedEffect(Unit) {
                        if (currentScreen == AppScreen.Loading) {
                            val done = withContext(Dispatchers.IO) {
                                db.appConfigDao().get("INITIAL_SETUP_DONE") == "true"
                            }
                            currentScreenName = if (done) AppScreen.Dashboard.name else AppScreen.Onboarding.name
                        }
                    }

                    when (currentScreen) {
                        AppScreen.Loading -> {
                            // Loading state
                        }
                        AppScreen.Onboarding -> {
                            val onboardingViewModel: OnboardingViewModel = viewModel(
                                key = "onboarding",
                                factory = viewModelFactory
                            )
                            OnboardingScreen(
                                viewModel = onboardingViewModel,
                                isSettingsMode = false,
                                onSetupComplete = { currentScreenName = AppScreen.Dashboard.name }
                            )
                        }
                        AppScreen.Dashboard -> {
                            val dashboardViewModel: DashboardViewModel = viewModel(
                                key = "dashboard",
                                factory = viewModelFactory
                            )
                            FamilyDashboardScreen(
                                viewModel = dashboardViewModel,
                                onNavigateToSettings = { currentScreenName = AppScreen.Settings.name }
                            )
                        }
                        AppScreen.Settings -> {
                            val settingsViewModel: OnboardingViewModel = viewModel(
                                key = "settings",
                                factory = viewModelFactory
                            )
                            OnboardingScreen(
                                viewModel = settingsViewModel,
                                isSettingsMode = true,
                                onSetupComplete = { currentScreenName = AppScreen.Dashboard.name },
                                onCancel = { currentScreenName = AppScreen.Dashboard.name }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun requestRequiredPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val ungranted = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (ungranted.isNotEmpty()) {
            permissionLauncher.launch(ungranted.toTypedArray())
        }
    }
}
