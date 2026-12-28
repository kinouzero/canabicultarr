package app.canabicultarr.prototype

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.canabicultarr.engine.estimateLight
import java.text.NumberFormat
import org.json.JSONObject

internal fun ambientLux(values: FloatArray): Double? =
    values.firstOrNull()?.toDouble()?.takeIf { it.isFinite() && it >= 0 }

internal class PpfdReference private constructor(val lux: Double, val ppfd: Double) {
    companion object {
        fun create(lux: Double?, input: String): PpfdReference? {
            val value = input.trim().replace(',', '.').toDoubleOrNull() ?: return null
            if (lux == null || !lux.isFinite() || lux <= 0 || !value.isFinite() || value <= 0) return null
            return PpfdReference(lux, value)
        }
    }

    fun estimate(reading: Double?): Double? =
        reading?.let { estimateLight(it, lux, ppfd) }?.takeIf(Double::isFinite)
}

@Composable
internal fun AmbientLight(labels: JSONObject) {
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as FragmentActivity).lifecycle
    val manager = remember(context) { context.getSystemService(SensorManager::class.java) }
    val sensor = remember(manager) {
        try {
            manager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        } catch (_: SecurityException) {
            null
        }
    }
    var unavailable by remember(sensor) { mutableStateOf(sensor == null) }
    var lux by remember(sensor) { mutableStateOf<Double?>(null) }
    if (manager != null && sensor != null) {
        DisposableEffect(manager, sensor, lifecycle) {
            val handler = Handler(Looper.getMainLooper())
            var current: SensorEventListener? = null
            val noSample = Runnable {
                // Some drivers accept a listener but never deliver a first reading.
                if (current != null && lux == null) unavailable = true
            }
            fun stop() {
                handler.removeCallbacks(noSample)
                val last = current
                current = null
                if (last != null) manager.unregisterListener(last)
                lux = null
            }
            fun start() {
                if (current != null) return
                val listener = object : SensorEventListener {
                    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
                    override fun onSensorChanged(event: SensorEvent) {
                        // Ignore a queued sample even if the screen has since resumed.
                        if (current !== this || event.sensor.type != Sensor.TYPE_LIGHT) return
                        handler.removeCallbacks(noSample)
                        lux = ambientLux(event.values)
                        unavailable = lux == null
                    }
                }
                val registered = try {
                    manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                } catch (_: SecurityException) {
                    false
                }
                unavailable = !registered
                if (registered) {
                    current = listener
                    handler.postDelayed(noSample, 3_000)
                }
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> start()
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> stop()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                stop()
            }
        }
    }

    val format = rememberLocaleFormat { NumberFormat.getNumberInstance(it).apply { maximumFractionDigits = 2 } }
    Text(labels.getString("ambientLightHint"), style = MaterialTheme.typography.bodyMedium)
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(labels.getString("ambientLightLux"), style = MaterialTheme.typography.labelLarge)
            val reading = lux
            when {
                unavailable -> Text(labels.getString("ambientLightUnavailable"))
                reading == null -> Text(labels.getString("ambientLightWaiting"))
                else -> Text(format.format(reading), style = MaterialTheme.typography.headlineLarge)
            }
        }
    }
    if (!unavailable) PpfdCalibration(labels, lux, format)
}

@Composable
private fun PpfdCalibration(labels: JSONObject, lux: Double?, format: NumberFormat) {
    var input by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf<PpfdReference?>(null) }
    val current = reference
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current == null) {
                Text(labels.getString("referenceHint"), style = MaterialTheme.typography.bodyMedium)
                val candidate = PpfdReference.create(lux, input)
                val invalid = input.isNotEmpty() && lux != null && candidate == null
                OutlinedTextField(input, { input = it.take(32) }, label = { Text(labels.getString("referencePpfd")) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                if (invalid) Text(labels.getString("invalidReference"), color = MaterialTheme.colorScheme.error)
                FilledTonalButton(enabled = candidate != null, onClick = { reference = candidate }) {
                    Text(labels.getString("setReference"))
                }
            } else {
                current.estimate(lux)?.let {
                    Text(labels.getString("estimatePpfd"), style = MaterialTheme.typography.labelLarge)
                    Text(format.format(it), style = MaterialTheme.typography.headlineMedium)
                }
                Text(labels.getString("referencePpfd") + " · " + format.format(current.ppfd))
                Text(labels.getString("ambientLightLux") + " · " + format.format(current.lux))
                TextButton(onClick = { reference = null; input = "" }) {
                    Text(labels.getString("clearReference"))
                }
            }
        }
    }
}
