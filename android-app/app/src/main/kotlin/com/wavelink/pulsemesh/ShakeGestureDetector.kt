package com.wavelink.pulsemesh

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/** Detects a deliberate two-impulse shake using the accelerometer. */
class ShakeGestureDetector(
    context: Context,
    private val onShake: () -> Unit
) : SensorEventListener, AutoCloseable {
    private val manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val linearSensor = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val sensor = linearSensor ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gravity = FloatArray(3)
    private var gravityInitialized = false
    private var firstImpulseAt = 0L
    private var lastImpulseAt = 0L
    private var lastTriggerAt = 0L
    private var closed = false

    fun start(): Boolean {
        val selected = sensor ?: return false
        return manager.registerListener(this, selected, SensorManager.SENSOR_DELAY_GAME)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (closed || event.values.size < 3) return
        val now = SystemClock.elapsedRealtime()
        val acceleration = if (event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
            magnitude(event.values[0], event.values[1], event.values[2])
        } else {
            if (!gravityInitialized) {
                for (i in 0..2) gravity[i] = event.values[i]
                gravityInitialized = true
                return
            }
            for (i in 0..2) gravity[i] = 0.82f * gravity[i] + 0.18f * event.values[i]
            magnitude(
                event.values[0] - gravity[0],
                event.values[1] - gravity[1],
                event.values[2] - gravity[2]
            )
        }
        if (acceleration < IMPULSE_THRESHOLD || now - lastImpulseAt < MIN_IMPULSE_GAP_MS) return
        lastImpulseAt = now
        if (firstImpulseAt != 0L && now - firstImpulseAt <= GESTURE_WINDOW_MS &&
            now - lastTriggerAt >= TRIGGER_COOLDOWN_MS
        ) {
            firstImpulseAt = 0L
            lastTriggerAt = now
            onShake()
        } else {
            firstImpulseAt = now
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun close() {
        if (closed) return
        closed = true
        manager.unregisterListener(this)
    }

    private fun magnitude(x: Float, y: Float, z: Float): Float = sqrt(x * x + y * y + z * z)

    companion object {
        private const val IMPULSE_THRESHOLD = 13.0f
        private const val MIN_IMPULSE_GAP_MS = 180L
        private const val GESTURE_WINDOW_MS = 1_400L
        private const val TRIGGER_COOLDOWN_MS = 2_000L
    }
}
