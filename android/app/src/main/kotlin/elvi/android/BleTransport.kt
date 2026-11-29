package elvi.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import elvi.core.LinkLost
import elvi.core.Protocol
import elvi.core.SetupNeeded
import elvi.core.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.util.UUID

/**
 * BLE-Verbindung zum u-blox Serial Port Service der Box. Die Plattform ruft auf eigenen
 * Threads zurück; alles, was die [elvi.core.Link] sieht, wird auf den Main-Thread umgeleitet.
 */
@SuppressLint("MissingPermission")
class BleTransport(private val context: Context, private val address: String) : Transport {
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var fifo: BluetoothGattCharacteristic? = null

    @Volatile private var up = false
    @Volatile private var generation = 0
    private var onData: (ByteArray) -> Unit = {}
    private var onLost: () -> Unit = {}

    @Volatile private var connectedD = CompletableDeferred<Unit>()
    @Volatile private var servicesD = CompletableDeferred<Unit>()
    @Volatile private var descriptorD = CompletableDeferred<Unit>()
    @Volatile private var writeD: CompletableDeferred<Unit>? = null

    private fun failAll(error: LinkLost) {
        connectedD.completeExceptionally(error)
        servicesD.completeExceptionally(error)
        descriptorD.completeExceptionally(error)
        writeD?.completeExceptionally(error)
    }

    private inner class Callback(private val gen: Int) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gen != generation) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectedD.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val wasUp = up
                up = false
                failAll(LinkLost(if (wasUp) "Verbindung getrennt (Status $status)"
                else "Verbindung fehlgeschlagen (Status $status) – Box in Reichweite? Von der Hersteller-App belegt?"))
                if (wasUp) main.post { if (gen == generation) onLost() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (gen != generation) return
            if (status == BluetoothGatt.GATT_SUCCESS) servicesD.complete(Unit)
            else servicesD.completeExceptionally(LinkLost("Dienstsuche fehlgeschlagen (Status $status)"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (gen != generation) return
            if (status == BluetoothGatt.GATT_SUCCESS) descriptorD.complete(Unit)
            else descriptorD.completeExceptionally(LinkLost("Benachrichtigungen nicht aktivierbar (Status $status)"))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (gen != generation) return
            val d = writeD ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) d.complete(Unit)
            else d.completeExceptionally(LinkLost("Schreiben fehlgeschlagen (Status $status)"))
        }

        // Android 13 und neuer
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(value.copyOf())
        }

        // Android 12 und älter
        @Deprecated("Ersetzt durch die Variante mit value")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            deliver(c.value?.copyOf() ?: return)
        }

        private fun deliver(bytes: ByteArray) {
            main.post { if (gen == generation) onData(bytes) }
        }
    }

    override suspend fun connect(onData: (ByteArray) -> Unit, onLost: () -> Unit) {
        close()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw SetupNeeded("Dieses Gerät hat kein Bluetooth")
        if (!adapter.isEnabled) throw SetupNeeded("Bluetooth ist ausgeschaltet – einschalten und Verbindung fortsetzen")
        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            throw SetupNeeded("Ungültige Bluetooth-Adresse: $address")
        }
        this.onData = onData
        this.onLost = onLost
        val gen = ++generation
        connectedD = CompletableDeferred()
        servicesD = CompletableDeferred()
        descriptorD = CompletableDeferred()
        writeD = null

        val g = try {
            device.connectGatt(context, false, Callback(gen), BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            throw SetupNeeded("Berechtigung „Geräte in der Nähe“ fehlt – in den App-Einstellungen erlauben")
        } ?: throw LinkLost("Verbindung nicht startbar")
        gatt = g

        connectedD.await()
        if (!g.discoverServices()) throw LinkLost("Dienstsuche nicht startbar")
        servicesD.await()
        val characteristic = g.getService(UUID.fromString(Protocol.SERVICE))
            ?.getCharacteristic(UUID.fromString(Protocol.FIFO))
            ?: throw SetupNeeded("Serial Port Service nicht gefunden – anderes EVBox-Modell? " +
                "(unterstützt wird nur die u-blox-Variante, siehe docs/PROTOKOLL.md)")
        fifo = characteristic

        if (!g.setCharacteristicNotification(characteristic, true)) throw LinkLost("Benachrichtigungen nicht aktivierbar")
        val cccd = characteristic.getDescriptor(CCCD) ?: throw LinkLost("Benachrichtigungsfeld fehlt")
        val value = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                cccd.value = value
                g.writeDescriptor(cccd)
            }
        }
        if (!started) throw LinkLost("Benachrichtigungen nicht aktivierbar")
        descriptorD.await()
        up = true
        delay(SETTLE_MS) // wie die Original-App
    }

    override suspend fun write(chunk: ByteArray) {
        val g = gatt
        val c = fifo
        if (g == null || c == null || !up) throw LinkLost("Verbindung getrennt")
        val done = CompletableDeferred<Unit>()
        writeD = done
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = chunk
                g.writeCharacteristic(c)
            }
        }
        if (!started) throw LinkLost("Senden nicht möglich")
        done.await()
    }

    override suspend fun close() {
        generation++ // späte Rückrufe der alten Verbindung ignorieren
        val g = gatt
        gatt = null
        fifo = null
        up = false
        failAll(LinkLost("Verbindung getrennt"))
        if (g != null) {
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val SETTLE_MS = 2000L
    }
}
