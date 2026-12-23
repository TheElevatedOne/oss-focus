package red.elevated.ossfocus

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Mode
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.ui.AppRoot
import red.elevated.ossfocus.ui.OssFocusTheme

class MainActivity : ComponentActivity() {
    lateinit var controller: CameraController
        private set
    private lateinit var prefs: Prefs
    private var orientationListener: OrientationEventListener? = null

    /** Device rotation in steps of 90 degrees; icons turn with it while the layout stays portrait. */
    val deviceOrientation = mutableIntStateOf(0)
    private var asked = false

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        FLog.i(TAG, "Permissions: $result")
        if (result[Manifest.permission.CAMERA] == true && hasWindowFocus()) controller.onResume()
        if (prefs[P.location] && result[Manifest.permission.ACCESS_FINE_LOCATION] != true &&
            result[Manifest.permission.ACCESS_COARSE_LOCATION] != true && result.keys.any { it.contains("LOCATION") }
        ) {
            prefs[P.location] = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        FLog.i(TAG, "Activity created (restored=${savedInstanceState != null}, action=${intent?.action}, locked screen=$isLocked)")
        prefs = (application as App).prefs
        controller = CameraController(applicationContext, prefs)
        handleIntent(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val snapped = ((o + 45) / 90 * 90) % 360
                if (snapped != deviceOrientation.intValue) {
                    FLog.d(TAG, "Phone turned to $snapped degrees")
                    deviceOrientation.intValue = snapped
                    controller.setDeviceOrientation(snapped)
                }
            }
        }
        setContent {
            OssFocusTheme {
                AppRoot(this, controller, prefs)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        FLog.i(TAG, "New intent: ${intent.action}")
        setIntent(intent)
        handleIntent(intent)
    }

    /** Another app asking for a picture or a video gets exactly one, written where it asked. */
    private fun handleIntent(intent: Intent?) {
        val action = intent?.action
        val capture = action == MediaStore.ACTION_IMAGE_CAPTURE || action == MediaStore.ACTION_IMAGE_CAPTURE_SECURE ||
            action == MediaStore.ACTION_VIDEO_CAPTURE
        controller.intentMode = capture
        @Suppress("DEPRECATION")
        controller.intentTarget = if (capture) intent?.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT) else null
        when (action) {
            MediaStore.ACTION_VIDEO_CAPTURE, MediaStore.INTENT_ACTION_VIDEO_CAMERA -> controller.setMode(Mode.VIDEO)
            MediaStore.ACTION_IMAGE_CAPTURE, MediaStore.ACTION_IMAGE_CAPTURE_SECURE,
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE,
            -> controller.setMode(Mode.PHOTO)
        }
        if (action == ACTION_OPEN) {
            // A launcher shortcut.
            when (intent?.getStringExtra(EXTRA_OPEN)) {
                "video" -> {
                    controller.face(false)
                    controller.setMode(Mode.VIDEO)
                }
                "selfie" -> {
                    controller.setMode(Mode.PHOTO)
                    controller.face(true)
                }
            }
        }
        if (capture) FLog.i(TAG, "Capture intent $action, output ${controller.intentTarget}")
    }

    fun finishWithResult(uri: Uri?, ok: Boolean) {
        FLog.i(TAG, "Returning to the calling app: ${if (ok) "ok" else "cancelled"} $uri")
        if (ok) {
            setResult(Activity.RESULT_OK, Intent().apply {
                data = uri
                if (uri != null) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } else {
            setResult(Activity.RESULT_CANCELED)
        }
        finish()
    }

    val isLocked: Boolean
        get() = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    fun hasCameraPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun requestPermissions(force: Boolean = false) {
        val wanted = ArrayList<String>()
        fun need(p: String) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) wanted += p
        }
        need(Manifest.permission.CAMERA)
        need(Manifest.permission.RECORD_AUDIO)
        if (prefs[P.location]) {
            need(Manifest.permission.ACCESS_FINE_LOCATION)
            need(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT < 29) need(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (wanted.isEmpty() || (asked && !force)) {
            if (wanted.isNotEmpty()) FLog.d(TAG, "Still missing, not asked again: ${wanted.joinToString { it.substringAfterLast('.') }}")
            return
        }
        asked = true
        FLog.i(TAG, "Asking for permissions: ${wanted.joinToString { it.substringAfterLast('.') }}")
        permissionLauncher.launch(wanted.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        FLog.d(TAG, "Activity started")
    }

    override fun onStop() {
        FLog.d(TAG, "Activity stopped (finishing=$isFinishing)")
        // Out of sight, the app can be ended at any moment: what was logged is on the disk before that.
        FLog.flush(400)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        FLog.d(TAG, "Window focus: $hasFocus")
    }

    override fun onResume() {
        super.onResume()
        fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        FLog.i(
            TAG,
            "Activity resumed: camera=${granted(Manifest.permission.CAMERA)} microphone=${granted(Manifest.permission.RECORD_AUDIO)} " +
                "location=${granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)}",
        )
        orientationListener?.enable()
        applyBrightness()
        requestPermissions()
        controller.onResume()
        controller.loadLastMedia()
    }

    override fun onPause() {
        FLog.i(TAG, "Activity paused (finishing=$isFinishing, configuration change=$isChangingConfigurations)")
        orientationListener?.disable()
        controller.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        FLog.i(TAG, "Activity destroyed (finishing=$isFinishing)")
        controller.release()
        super.onDestroy()
    }

    fun applyBrightness(forceMax: Boolean = false) {
        val lp = window.attributes
        lp.screenBrightness = if (forceMax || prefs[P.maxBrightness]) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    /** Filming with the screen dark: as dim as the phone goes, and back to what it was. */
    fun dimScreen(on: Boolean) {
        if (!on) {
            applyBrightness()
            return
        }
        val lp = window.attributes
        lp.screenBrightness = 0.01f
        window.attributes = lp
    }

    /** Set by the camera screen while it is showing; volume keys only act on the viewfinder. */
    var keyHandler: ((keyCode: Int, down: Boolean, repeat: Int) -> Boolean)? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isCameraKey(keyCode) && keyHandler?.invoke(keyCode, true, event.repeatCount) == true) {
            if (event.repeatCount == 0) FLog.d(TAG, "Key ${KeyEvent.keyCodeToString(keyCode)} taken by the viewfinder")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isCameraKey(keyCode) && keyHandler?.invoke(keyCode, false, 0) == true) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isCameraKey(k: Int) = k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN ||
        k == KeyEvent.KEYCODE_CAMERA || k == KeyEvent.KEYCODE_FOCUS || k == KeyEvent.KEYCODE_HEADSETHOOK

    companion object {
        const val ACTION_OPEN = "red.elevated.ossfocus.OPEN"
        const val EXTRA_OPEN = "open"
        private const val TAG = "main"
    }
}
