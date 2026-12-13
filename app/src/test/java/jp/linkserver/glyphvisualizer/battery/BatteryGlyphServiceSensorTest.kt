package jp.linkserver.glyphvisualizer.battery

import android.hardware.Sensor
import android.hardware.SensorManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatteryGlyphServiceSensorTest {
    private val service = Robolectric.buildService(BatteryGlyphService::class.java).get()
    private val manager = RuntimeEnvironment.getApplication().getSystemService(SensorManager::class.java)
    private val sensors = shadowOf(manager)
    private val gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
    private val linear = ShadowSensor.newInstance(Sensor.TYPE_LINEAR_ACCELERATION)
    private val accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    private fun field(name: String) = service.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun start(linearSensor: Sensor?) {
        field("sensorManager").set(service, manager)
        field("charging").setBoolean(service, true)
        field("gravitySensor").set(service, gravity)
        field("linearAccelerationSensor").set(service, linearSensor)
        field("accelerometerSensor").set(service, accelerometer)
        service.javaClass.getDeclaredMethod("startSensorMonitoring").apply { isAccessible = true }.invoke(service)
    }

    private fun gravitySample(z: Float) {
        service.onSensorChanged(SensorEventBuilder.newBuilder()
            .setSensor(gravity)
            .setValues(floatArrayOf(0f, 0f, z))
            .build())
    }

    @After fun stop() {
        service.javaClass.getDeclaredMethod("stopSensorMonitoring").apply { isAccessible = true }.invoke(service)
    }

    @Test fun linearSensorNeedsOnlyInitialGravityOnEachChargingSession() {
        repeat(2) {
            start(linear)
            assertTrue(sensors.hasListener(service, gravity))
            assertFalse(field("hasGravitySample").getBoolean(service))
            gravitySample(-9.8f)
            assertTrue(field("hasGravitySample").getBoolean(service))
            assertFalse(sensors.hasListener(service, gravity))
            assertTrue(sensors.hasListener(service, linear))
            assertTrue(sensors.hasListener(service, accelerometer))
            stop()
            assertFalse(sensors.hasListener(service))
        }
    }

    @Test fun accelerometerFallbackKeepsTrackingGravity() {
        start(null)
        gravitySample(-9.8f)
        gravitySample(-9.6f)
        assertTrue(sensors.hasListener(service, gravity))
        assertTrue(sensors.hasListener(service, accelerometer))
        assertArrayEquals(floatArrayOf(0f, 0f, -9.6f), field("gravity").get(service) as FloatArray, 0f)
    }
}
