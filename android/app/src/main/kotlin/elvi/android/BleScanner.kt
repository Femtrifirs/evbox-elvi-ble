package elvi.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import elvi.core.Device
import elvi.core.DEMO_ADDRESS
import elvi.core.Protocol
import elvi.core.Scanner
import elvi.core.sortDevices
import kotlinx.coroutines.delay

/** Alle BLE-Geräte in Reichweite; EVBox-Geräte sind markiert. */
@SuppressLint("MissingPermission")
class BleScanner(private val context: Context) : Scanner {
    override suspend fun scan(timeoutMs: Long): List<Device> {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) throw IllegalArgumentException("Bluetooth ist ausgeschaltet")
        val scanner = adapter.bluetoothLeScanner ?: throw IllegalArgumentException("BLE-Suche nicht verfügbar")
        val found = LinkedHashMap<String, Device>()
        var failure: Int? = null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord
                val name = (record?.deviceName ?: "").trim()
                val evbox = name.startsWith("EVB") ||
                    record?.serviceUuids?.any { it.toString().equals(Protocol.SERVICE, ignoreCase = true) } == true
                val old = found[result.device.address]
                found[result.device.address] = Device(result.device.address,
                    name.ifEmpty { old?.name.orEmpty() }, result.rssi, evbox || old?.evbox == true)
            }

            override fun onScanFailed(errorCode: Int) {
                failure = errorCode
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, callback)
        try {
            delay(timeoutMs)
        } finally {
            scanner.stopScan(callback)
        }
        failure?.let {
            throw IllegalArgumentException("Suche fehlgeschlagen (Code $it). Unter Android 11 und älter muss der Standort eingeschaltet sein.")
        }
        return sortDevices(found.values.filter { it.address != DEMO_ADDRESS })
    }
}
