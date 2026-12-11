package com.atomoutput.kollatz.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Maps device tilt (accelerometer) to normalized X/Y coordinates (0.0–1.0)
 * for driving the Vector Pad.
 *
 * Roll (left/right tilt) → X axis
 * Pitch (forward/back tilt) → Y axis
 *
 * All sensor processing runs on a dedicated background thread to avoid
 * blocking the main/UI thread. Output is throttled to ~30fps max.
 */
class MotionSensorManager(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Whether an accelerometer is available on this device */
    val isAvailable: Boolean get() = accelerometer != null

    // Background thread for sensor callbacks — keeps main thread free
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    // Reference angles captured at calibration (radians)
    @Volatile private var refRoll = 0f
    @Volatile private var refPitch = 0f

    // Current raw angles
    private var currentRoll = 0f
    private var currentPitch = 0f

    // Smoothed output (0.0–1.0)
    private var smoothX = 0.5f
    private var smoothY = 0.5f

    // Last emitted values — skip callback if delta is negligible
    private var lastEmittedX = 0.5f
    private var lastEmittedY = 0.5f

    // Rate limiting: emit at most every 33ms (~30fps)
    private var lastEmitTimeNs = 0L
    private val minEmitIntervalNs = 33_000_000L  // 33ms

    // Initial calibration state
    private var hasReading = false
    @Volatile private var pendingCalibration = false

    /** Sensitivity 0–100: maps to ±60°..±15° tilt range */
    @Volatile var sensitivity: Int = 50

    /** Smoothing alpha: lower = smoother, higher = more responsive */
    @Volatile var smoothingAlpha: Float = 0.15f

    /**
     * Callback fired with (x, y) in 0.0–1.0 range.
     * Called on background thread — caller must handle thread safety.
     */
    @Volatile var onTiltChanged: ((Float, Float) -> Unit)? = null

    fun start() {
        if (accelerometer == null) return
        smoothX = 0.5f
        smoothY = 0.5f
        lastEmittedX = 0.5f
        lastEmittedY = 0.5f
        lastEmitTimeNs = 0L
        hasReading = false
        pendingCalibration = true

        // Create dedicated background thread for sensor callbacks
        sensorThread = HandlerThread("MotionSensor").also { it.start() }
        sensorHandler = Handler(sensorThread!!.looper)

        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI, sensorHandler)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        onTiltChanged = null
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
    }

    /** Re-zero: current tilt becomes the new center */
    fun calibrate() {
        if (hasReading) {
            refRoll = currentRoll
            refPitch = currentPitch
            smoothX = 0.5f
            smoothY = 0.5f
            lastEmittedX = 0.5f
            lastEmittedY = 0.5f
        } else {
            pendingCalibration = true
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val ax = event.values[0]  // Lateral (roll)
        val ay = event.values[1]  // Forward/back (pitch)
        val az = event.values[2]  // Vertical

        currentRoll = atan2(ax, az)
        currentPitch = atan2(ay, az)

        if (!hasReading || pendingCalibration) {
            hasReading = true
            pendingCalibration = false
            refRoll = currentRoll
            refPitch = currentPitch
            return
        }

        // Rate limit: skip if too soon since last emit
        val now = System.nanoTime()
        if (now - lastEmitTimeNs < minEmitIntervalNs) return

        // Sensitivity → max angle in radians
        val maxAngleDeg = 60f - (sensitivity.coerceIn(0, 100) / 100f) * 45f
        val maxAngle = Math.toRadians(maxAngleDeg.toDouble()).toFloat()

        // Delta from reference → -1..+1
        val dx = ((currentRoll - refRoll) / maxAngle).coerceIn(-1f, 1f)
        val dy = ((currentPitch - refPitch) / maxAngle).coerceIn(-1f, 1f)

        // Map to 0.0–1.0
        val rawX = (dx + 1f) / 2f
        val rawY = (dy + 1f) / 2f

        // Low-pass filter
        val alpha = smoothingAlpha.coerceIn(0.05f, 0.5f)
        smoothX = alpha * rawX + (1f - alpha) * smoothX
        smoothY = alpha * rawY + (1f - alpha) * smoothY

        // Dead zone
        val deadZone = 0.03f
        val outX = if (abs(smoothX - 0.5f) < deadZone) 0.5f else smoothX
        val outY = if (abs(smoothY - 0.5f) < deadZone) 0.5f else smoothY

        // Skip if output hasn't changed meaningfully (~1 CC unit)
        val minDelta = 1f / 127f
        if (abs(outX - lastEmittedX) < minDelta && abs(outY - lastEmittedY) < minDelta) return

        lastEmittedX = outX
        lastEmittedY = outY
        lastEmitTimeNs = now

        onTiltChanged?.invoke(outX, outY)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
