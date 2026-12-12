package com.m55.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.m55.camera.ui.CameraScreen
import com.m55.camera.ui.theme.M55CameraTheme
import kotlin.math.atan2

class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var viewModel: CameraViewModel
    private val hasCameraPermission = mutableStateOf(false)

    private var resumed = false
    private var orientationListener: OrientationEventListener? = null
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var filteredRollDeg: Float = 0f

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission.value = granted
        if (resumed && granted) viewModel.onResumeWithPermission()
        if (!granted) viewModel.onPause()
    }

    private val microphoneLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // A permission dialog can pause the Activity. Never auto-start a clip in its callback.
        viewModel.microphone(granted, denied = !granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        viewModel = CameraViewModel(applicationContext) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
        hasCameraPermission.value = isCameraPermissionGranted()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation != ORIENTATION_UNKNOWN) {
                    viewModel.onDeviceOrientationChanged(orientation)
                }
            }
        }

        setContent {
            M55CameraTheme {
                CameraScreen(
                    viewModel = viewModel,
                    hasPermission = hasCameraPermission.value,
                    onRequestPermission = {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onEnableMic = {
                        if (hasMicPermission()) viewModel.microphone(true)
                        else microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onOpenSettings = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        )
                        runCatching { startActivity(intent) }
                    },
                )
            }
        }

        if (!hasCameraPermission.value && savedInstanceState == null) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideSystemBars()
        hasCameraPermission.value = isCameraPermissionGranted()
        orientationListener?.enable()
        accelerometer?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (hasCameraPermission.value) {
            if (!hasMicPermission() && viewModel.engineState.value.video.microphone) viewModel.microphone(false, denied = true)
            viewModel.onResumeWithPermission()
        } else viewModel.onPause()
    }

    override fun onPause() {
        resumed = false
        viewModel.onPause()
        orientationListener?.disable()
        sensorManager?.unregisterListener(this)
        super.onPause()
    }

    override fun onDestroy() {
        viewModel.onDestroy()
        super.onDestroy()
    }

    private fun shutterKey(keyCode: Int) = resumed && hasCameraPermission.value && hasWindowFocus() &&
        (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!shutterKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) viewModel.shutter()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        shutterKey(keyCode) || super.onKeyUp(keyCode, event)

    private fun hasMicPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val rawDeg = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
        filteredRollDeg = filteredRollDeg * 0.82f + rawDeg * 0.18f
        viewModel.onRollDegreesChanged(filteredRollDeg)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun isCameraPermissionGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }
}
