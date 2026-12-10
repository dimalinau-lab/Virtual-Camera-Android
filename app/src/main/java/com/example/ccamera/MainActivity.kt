package com.example.ccamera

import android.Manifest
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.ccamera.databinding.ActivityMainBinding
import com.example.ccamera.databinding.SheetOneuiSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PIP_ACTION_FLIP_CAMERA = "com.example.ccamera.PIP_ACTION_FLIP_CAMERA"
        private const val PIP_ACTION_TOGGLE_MIC = "com.example.ccamera.PIP_ACTION_TOGGLE_MIC"
        private const val PIP_ACTION_STOP = "com.example.ccamera.PIP_ACTION_STOP"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var gestureDetector: GestureDetector
    private lateinit var updateManager: UpdateManager
    private var availableUpdate: UpdateManager.UpdateInfo? = null

    private var cameraService: FloatingCameraService? = null
    private var isServiceBound = false
    private var isFloatingEnabled = true
    private var isNavigatingToSettings = false

    private var isZenUiHidden = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var gyroscope: Sensor? = null
    private var isAutoDimmingEnabled = false
    private var lastAccelX = 0f
    private var lastAccelY = 0f
    private var lastAccelZ = 0f
    private var hasInitialAccel = false
    private var lastMotionTime = 0L

    private val motionSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null) return
            if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                if (!hasInitialAccel) {
                    lastAccelX = x
                    lastAccelY = y
                    lastAccelZ = z
                    hasInitialAccel = true
                    return
                }
                val delta = Math.abs(x - lastAccelX) + Math.abs(y - lastAccelY) + Math.abs(z - lastAccelZ)
                lastAccelX = x
                lastAccelY = y
                lastAccelZ = z

                if (delta > 0.40f) {
                    onDeviceMoved()
                }
            } else if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val rotSpeed = Math.sqrt((gx * gx + gy * gy + gz * gz).toDouble()).toFloat()
                if (rotSpeed > 0.18f) {
                    onDeviceMoved()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun onDeviceMoved() {
        val now = System.currentTimeMillis()
        if (now - lastMotionTime < 600) return
        lastMotionTime = now

        if (binding.blackoutOverlay.visibility == View.VISIBLE) {
            disableBlackout()
            Toast.makeText(this, getString(R.string.motion_detected), Toast.LENGTH_SHORT).show()
        } else if (isAutoDimmingEnabled && cameraService?.isStreamingActive() == true) {
            scheduleAutoBlackout()
        }
    }

    private fun startMotionSensor() {
        if (sensorManager == null) {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        }
        val sm = sensorManager ?: return
        accelerometer = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroscope = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        hasInitialAccel = false

        accelerometer?.let {
            sm.registerListener(motionSensorListener, it, SensorManager.SENSOR_DELAY_UI)
        }
        gyroscope?.let {
            sm.registerListener(motionSensorListener, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun stopMotionSensor() {
        try {
            sensorManager?.unregisterListener(motionSensorListener)
        } catch (_: Exception) {}
    }

    private val autoBlackoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val autoBlackoutRunnable = Runnable {
        if (isAutoDimmingEnabled && cameraService?.isStreamingActive() == true && binding.blackoutOverlay.visibility != View.VISIBLE) {
            enableBlackout()
            Toast.makeText(this, getString(R.string.eco_blackout_tip), Toast.LENGTH_SHORT).show()
        }
    }

    private fun scheduleAutoBlackout() {
        autoBlackoutHandler.removeCallbacks(autoBlackoutRunnable)
        if (isAutoDimmingEnabled) {
            autoBlackoutHandler.postDelayed(autoBlackoutRunnable, 30_000L)
        }
    }

    private fun cancelAutoBlackout() {
        autoBlackoutHandler.removeCallbacks(autoBlackoutRunnable)
    }

    private fun updateEcoBlackoutUI() {
        binding.ecoRingOuter.alpha = if (isAutoDimmingEnabled) 1.0f else 0.72f
        binding.btnEcoBlackout.imageTintList = ColorStateList.valueOf(
            if (isAutoDimmingEnabled) Color.parseColor("#6EE7B7") else Color.parseColor("#9CA3AF")
        )
        binding.tvEcoLabel.setTextColor(
            Color.parseColor(if (isAutoDimmingEnabled) "#A1AAB8" else "#71717A")
        )
    }

    private var isBottomPanelHidden = false

    private fun hideBottomPanel() {
        if (isBottomPanelHidden) return
        isBottomPanelHidden = true
        binding.bottomPanelContainer.animate()
            .translationY(300f)
            .alpha(0f)
            .setDuration(220)
            .withEndAction {
                binding.bottomPanelContainer.visibility = View.GONE
                binding.btnShowBottomPanel.visibility = View.VISIBLE
                binding.btnShowBottomPanel.alpha = 0f
                binding.btnShowBottomPanel.translationY = 40f
                binding.btnShowBottomPanel.animate().translationY(0f).alpha(1f).setDuration(180).start()
            }
            .start()
    }

    private fun showBottomPanel() {
        if (!isBottomPanelHidden) return
        isBottomPanelHidden = false
        binding.btnShowBottomPanel.animate().alpha(0f).setDuration(150).withEndAction {
            binding.btnShowBottomPanel.visibility = View.GONE
        }.start()

        binding.bottomPanelContainer.visibility = View.VISIBLE
        binding.bottomPanelContainer.translationY = 300f
        binding.bottomPanelContainer.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220)
            .start()
    }

    private lateinit var scaleGestureDetector: ScaleGestureDetector

    private fun showZenUi() {
        isZenUiHidden = false
        binding.topBarLayout.animate().alpha(1f).setDuration(220).withStartAction {
            binding.topBarLayout.visibility = View.VISIBLE
        }.start()
        if (!isBottomPanelHidden) {
            binding.bottomPanelContainer.animate().alpha(1f).translationY(0f).setDuration(220).withStartAction {
                binding.bottomPanelContainer.visibility = View.VISIBLE
            }.start()
        } else {
            binding.btnShowBottomPanel.visibility = View.VISIBLE
        }
    }

    private fun hideZenUi() {
        isZenUiHidden = true
        binding.topBarLayout.animate().alpha(0f).setDuration(220).withEndAction {
            binding.topBarLayout.visibility = View.INVISIBLE
        }.start()
        binding.bottomPanelContainer.animate().alpha(0f).setDuration(220).withEndAction {
            binding.bottomPanelContainer.visibility = View.INVISIBLE
        }.start()
        binding.btnShowBottomPanel.visibility = View.GONE
    }

    fun updateLensBar() {
        val service = cameraService ?: return
        val status = service.getStatus()
        val lenses = status.availableLenses
        val currentLens = status.currentLens
        val currentUnit = status.currentCameraUnit
        val currentFacing = service.currentCameraFacing

        binding.lensBarLayout.post {
            binding.lensBarLayout.removeAllViews()
            if (lenses.isEmpty()) {
                binding.lensBarLayout.visibility = View.GONE
                return@post
            }
            binding.lensBarLayout.visibility = View.VISIBLE

            for (lens in lenses) {
                val tv = TextView(this).apply {
                    val isSelected = when {
                        lens.equals("front", ignoreCase = true) || lens.equals("селфи", ignoreCase = true) ->
                            currentFacing == "front"
                        currentFacing == "front" -> false
                        lens == "0.5x" -> (currentLens == "0.5x" || currentUnit == "0.5x" || currentUnit == "50" || currentUnit == "58")
                        lens == "macro" -> (currentLens == "macro" || currentUnit == "macro" || currentUnit == "54")
                        lens == "1x" -> (currentLens == "1x" || currentUnit == "0" || currentUnit == "1.0x" || (currentLens.isEmpty() && currentUnit != "0.5x" && currentUnit != "macro"))
                        else -> lens.equals(currentLens, ignoreCase = true)
                    }
                    text = when (lens.lowercase()) {
                        "macro" -> getString(R.string.lens_macro)
                        "front", "селфи", "фронт" -> getString(R.string.lens_front)
                        else -> lens
                    }
                    textSize = 11.5f
                    gravity = android.view.Gravity.CENTER
                    minWidth = (42 * resources.displayMetrics.density).toInt()
                    setPadding(
                        (12 * resources.displayMetrics.density).toInt(),
                        (6 * resources.displayMetrics.density).toInt(),
                        (12 * resources.displayMetrics.density).toInt(),
                        (6 * resources.displayMetrics.density).toInt()
                    )
                    setTextColor(if (isSelected) Color.parseColor("#0B0D11") else Color.parseColor("#A1AAB8"))
                    if (isSelected) {
                        setBackgroundResource(R.drawable.bg_oneui_lens_active)
                        backgroundTintList = null
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    } else {
                        setBackgroundColor(Color.TRANSPARENT)
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        val m = (2 * resources.displayMetrics.density).toInt()
                        setMargins(m, 0, m, 0)
                    }
                    layoutParams = lp
                    setOnClickListener {
                        service.setLens(lens)
                        updateLensBar()
                    }
                }
                binding.lensBarLayout.addView(tv)
            }
        }
    }

    private val statusListener = object : FloatingCameraService.ServiceStatusListener {
        override fun onStreamingStatusChanged(isStreaming: Boolean) {
            runOnUiThread {
                updateStreamingStatusUI(isStreaming)
            }
        }

        override fun onStatusUpdated() {
            runOnUiThread {
                updateLensBar()
                cameraService?.let { service ->
                    updateFlipCameraUI(service.currentCameraFacing == "front")
                    updateTorchUI(service.isTorchOn)
                    val st = service.getStatus()
                    if (st.width > 0 && st.height > 0) {
                        setupPreviewSurface(st.width, st.height)
                    }
                    if (service.isStreamingActive()) {
                        updateStreamingStatusUI(true)
                    }
                }
            }
        }

        override fun onBlackoutToggled(isBlackout: Boolean) {
            runOnUiThread {
                if (isBlackout) {
                    enableBlackout()
                } else {
                    disableBlackout()
                }
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                val tempRaw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                val tempC = tempRaw / 10f
                val isHot = tempC >= 42.0f
                val overheatStr = getString(R.string.battery_overheat)
                binding.batteryTempText.text = if (isHot) "${tempC.toInt()}°C $overheatStr" else "${tempC.toInt()}°C"
                val contentColor = Color.parseColor(if (isHot) "#FCA5A5" else "#A1AAB8")
                binding.batteryTempText.setTextColor(contentColor)
                binding.ivBatteryTemp.imageTintList = ColorStateList.valueOf(contentColor)
                binding.batteryTempPill.setBackgroundResource(
                    if (isHot) R.drawable.bg_oneui_pill_hot else R.drawable.bg_oneui_pill
                )
            }
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PIP_ACTION_FLIP_CAMERA -> {
                    cameraService?.switchCamera()
                }
                PIP_ACTION_TOGGLE_MIC -> {
                    val isMuted = cameraService?.toggleMicMute() ?: true
                    updateMuteButtonUI(isMuted)
                    updatePipParams()
                }
                PIP_ACTION_STOP -> {
                    val stopIntent = Intent(this@MainActivity, FloatingCameraService::class.java).apply {
                        action = FloatingCameraService.ACTION_STOP_SERVICE
                    }
                    startService(stopIntent)
                    finish()
                }
            }
        }
    }

    private fun getPipActions(): List<RemoteAction> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()

        val actions = mutableListOf<RemoteAction>()

        val flipIntent = Intent(PIP_ACTION_FLIP_CAMERA).setPackage(packageName)
        val flipPending = PendingIntent.getBroadcast(
            this,
            101,
            flipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val flipIcon = Icon.createWithResource(this, R.drawable.ic_switch_camera)
        actions.add(RemoteAction(flipIcon, getString(R.string.action_camera), getString(R.string.action_camera), flipPending))

        val isMuted = cameraService?.isMicMuted() ?: false
        val micIntent = Intent(PIP_ACTION_TOGGLE_MIC).setPackage(packageName)
        val micPending = PendingIntent.getBroadcast(
            this,
            102,
            micIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val micIcon = Icon.createWithResource(this, if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        val micTitle = getString(R.string.action_mic)
        actions.add(RemoteAction(micIcon, micTitle, micTitle, micPending))

        val stopIntent = Intent(PIP_ACTION_STOP).setPackage(packageName)
        val stopPending = PendingIntent.getBroadcast(
            this,
            103,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        actions.add(RemoteAction(stopIcon, getString(R.string.action_close), getString(R.string.action_close), stopPending))

        return actions
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val paramsBuilder = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(9, 16))
                    .setActions(getPipActions())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    paramsBuilder.setAutoEnterEnabled(isFloatingEnabled)
                }
                setPictureInPictureParams(paramsBuilder.build())
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка обновления параметров PiP", e)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? FloatingCameraService.LocalBinder
            cameraService = localBinder?.getService()
            isServiceBound = true

            cameraService?.addStatusListener(statusListener)
            val initStatus = cameraService?.getStatus()
            setupPreviewSurface(
                initStatus?.width?.takeIf { it > 0 } ?: 1920,
                initStatus?.height?.takeIf { it > 0 } ?: 1080
            )
            cameraService?.startCameraOnce()
            isFloatingEnabled = cameraService?.isFloatingOverlayEnabled() ?: isFloatingEnabled
            updateFloatingModeUI(isFloatingEnabled)
            updateMuteButtonUI(cameraService?.isMicMuted() ?: true)
            updateStreamingStatusUI(cameraService?.isStreamingActive() ?: false)
            updateAutoFramingUI(cameraService?.isAutoFramingEnabled ?: false)
            updateStabilizationUI(cameraService?.isStabilization ?: false, cameraService?.hasOis ?: false, cameraService?.hasEis ?: false)
            updateFlipCameraUI(cameraService?.currentCameraFacing == "front")
            updateTorchUI(cameraService?.isTorchOn ?: false)
            updateLensBar()
            updatePipParams()
            Log.i(TAG, "Успешно привязаны к FloatingCameraService")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cameraService?.removeStatusListener(statusListener)
            cameraService = null
            isServiceBound = false
            Log.i(TAG, "Отвязаны от FloatingCameraService")
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
        val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
        if (cameraGranted && audioGranted) {
            startAndBindCameraService()
        } else {
            Toast.makeText(this, getString(R.string.permissions_required), Toast.LENGTH_LONG).show()
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val hasOverlay = Settings.canDrawOverlays(this)
        if (hasOverlay) {
            Toast.makeText(this, getString(R.string.permission_granted_floating), Toast.LENGTH_SHORT).show()
            isFloatingEnabled = true
            cameraService?.setFloatingOverlayEnabled(true)
            saveFloatingPref(true)
            updateFloatingModeUI(true)
        } else {
            Toast.makeText(this, getString(R.string.permission_denied_floating), Toast.LENGTH_SHORT).show()
            isFloatingEnabled = false
            cameraService?.setFloatingOverlayEnabled(false)
            saveFloatingPref(false)
            updateFloatingModeUI(false)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (!isGranted) {
            Log.w(TAG, "Разрешение на уведомления отклонено пользователем")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 1. Принудительный портретный режим
        try {
            if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        } catch (e: Exception) {
            Log.w(TAG, "requestedOrientation suppressed", e)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dockMaxWidthPx = resources.getDimensionPixelSize(R.dimen.dock_max_width)
        if (dockMaxWidthPx > 0) {
            (binding.bottomPanelContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = dockMaxWidthPx
                lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                binding.bottomPanelContainer.layoutParams = lp
            }
            (binding.updateBanner.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = dockMaxWidthPx
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                binding.updateBanner.layoutParams = lp
            }
        }

        // Автоматическое пробуждение / запуск VirtualCam на ПК (WoL / USB / Wi-Fi)
        PcWakeManager.wakePcOnLaunch(this)
        QrPairingHelper.handleIntent(this, intent)

        // One UI Safe Area Insets (punch-hole, curved edges, bottom gesture bar)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())

            val density = resources.displayMetrics.density
            val minTopPx = (44 * density).toInt()
            val minHorizPx = (16 * density).toInt()

            val safeTop = maxOf(statusBars.top + (8 * density).toInt(), minTopPx)
            val safeLeft = maxOf(statusBars.left, minHorizPx)
            val safeRight = maxOf(statusBars.right, minHorizPx)

            binding.topBarLayout.setPadding(
                safeLeft,
                safeTop,
                safeRight,
                binding.topBarLayout.paddingBottom
            )

            val dockBottomPad = maxOf(navBars.bottom + (12 * density).toInt(), (18 * density).toInt())
            binding.bottomPanelContainer.setPadding(
                binding.bottomPanelContainer.paddingLeft,
                binding.bottomPanelContainer.paddingTop,
                binding.bottomPanelContainer.paddingRight,
                dockBottomPad
            )

            val showLp = binding.btnShowBottomPanel.layoutParams as? ViewGroup.MarginLayoutParams
            if (showLp != null) {
                showLp.bottomMargin = dockBottomPad
                binding.btnShowBottomPanel.layoutParams = showLp
            }

            windowInsets
        }

        // 1.5. Быстрый жест: одинарный тап для возврата Zen UI (двойной тап отключен по запросу пользователя)
        val previewGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isZenUiHidden) {
                    showZenUi()
                }
                return true
            }
        })

        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val service = cameraService ?: return false
                val status = service.getStatus()
                val factor = detector.scaleFactor
                val targetZoom = (status.currentZoom * factor).coerceIn(status.minZoom, status.maxZoom)
                service.setZoomRatio(targetZoom)
                updateLensBar()
                return true
            }
        })

        binding.viewFinder.setOnTouchListener { v, event ->
            scaleGestureDetector.onTouchEvent(event)
            previewGestureDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP) {
                v.performClick()
            }
            true
        }

        // 2. Выход из блэкаута по касанию любого места экрана
        binding.blackoutOverlay.setOnClickListener {
            disableBlackout()
        }
        binding.blackoutOverlay.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_DOWN) {
                disableBlackout()
                v.performClick()
            }
            true
        }

        binding.btnOpenSettings.setOnClickListener {
            showSettingsBottomSheet()
        }

        binding.btnHideBottomPanel.setOnClickListener {
            hideBottomPanel()
        }

        binding.btnShowBottomPanel.setOnClickListener {
            showBottomPanel()
        }

        val flipClick = View.OnClickListener {
            val service = cameraService ?: return@OnClickListener
            service.switchCamera()
            val isFront = (service.currentCameraFacing == "front")
            updateFlipCameraUI(isFront)
            binding.viewFinder.postDelayed({
                updateLensBar()
                updateFlipCameraUI(service.currentCameraFacing == "front")
                updateTorchUI(service.isTorchOn)
            }, 280)
            Toast.makeText(this, if (isFront) getString(R.string.cam_front) else getString(R.string.cam_back), Toast.LENGTH_SHORT).show()
        }
        binding.btnFlipCameraContainer.setOnClickListener(flipClick)
        binding.btnFlipCamera.setOnClickListener(flipClick)

        val torchClick = View.OnClickListener {
            val service = cameraService ?: return@OnClickListener
            if (service.currentCameraFacing == "front") {
                Toast.makeText(this, getString(R.string.torch_back_only), Toast.LENGTH_SHORT).show()
                return@OnClickListener
            }
            service.toggleTorch()
            updateTorchUI(service.isTorchOn)
            Toast.makeText(this, if (service.isTorchOn) getString(R.string.torch_on) else getString(R.string.torch_off), Toast.LENGTH_SHORT).show()
        }
        binding.btnTorchTile.setOnClickListener(torchClick)
        binding.btnTorch.setOnClickListener(torchClick)

        val autoFrameClick = View.OnClickListener {
            val service = cameraService ?: return@OnClickListener
            val newState = !service.isAutoFramingEnabled
            service.setAutoFramingEnabled(newState)
            updateAutoFramingUI(newState)
            Toast.makeText(this, if (newState) getString(R.string.autoframing_on) else getString(R.string.autoframing_off), Toast.LENGTH_SHORT).show()
        }
        binding.btnAutoFramingTile.setOnClickListener(autoFrameClick)
        binding.btnAutoFraming.setOnClickListener(autoFrameClick)

        val stabClick = View.OnClickListener {
            val service = cameraService ?: return@OnClickListener
            val newState = !service.isStabilization
            service.setStabilizationEnabled(newState)
            updateStabilizationUI(newState, service.hasOis, service.hasEis)
            val tag = when {
                service.hasOis && service.hasEis -> " (OIS + EIS)"
                service.hasOis -> " (OIS)"
                service.hasEis -> " (EIS)"
                else -> ""
            }
            Toast.makeText(this, if (newState) getString(R.string.stabilization_on, tag) else getString(R.string.stabilization_off), Toast.LENGTH_SHORT).show()
        }
        binding.btnStabilizationTile.setOnClickListener(stabClick)
        binding.btnStabilization.setOnClickListener(stabClick)

        val pipClick = View.OnClickListener {
            toggleFloatingMode()
        }
        val pipLongClick = View.OnLongClickListener {
            if (isFloatingEnabled) {
                if (Settings.canDrawOverlays(this)) {
                    cameraService?.showFloatingOverlay()
                    moveTaskToBack(true)
                } else {
                    requestOverlayPermission()
                }
            } else {
                Toast.makeText(this, getString(R.string.overlay_enable_tip), Toast.LENGTH_SHORT).show()
            }
            true
        }
        binding.btnFloatingModeTile.setOnClickListener(pipClick)
        binding.btnFloatingMode.setOnClickListener(pipClick)
        binding.btnFloatingModeTile.setOnLongClickListener(pipLongClick)
        binding.btnFloatingMode.setOnLongClickListener(pipLongClick)

        val ecoClick = View.OnClickListener {
            cameraService?.toggleBlackout()
        }
        val ecoLongClick = View.OnLongClickListener {
            isAutoDimmingEnabled = !isAutoDimmingEnabled
            updateEcoBlackoutUI()
            if (isAutoDimmingEnabled) {
                scheduleAutoBlackout()
                Toast.makeText(this, getString(R.string.gyro_eco_on), Toast.LENGTH_SHORT).show()
            } else {
                cancelAutoBlackout()
                if (binding.blackoutOverlay.visibility == View.VISIBLE) {
                    disableBlackout()
                }
                Toast.makeText(this, getString(R.string.gyro_eco_off), Toast.LENGTH_SHORT).show()
            }
            true
        }
        binding.btnEcoBlackoutContainer.setOnClickListener(ecoClick)
        binding.btnEcoBlackout.setOnClickListener(ecoClick)
        binding.btnEcoBlackoutContainer.setOnLongClickListener(ecoLongClick)
        binding.btnEcoBlackout.setOnLongClickListener(ecoLongClick)

        val micClick = View.OnClickListener {
            val isMuted = cameraService?.toggleMicMute() ?: true
            updateMuteButtonUI(isMuted)
        }
        binding.btnMuteMicContainer.setOnClickListener(micClick)
        binding.btnMuteMic.setOnClickListener(micClick)

        // Отложенная проверка обновлений (через 2.5 сек), чтобы не тормозить холодный старт камеры и UI
        updateManager = UpdateManager(this)
        binding.root.postDelayed({
            if (!isFinishing && !isDestroyed) {
                checkAppUpdates()
            }
        }, 2500L)

        binding.btnDismissUpdate.setOnClickListener {
            binding.updateBanner.visibility = View.GONE
        }

        binding.updateBanner.setOnClickListener {
            val update = availableUpdate ?: return@setOnClickListener
            startApkUpdate(update)
        }

        val filter = IntentFilter().apply {
            addAction(PIP_ACTION_FLIP_CAMERA)
            addAction(PIP_ACTION_TOGGLE_MIC)
            addAction(PIP_ACTION_STOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(pipReceiver, filter)
        }

        val prefs = getSharedPreferences("vcam_camera_prefs", Context.MODE_PRIVATE)
        isFloatingEnabled = prefs.getBoolean("pref_floating_enabled", true)
        updateFloatingModeUI(isFloatingEnabled)

        updateMuteButtonUI(cameraService?.isMicMuted() ?: false)
        updateEcoBlackoutUI()
        checkAndRequestPermissions()
    }

    private fun getSafeDrawable(resId: Int): android.graphics.drawable.Drawable? {
        return try {
            AppCompatResources.getDrawable(this, resId)
        } catch (_: Exception) {
            try {
                ContextCompat.getDrawable(this, resId)
            } catch (_: Exception) {
                AppCompatResources.getDrawable(this, R.drawable.ic_floating_window)
            }
        }
    }

    private fun updateFloatingModeUI(enabled: Boolean) {
        val drawableRes = if (enabled) R.drawable.ic_floating_window else R.drawable.ic_floating_window_off
        val iconDrawable = getSafeDrawable(drawableRes)

        binding.btnFloatingMode.setImageDrawable(iconDrawable)
        val fg = Color.parseColor(if (enabled) "#93C5FD" else "#A1AAB8")
        binding.btnFloatingMode.imageTintList = ColorStateList.valueOf(fg)
        binding.tvFloatingModeLabel.setTextColor(fg)
        binding.btnFloatingModeTile.setBackgroundResource(
            if (enabled) R.drawable.bg_oneui_tile_active_blue else R.drawable.bg_oneui_tile
        )
        binding.btnFloatingModeTile.contentDescription = if (enabled) "Работа поверх приложений: ВКЛ" else "Работа поверх приложений: ВЫКЛ"

        updatePipParams()
    }

    private fun toggleFloatingMode() {
        val newState = !isFloatingEnabled
        if (newState && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.grant_overlay_permission), Toast.LENGTH_SHORT).show()
            requestOverlayPermission()
            return
        }

        isFloatingEnabled = newState
        cameraService?.setFloatingOverlayEnabled(newState)
        saveFloatingPref(newState)
        updateFloatingModeUI(newState)

        if (newState) {
            Toast.makeText(this, getString(R.string.floating_on_tip), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.floating_off_tip), Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestOverlayPermission() {
        isNavigatingToSettings = true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermissionLauncher.launch(intent)
    }

    private fun saveFloatingPref(enabled: Boolean) {
        try {
            val prefs = getSharedPreferences("vcam_camera_prefs", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("pref_floating_enabled", enabled).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка сохранения pref_floating_enabled", e)
        }
    }

    private fun updateMuteButtonUI(isMuted: Boolean) {
        if (isMuted) {
            binding.btnMuteMic.setImageResource(R.drawable.ic_mic_off)
            binding.btnMuteMic.setBackgroundResource(R.drawable.bg_oneui_circle_btn_red)
            binding.btnMuteMic.imageTintList = ColorStateList.valueOf(Color.WHITE)
            binding.tvMicLabel.setText(R.string.label_mic_muted)
            binding.tvMicLabel.setTextColor(Color.parseColor("#FCA5A5"))
        } else {
            binding.btnMuteMic.setImageResource(R.drawable.ic_mic)
            binding.btnMuteMic.setBackgroundResource(R.drawable.bg_oneui_circle_btn)
            binding.btnMuteMic.imageTintList = ColorStateList.valueOf(Color.parseColor("#F7F9FC"))
            binding.tvMicLabel.setText(R.string.label_mic)
            binding.tvMicLabel.setTextColor(Color.parseColor("#A1AAB8"))
        }
        updatePipParams()
    }

    private fun updateAutoFramingUI(enabled: Boolean) {
        val fg = Color.parseColor(if (enabled) "#93C5FD" else "#A1AAB8")
        binding.btnAutoFraming.imageTintList = ColorStateList.valueOf(fg)
        binding.tvAutoFramingLabel.setTextColor(fg)
        binding.btnAutoFramingTile.setBackgroundResource(
            if (enabled) R.drawable.bg_oneui_tile_active_blue else R.drawable.bg_oneui_tile
        )
    }

    private fun updateStabilizationUI(enabled: Boolean, hasOis: Boolean = true, hasEis: Boolean = true) {
        val fg = Color.parseColor(if (enabled) "#93C5FD" else "#A1AAB8")
        binding.btnStabilization.imageTintList = ColorStateList.valueOf(fg)
        binding.tvStabilizationLabel.setTextColor(fg)
        binding.btnStabilizationTile.setBackgroundResource(
            if (enabled) R.drawable.bg_oneui_tile_active_blue else R.drawable.bg_oneui_tile
        )
    }

    private fun updateFlipCameraUI(isFront: Boolean) {
        binding.btnFlipCamera.setBackgroundResource(
            if (isFront) R.drawable.bg_oneui_circle_btn_active else R.drawable.bg_oneui_circle_btn
        )
        binding.btnFlipCamera.imageTintList = ColorStateList.valueOf(
            Color.parseColor(if (isFront) "#93C5FD" else "#F7F9FC")
        )
        binding.tvFlipLabel.setText(if (isFront) R.string.label_cam_front else R.string.label_cam_main)
        binding.tvFlipLabel.setTextColor(Color.parseColor(if (isFront) "#93C5FD" else "#A1AAB8"))
    }

    private fun updateTorchUI(isTorchOn: Boolean) {
        binding.btnTorchTile.post {
            val fg = Color.parseColor(if (isTorchOn) "#FCD34D" else "#A1AAB8")
            binding.btnTorch.imageTintList = ColorStateList.valueOf(fg)
            binding.tvTorchLabel.setTextColor(fg)
            binding.btnTorchTile.setBackgroundResource(
                if (isTorchOn) R.drawable.bg_oneui_tile_active_amber else R.drawable.bg_oneui_tile
            )
        }
    }

    private fun updateStreamingStatusUI(isStreaming: Boolean) {
        if (isStreaming) {
            val st = cameraService?.getStatus()
            if (st != null && st.width > 0 && st.height > 0 && st.currentFps > 0) {
                val resP = minOf(st.width, st.height)
                binding.statusText.text = getString(R.string.status_streaming_compact, resP, st.currentFps)
            } else {
                binding.statusText.setText(R.string.status_streaming)
            }
            binding.statusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#12B76A"))
            showZenUi()
        } else {
            binding.statusText.setText(R.string.status_waiting_pc)
            binding.statusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
            cancelAutoBlackout()
            if (binding.blackoutOverlay.visibility == View.VISIBLE) {
                disableBlackout()
            }
            showZenUi()
        }
    }

    private fun enableBlackout() {
        binding.blackoutOverlay.visibility = View.VISIBLE
        val lp = window.attributes
        lp.screenBrightness = 0.0f
        window.attributes = lp
        cancelAutoBlackout()
    }

    override fun onStart() {
        super.onStart()
        try {
            registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {}
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted && audioGranted) {
            startAndBindCameraService()
        }
    }

    override fun onResume() {
        super.onResume()
        isNavigatingToSettings = false
        if (isServiceBound) {
            cameraService?.startCameraOnce()
        }
        startMotionSensor()
        updateEcoBlackoutUI()
        if (isAutoDimmingEnabled && cameraService?.isStreamingActive() == true) {
            scheduleAutoBlackout()
        }
    }

    override fun onPause() {
        super.onPause()
        stopMotionSensor()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isFloatingEnabled) {
            if (Settings.canDrawOverlays(this)) {
                cameraService?.showFloatingOverlay()
            } else {
                enterPipMode()
            }
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val paramsBuilder = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(9, 16))
                    .setActions(getPipActions())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    paramsBuilder.setAutoEnterEnabled(true)
                }
                enterPictureInPictureMode(paramsBuilder.build())
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка входа в PiP режим", e)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)

        if (isInPictureInPictureMode) {
            binding.blackoutOverlay.visibility = View.GONE
            binding.topBarLayout.visibility = View.GONE
            binding.bottomPanelContainer.visibility = View.GONE
            supportActionBar?.hide()
        } else {
            binding.topBarLayout.visibility = View.VISIBLE
            if (!isBottomPanelHidden) {
                binding.bottomPanelContainer.visibility = View.VISIBLE
                binding.btnShowBottomPanel.visibility = View.GONE
            } else {
                binding.bottomPanelContainer.visibility = View.GONE
                binding.btnShowBottomPanel.visibility = View.VISIBLE
            }
            supportActionBar?.show()
            updatePipParams()
        }
    }

    private var previewSurfaceW: Int = 0
    private var previewSurfaceH: Int = 0
    private var isPreviewLayoutListenerAttached = false

    private fun applyPreviewSurfaceLayout(surfaceView: SurfaceView, bufW: Int, bufH: Int) {
        val containerW = binding.viewFinder.width
        val containerH = binding.viewFinder.height
        if (containerW <= 0 || containerH <= 0 || bufW <= 0 || bufH <= 0) return

        val targetAspect = bufW.toFloat() / bufH.toFloat()
        val containerAspect = containerW.toFloat() / containerH.toFloat()
        val (viewW, viewH) = if (containerAspect < targetAspect) {
            Pair(containerW, Math.round(containerW / targetAspect))
        } else {
            Pair(Math.round(containerH * targetAspect), containerH)
        }

        val currentLp = surfaceView.layoutParams as? android.widget.FrameLayout.LayoutParams
        if (currentLp == null || currentLp.width != viewW || currentLp.height != viewH || currentLp.gravity != android.view.Gravity.CENTER) {
            surfaceView.layoutParams = android.widget.FrameLayout.LayoutParams(
                viewW,
                viewH,
                android.view.Gravity.CENTER
            )
        }
    }

    private fun setupPreviewSurface(width: Int = 1280, height: Int = 720) {
        binding.viewFinder.post {
            val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            // Фиксируем буфер превью на 720p с точным 16:9 аспектом: все режимы (720p/1080p/4K) имеют 16:9,
            // что исключает пересоздание Surface и сбои Camera2 при смене разрешения, а также разгружает ISP в 4K.
            val normW = 1280
            val normH = if (width > 0 && height > 0) Math.round(1280f * height / width) else 720
            val (bufW, bufH) = if (isPortrait) Pair(normH, normW) else Pair(normW, normH)

            val existing = binding.viewFinder.getChildAt(0) as? SurfaceView
            val surfaceView = existing ?: SurfaceView(this).also { sv ->
                sv.holder.setKeepScreenOn(true)
                previewSurfaceW = bufW
                previewSurfaceH = bufH
                sv.holder.setFixedSize(bufW, bufH)
                sv.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        Log.i(TAG, "Экранный SurfaceHolder создан: ${holder.surface}")
                        cameraService?.setPreviewDisplaySurface(holder.surface)
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                        if (holder.surface.isValid) {
                            cameraService?.setPreviewDisplaySurface(holder.surface)
                        }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        Log.i(TAG, "Экранный SurfaceHolder уничтожен")
                        cameraService?.setPreviewDisplaySurface(null)
                    }
                })
                binding.viewFinder.removeAllViews()
                val initLp = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.Gravity.CENTER
                )
                val containerW = binding.viewFinder.width
                val containerH = binding.viewFinder.height
                if (containerW > 0 && containerH > 0 && bufW > 0 && bufH > 0) {
                    val targetAspect = bufW.toFloat() / bufH.toFloat()
                    val containerAspect = containerW.toFloat() / containerH.toFloat()
                    if (containerAspect < targetAspect) {
                        initLp.width = containerW
                        initLp.height = Math.round(containerW / targetAspect)
                    } else {
                        initLp.width = Math.round(containerH * targetAspect)
                        initLp.height = containerH
                    }
                }
                binding.viewFinder.addView(sv, initLp)
            }

            if (!isPreviewLayoutListenerAttached) {
                isPreviewLayoutListenerAttached = true
                binding.viewFinder.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    val newW = right - left
                    val newH = bottom - top
                    val oldW = oldRight - oldLeft
                    val oldH = oldBottom - oldTop
                    if ((newW != oldW || newH != oldH) && previewSurfaceW > 0 && previewSurfaceH > 0) {
                        (binding.viewFinder.getChildAt(0) as? SurfaceView)?.let { sv ->
                            applyPreviewSurfaceLayout(sv, previewSurfaceW, previewSurfaceH)
                        }
                    }
                }
            }

            if (previewSurfaceW != bufW || previewSurfaceH != bufH) {
                previewSurfaceW = bufW
                previewSurfaceH = bufH
                surfaceView.holder.setFixedSize(bufW, bufH)
            }
            applyPreviewSurfaceLayout(surfaceView, bufW, bufH)

            if (surfaceView.holder.surface.isValid) {
                cameraService?.setPreviewDisplaySurface(surfaceView.holder.surface)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            return
        }
        if (!isFloatingEnabled) {
            Log.i(TAG, "Сворачивание при выключенном режиме поверх приложений -> полная остановка сервиса и камеры")
            cameraService?.stopSelfGracefully()
        }
        if (isServiceBound) {
            cameraService?.removeStatusListener(statusListener)
            cameraService?.setPreviewDisplaySurface(null)
            unbindService(serviceConnection)
            isServiceBound = false
        }
    }

    private fun checkAndRequestPermissions() {
        val permissionsToRequest = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }

        if (permissionsToRequest.isNotEmpty()) {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        } else {
            startAndBindCameraService()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (isFloatingEnabled && !Settings.canDrawOverlays(this)) {
            try {
                Toast.makeText(this, "Предоставьте разрешение для оверлей-виджета", Toast.LENGTH_LONG).show()
                requestOverlayPermission()
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка открытия настроек оверлея", e)
            }
        }

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                isNavigatingToSettings = true
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось открыть диалог оптимизации батареи", e)
            }
        }
    }

    private fun startAndBindCameraService() {
        if (isServiceBound) return
        val serviceIntent = Intent(this, FloatingCameraService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            bindService(serviceIntent, serviceConnection, BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка запуска FloatingCameraService", e)
        }
    }

    private fun disableBlackout() {
        binding.blackoutOverlay.visibility = View.GONE
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        cameraService?.setBlackoutEnabled(false)
        if (cameraService?.isStreamingActive() == true && isAutoDimmingEnabled) {
            scheduleAutoBlackout()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            if (binding.blackoutOverlay.visibility == View.VISIBLE) {
                disableBlackout()
                return true
            }
            if (isZenUiHidden) {
                showZenUi()
            }
            if (cameraService?.isStreamingActive() == true) {
                scheduleAutoBlackout()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun checkAppUpdates() {
        updateManager.checkForUpdate { info ->
            if (info != null && info.hasUpdate) {
                availableUpdate = info
                val sizeStr = if (info.apkSize > 0) " (${formatSize(info.apkSize)})" else ""
                binding.tvUpdateTitle.text = getString(R.string.update_available_title, info.latestVersion)
                binding.tvUpdateDesc.text = getString(R.string.update_tap_to_install, sizeStr)
                binding.updateBanner.visibility = View.VISIBLE
            }
        }
    }

    private fun startApkUpdate(update: UpdateManager.UpdateInfo) {
        isNavigatingToSettings = true
        binding.updateProgressBar.visibility = View.VISIBLE
        binding.updateProgressBar.progress = 0
        binding.tvUpdateDesc.setText(R.string.update_downloading)
        binding.updateBanner.isClickable = false

        updateManager.downloadAndInstall(
            update,
            onProgress = { progress, downloaded, total ->
                binding.updateProgressBar.progress = progress
                val dlMb = (downloaded / (1024f * 1024f))
                val totMb = (total / (1024f * 1024f))
                binding.tvUpdateDesc.text = getString(R.string.update_download_progress, progress, dlMb, totMb)
                if (progress >= 100) {
                    binding.tvUpdateDesc.setText(R.string.update_launching)
                }
            },
            onError = { error ->
                binding.updateProgressBar.visibility = View.GONE
                binding.tvUpdateDesc.text = getString(R.string.update_error, error)
                binding.updateBanner.isClickable = true
                Toast.makeText(this, getString(R.string.update_error_toast, error), Toast.LENGTH_LONG).show()
            },
            onPermissionRequired = {
                binding.updateProgressBar.visibility = View.GONE
                binding.tvUpdateDesc.text = getString(R.string.update_tap_to_install, formatSize(update.apkSize))
                binding.updateBanner.isClickable = true
            }
        )
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return ""
        val mb = bytes / (1024f * 1024f)
        return String.format("%.1f MB", mb)
    }

    private fun showSettingsBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = SheetOneuiSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.skipCollapsed = true
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }

        fun renderSecurityState() {
            val strictActive = !StreamAuthHelper.isLegacyTcpAllowed(this)
            sheetBinding.btnSecStrict.setBackgroundResource(
                if (strictActive) R.drawable.bg_oneui_seg_active else android.R.color.transparent
            )
            sheetBinding.btnSecStrict.setTextColor(
                Color.parseColor(if (strictActive) "#FFFFFF" else "#A1AAB8")
            )
            sheetBinding.btnSecOpen.setBackgroundResource(
                if (!strictActive) R.drawable.bg_oneui_seg_active else android.R.color.transparent
            )
            sheetBinding.btnSecOpen.setTextColor(
                Color.parseColor(if (!strictActive) "#FFFFFF" else "#A1AAB8")
            )
        }

        fun renderLangState() {
            val cur = LocaleHelper.getSavedLanguage(this)
            val map = listOf(
                sheetBinding.btnLangAuto to "system",
                sheetBinding.btnLangRu to "ru",
                sheetBinding.btnLangUk to "uk",
                sheetBinding.btnLangEn to "en"
            )
            for ((view, code) in map) {
                val active = (cur == code) || (code == "system" && cur.isBlank())
                view.setBackgroundResource(
                    if (active) R.drawable.bg_oneui_lang_item_active else R.drawable.bg_oneui_lang_item
                )
                view.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#A1AAB8"))
            }
        }

        fun renderPairedClients() {
            val clients = PairingManager.getPairedClients(this)
            sheetBinding.tvPairedTitle.text = getString(R.string.paired_pcs_title, clients.size)
            sheetBinding.pairedClientsList.removeAllViews()
            if (clients.isEmpty()) {
                sheetBinding.tvPairedEmpty.visibility = View.VISIBLE
                sheetBinding.btnRevokeAllClients.visibility = View.GONE
                return
            }
            sheetBinding.tvPairedEmpty.visibility = View.GONE
            sheetBinding.btnRevokeAllClients.visibility = View.VISIBLE

            val density = resources.displayMetrics.density
            clients.forEachIndexed { idx, entry ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
                }
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val nameTv = TextView(this).apply {
                    text = entry.clientId
                    setTextColor(Color.parseColor("#F7F9FC"))
                    textSize = 12.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                val tokenTail = if (entry.token.length >= 4) "…${entry.token.takeLast(4)}" else entry.token
                val subTv = TextView(this).apply {
                    text = tokenTail
                    setTextColor(Color.parseColor("#A1AAB8"))
                    textSize = 11f
                    typeface = android.graphics.Typeface.MONOSPACE
                }
                infoCol.addView(nameTv)
                infoCol.addView(subTv)

                val revokeTv = TextView(this).apply {
                    text = getString(R.string.paired_pc_revoke_action)
                    setTextColor(Color.parseColor("#FCA5A5"))
                    textSize = 11f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_oneui_revoke_btn)
                    setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        confirmRevokeClient(entry.clientId) {
                            renderPairedClients()
                        }
                    }
                }
                row.addView(infoCol)
                row.addView(revokeTv)
                sheetBinding.pairedClientsList.addView(row)

                if (idx < clients.lastIndex) {
                    val divider = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            maxOf(1, density.toInt())
                        )
                        setBackgroundColor(Color.parseColor("#12FFFFFF"))
                    }
                    sheetBinding.pairedClientsList.addView(divider)
                }
            }
        }

        renderSecurityState()
        renderLangState()
        renderPairedClients()

        sheetBinding.btnCloseSettingsSheet.setOnClickListener { dialog.dismiss() }

        sheetBinding.btnSecStrict.setOnClickListener {
            if (StreamAuthHelper.isLegacyTcpAllowed(this)) {
                StreamAuthHelper.setLegacyTcpAllowed(this, false)
                renderSecurityState()
                Toast.makeText(this, getString(R.string.security_toast_strict_on), Toast.LENGTH_SHORT).show()
            }
        }
        sheetBinding.btnSecOpen.setOnClickListener {
            if (!StreamAuthHelper.isLegacyTcpAllowed(this)) {
                StreamAuthHelper.setLegacyTcpAllowed(this, true)
                renderSecurityState()
                Toast.makeText(this, getString(R.string.security_toast_strict_off), Toast.LENGTH_SHORT).show()
            }
        }

        val langClick = { code: String ->
            LocaleHelper.setLanguage(this, code)
            dialog.dismiss()
            recreate()
        }
        sheetBinding.btnLangAuto.setOnClickListener { langClick("system") }
        sheetBinding.btnLangRu.setOnClickListener { langClick("ru") }
        sheetBinding.btnLangUk.setOnClickListener { langClick("uk") }
        sheetBinding.btnLangEn.setOnClickListener { langClick("en") }

        sheetBinding.btnRevokeAllClients.setOnClickListener {
            PairingManager.revokeAllClients(this)
            renderPairedClients()
            Toast.makeText(this, getString(R.string.paired_pc_revoked_all_toast), Toast.LENGTH_SHORT).show()
        }

        sheetBinding.switchGyroEco.isChecked = isAutoDimmingEnabled
        sheetBinding.switchGyroEco.setOnCheckedChangeListener { _, isChecked ->
            isAutoDimmingEnabled = isChecked
            updateEcoBlackoutUI()
            if (isChecked) {
                scheduleAutoBlackout()
                Toast.makeText(this, getString(R.string.gyro_eco_on), Toast.LENGTH_SHORT).show()
            } else {
                cancelAutoBlackout()
                if (binding.blackoutOverlay.visibility == View.VISIBLE) {
                    disableBlackout()
                }
                Toast.makeText(this, getString(R.string.gyro_eco_off), Toast.LENGTH_SHORT).show()
            }
        }

        val renderBgSurvivalState = {
            val isUnrestricted = DeviceCompat.isIgnoringBatteryOptimizations(this)
            if (isUnrestricted) {
                sheetBinding.tvBgStatus.text = getString(R.string.settings_bg_status_ok)
                sheetBinding.tvBgStatus.setTextColor(Color.parseColor("#6EE7B7"))
            } else {
                sheetBinding.tvBgStatus.text = getString(R.string.settings_bg_status_restricted)
                sheetBinding.tvBgStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            val hintRes = when (DeviceCompat.oemFamily()) {
                OemFamily.XIAOMI -> R.string.settings_bg_oem_hint_xiaomi
                OemFamily.BBK_COLOROS, OemFamily.VIVO -> R.string.settings_bg_oem_hint_bbk
                OemFamily.HUAWEI_HONOR -> R.string.settings_bg_oem_hint_huawei
                else -> R.string.settings_bg_oem_hint_generic
            }
            sheetBinding.tvBgOemHint.text = getString(hintRes)
        }
        renderBgSurvivalState()

        sheetBinding.btnOpenBgSettings.setOnClickListener {
            isNavigatingToSettings = true
            DeviceCompat.openOemBackgroundSettings(this)
        }

        dialog.show()
    }

    private fun confirmRevokeClient(clientId: String, onRevoked: (() -> Unit)? = null) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.paired_pc_revoke_title)
            .setMessage(getString(R.string.paired_pc_revoke_msg, clientId))
            .setPositiveButton(R.string.paired_pc_revoke_action) { _, _ ->
                PairingManager.revokeClientById(this, clientId)
                Toast.makeText(this, getString(R.string.paired_pc_revoked_toast, clientId), Toast.LENGTH_SHORT).show()
                onRevoked?.invoke()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        QrPairingHelper.handleIntent(this, intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopMotionSensor()
        cancelAutoBlackout()
        try {
            unregisterReceiver(pipReceiver)
        } catch (_: Exception) {}

        if (isServiceBound) {
            cameraService?.removeStatusListener(statusListener)
            cameraService?.setPreviewDisplaySurface(null)
            unbindService(serviceConnection)
            isServiceBound = false
        }
    }
}
