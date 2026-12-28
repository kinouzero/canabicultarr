package app.canabicultarr.prototype

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.canabicultarr.engine.BleChannel
import app.canabicultarr.engine.bleChannels
import app.canabicultarr.engine.decodeBleValue
import java.text.NumberFormat
import java.util.UUID
import org.json.JSONObject

private fun uuid(id: Int) = UUID.fromString("0000" + id.toString(16) + "-0000-1000-8000-00805f9b34fb")
private val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
    else arrayOf(ACCESS_FINE_LOCATION)

private data class Probe(val device: BluetoothDevice, val name: String, val rssi: Int)

// All callbacks use the main looper. A previous scan or connection cannot complete a newer request.
@SuppressLint("MissingPermission")
private class SensorRadio(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var scan: ScanCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    val devices = mutableStateListOf<Probe>()
    var message by mutableStateOf<String?>(null)
    var selected by mutableStateOf<Probe?>(null)
    var values by mutableStateOf<Map<BleChannel, Double>>(emptyMap())
    val busy get() = message == "bleScanning" || message == "bleReading"

    fun allowed() = permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun stop(status: String? = null) {
        main.removeCallbacksAndMessages(null)
        val oldScan = scan
        scan = null
        val old = gatt
        gatt = null
        message = status
        try {
            if (oldScan != null) scanner?.stopScan(oldScan)
            old?.close()
        } catch (_: SecurityException) {
            message = "bleDenied"
        } catch (_: IllegalStateException) {
            message = "bleOff"
        }
        scanner = null
    }

    private inline fun withRadio(block: (BluetoothAdapter) -> Unit) {
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            when {
                adapter == null -> stop("bleMissing")
                !allowed() -> stop("bleDenied")
                !adapter.isEnabled -> stop("bleOff")
                else -> block(adapter)
            }
        } catch (_: SecurityException) {
            stop("bleDenied")
        } catch (_: IllegalStateException) {
            stop("bleUnavailable")
        }
    }

    fun discover() {
        stop()
        devices.clear()
        selected = null
        values = emptyMap()
        withRadio { adapter ->
            if (Build.VERSION.SDK_INT < 31) {
                val location = context.getSystemService(LocationManager::class.java)
                if (location != null && !androidx.core.location.LocationManagerCompat.isLocationEnabled(location))
                    return stop("bleLocation")
            }
            val radio = adapter.bluetoothLeScanner ?: return stop("bleMissing")
            val callback = object : ScanCallback() {
                override fun onScanFailed(errorCode: Int) {
                    if (scan === this) stop("bleUnavailable")
                }

                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (scan !== this || devices.any { it.device == result.device }) return
                    val name = result.scanRecord?.deviceName.orEmpty().filterNot(Char::isISOControl).trim().take(120)
                    devices.add(Probe(result.device, name, result.rssi))
                    if (devices.size == 100) stop("bleChoose")
                }
            }
            scanner = radio
            scan = callback
            message = "bleScanning"
            val filters = bleChannels.map { it.service }.distinct().map {
                ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid(it))).build()
            }
            radio.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            main.postDelayed({
                if (scan === callback) withRadio { stop(if (devices.isEmpty()) "bleEmpty" else "bleChoose") }
            }, 8000)
        }
    }

    fun read(probe: Probe) {
        stop()
        selected = probe
        values = emptyMap()
        withRadio {
            message = "bleReading"
            val reader = object : BluetoothGattCallback() {
                val queue = ArrayDeque<Pair<BleChannel, BluetoothGattCharacteristic>>()
                val sample = mutableMapOf<BleChannel, Double>()

                override fun onConnectionStateChange(link: BluetoothGatt, status: Int, state: Int) {
                    if (gatt !== link) return
                    if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED)
                        return stop("bleLost")
                    if (state == BluetoothProfile.STATE_CONNECTED) withRadio {
                        if (!link.discoverServices()) stop("bleLost")
                    }
                }

                override fun onServicesDiscovered(link: BluetoothGatt, status: Int) {
                    if (gatt !== link) return
                    if (status != BluetoothGatt.GATT_SUCCESS) return stop("bleLost")
                    for (channel in bleChannels) {
                        val value = link.getService(uuid(channel.service))?.getCharacteristic(uuid(channel.characteristic)) ?: continue
                        if (value.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) queue.add(channel to value)
                    }
                    next(link)
                }

                fun next(link: BluetoothGatt) {
                    if (queue.isEmpty()) {
                        values = sample.toMap()
                        return stop(if (values.isEmpty()) "bleUnsupported" else null)
                    }
                    withRadio { if (!link.readCharacteristic(queue.first().second)) stop("bleLost") }
                }

                @Suppress("DEPRECATION")
                @Deprecated("Callback for Android 12 and earlier")
                override fun onCharacteristicRead(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                    if (Build.VERSION.SDK_INT < 33)
                        onCharacteristicRead(link, characteristic, characteristic.value ?: byteArrayOf(), status)
                }

                override fun onCharacteristicRead(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                                  value: ByteArray, status: Int) {
                    if (gatt !== link || queue.firstOrNull()?.second !== characteristic) return
                    if (status != BluetoothGatt.GATT_SUCCESS) return stop("bleLost")
                    val channel = queue.removeFirst().first
                    sample[channel] = decodeBleValue(channel.characteristic, value) ?: return stop("bleInvalid")
                    next(link)
                }
            }
            gatt = probe.device.connectGatt(context, false, reader, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, main)
            if (gatt == null) return stop("bleLost")
            main.postDelayed({ stop("bleLost") }, 20000)
        }
    }
}

@Composable
internal fun SensorScreen(labels: JSONObject, back: () -> Unit) {
    val activity = LocalActivity.current as FragmentActivity
    val radio = remember { SensorRadio(activity.applicationContext) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (radio.allowed()) radio.discover() else radio.stop("bleDenied")
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && radio.busy) radio.stop("cancelled")
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            radio.stop()
        }
    }
    BackHandler(onBack = back)
    LazyColumn(Modifier.safeDrawingPadding().fillMaxSize(), contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { TextButton(onClick = back) { Text(labels.getString("back")) } }
        item { Text(labels.getString("bleTitle"), style = MaterialTheme.typography.headlineSmall) }
        item { Text(labels.getString("bleHint"), style = MaterialTheme.typography.bodyMedium) }
        item {
            Button(onClick = {
                when {
                    radio.busy -> radio.stop("cancelled")
                    !activity.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) -> radio.stop("bleMissing")
                    radio.allowed() -> radio.discover()
                    else -> permission.launch(permissions)
                }
            }) { Text(labels.getString(if (radio.busy) "cancel" else "bleScan")) }
        }
        radio.message?.let { key -> item { Text(labels.getString(key)) } }
        if (radio.message == "bleDenied") item {
            TextButton(onClick = {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null)))
            }) { Text(labels.getString("modeSettings")) }
        }
        items(radio.devices, key = { it.device.address }) { probe ->
            OutlinedCard(onClick = { radio.read(probe) }, enabled = radio.message != "bleReading",
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(probe.name.ifBlank { labels.getString("bleUnnamed") } + " · " + probe.rssi + " dBm",
                            Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Text(labels.getString("bleRead"), color = MaterialTheme.colorScheme.primary)
                    }
                    if (radio.selected == probe) for ((channel, value) in radio.values) {
                        Text(labels.getString(channel.kind) + "   " + NumberFormat.getNumberInstance(appLocale).format(value) + " " + channel.unit)
                    }
                }
            }
        }
    }
}
