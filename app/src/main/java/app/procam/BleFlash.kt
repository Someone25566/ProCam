package app.procam

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * Generic Bluetooth LE flash/trigger: connects to a device and writes a user-defined payload to a
 * user-defined GATT characteristic. There is no standard protocol for external flashes, so this only works
 * with triggers whose protocol is a plain GATT write (DIY ESP32/Arduino triggers, some simple BLE remotes).
 */
@SuppressLint("MissingPermission")
class BleFlash(private val ctx: Context, private val log: (String) -> Unit) {
    private val ui = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var gatt: BluetoothGatt? = null
    private var chr: BluetoothGattCharacteristic? = null
    var connected = false
        private set

    fun available() = adapter != null && ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE)

    fun scan(onDone: (List<BluetoothDevice>) -> Unit) {
        val sc = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || sc == null) { log("Bluetooth is off or not available"); onDone(emptyList()); return }
        val found = LinkedHashMap<String, BluetoothDevice>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) { found[r.device.address] = r.device }
            override fun onScanFailed(code: Int) { log("Scan failed: $code") }
        }
        sc.startScan(cb)
        log("Scanning for 6 seconds...")
        ui.postDelayed({ try { sc.stopScan(cb) } catch (_: Exception) {}; onDone(found.values.toList()) }, 6000)
    }

    fun connect(address: String, serviceUuid: String, charUuid: String) {
        disconnect()
        val dev = try { adapter?.getRemoteDevice(address) } catch (_: Exception) { null } ?: run { log("Bad device address"); return }
        val cu = try { UUID.fromString(charUuid.trim()) } catch (_: Exception) { log("Enter a valid characteristic UUID"); return }
        val su = try { if (serviceUuid.isBlank()) null else UUID.fromString(serviceUuid.trim()) } catch (_: Exception) { log("Invalid service UUID"); return }
        gatt = dev.connectGatt(ctx, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) { log("Flash trigger connected, discovering..."); g.discoverServices() }
                else { connected = false; chr = null; log("Flash trigger disconnected") }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                var found: BluetoothGattCharacteristic? = null
                for (s in g.services) {
                    if (su != null && s.uuid != su) continue
                    s.getCharacteristic(cu)?.let { found = it }
                }
                chr = found; connected = found != null
                log(if (found != null) "Flash trigger ready" else "Characteristic not found on this device")
            }
        })
    }

    fun fire(payload: ByteArray): Boolean {
        val g = gatt; val c = chr
        if (g == null || c == null || !connected) return false
        return try { c.value = payload; g.writeCharacteristic(c) } catch (_: Exception) { false }
    }

    fun disconnect() { try { gatt?.close() } catch (_: Exception) {}; gatt = null; chr = null; connected = false }

    companion object {
        fun hex(s: String): ByteArray? {
            val t = s.replace(" ", "").replace("0x", "")
            if (t.isEmpty() || t.length % 2 != 0) return null
            return try { ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() } } catch (_: Exception) { null }
        }
    }
}
