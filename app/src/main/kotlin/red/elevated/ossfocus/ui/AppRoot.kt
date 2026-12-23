package red.elevated.ossfocus.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import red.elevated.ossfocus.MainActivity
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.settings.Prefs

/** Screens: "camera", "settings" (category list), "settings/<category>", "finetune". */
@Composable
fun AppRoot(activity: MainActivity, cam: CameraController, prefs: Prefs) {
    var screen by rememberSaveable { mutableStateOf("camera") }
    LaunchedEffect(screen) { FLog.i("ui", "Screen: $screen") }
    when {
        screen == "camera" -> ViewfinderTheme {
            CameraScreen(activity, cam, prefs, onSettings = { screen = "settings" }, onModes = { screen = "modes" })
        }
        else -> Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            when {
                screen == "modes" -> {
                    BackHandler { screen = "camera" }
                    ModesScreen(cam, prefs, onBack = { screen = "camera" })
                }
                screen == "settings/modes" -> {
                    BackHandler { screen = "settings" }
                    ModesScreen(cam, prefs, onBack = { screen = "settings" })
                }
                screen == "finetune" -> {
                    BackHandler { screen = "settings" }
                    FineTuneScreen(activity, cam, prefs, onBack = { screen = "settings" })
                }
                screen.startsWith("settings/") -> {
                    BackHandler { screen = "settings" }
                    SettingsPage(screen.removePrefix("settings/"), activity, cam, prefs, onBack = { screen = "settings" })
                }
                else -> {
                    BackHandler { screen = "camera" }
                    SettingsScreen(activity, cam, prefs, onBack = { screen = "camera" }, onOpen = { screen = it })
                }
            }
        }
    }
}
