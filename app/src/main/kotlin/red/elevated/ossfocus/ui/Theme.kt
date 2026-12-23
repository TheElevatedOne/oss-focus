package red.elevated.ossfocus.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Material 3 with the system's dynamic colours, light or dark as the system says. */
@Composable
fun OssFocusTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

/** The viewfinder is always dark, like every camera: controls must not light up the scene or the eye. */
@Composable
fun ViewfinderTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val colors = if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(ctx) else darkColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

/** Colours of controls drawn over the picture. */
object Vf {
    val background = Color.Black
    val content = Color.White
    val dim = Color.White.copy(alpha = 0.6f)
    val disabled = Color.White.copy(alpha = 0.3f)
    val chip = Color.Black.copy(alpha = 0.5f)
    val button = Color.White.copy(alpha = 0.14f)
    val scrim = Color.Black.copy(alpha = 0.4f)
    /** The zoom wheel's body over the picture. */
    val wheel = Color.Black.copy(alpha = 0.55f)
    val record = Color(0xFFE5392F)
}
