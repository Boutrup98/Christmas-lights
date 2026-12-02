package dk.julelys.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalTime
import java.util.UUID

/**
 * Byte protocol of the "Lights App" controllers (Bluetooth names like LED-4-02-00000000).
 * Based on the open-source Home Assistant integration
 * github.com/WouterJN/homeassistant-ble-christmas-lights, which follows com.novolink.lightapp.
 */
object Proto {
    val SERVICE: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val WRITE: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    val NOTIFY: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val ALL = 0x7F
    const val MIN_BRIGHTNESS = 10
    const val MAX_BRIGHTNESS = 99

    /** Asks for the power state and sets the controller's clock (used by the timers). */
    fun clock(t: LocalTime = LocalTime.now()) = bytes(0, 0, 3, t.hour, t.minute, t.second)

    val QUERY = bytes(2, 0, 0)

    fun power(on: Boolean, timers: Boolean) =
        bytes(1, 1, 1, (if (on) 1 else 0) or (if (timers) 2 else 0))

    fun brightness(level: Int) = bytes(3, 1, 1, level.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS))

    fun mode(m: Int): ByteArray {
        val x = m and ALL
        return if (x == 0 || x == ALL) bytes(5, 1, 2, 0x01, 0x80) else bytes(5, 1, 2, 0x03, x)
    }

    fun timers(t: List<Timer>): ByteArray = bytes(4, 1, 12) + timerBytes(t)

    /** "Restore Default Settings": full brightness, all modes, one timer 18:00-23:59. */
    val DEFAULTS = bytes(7, 1, 7, 2, 0x63, 0x12, 0, 0x17, 0x3b, 1)

    private fun timerBytes(t: List<Timer>): ByteArray {
        val v = (0 until 3).flatMap { i ->
            val x = t.getOrElse(i) { Timer() }
            listOf(x.sh, x.sm, x.eh, x.em)
        }
        return ByteArray(v.size) { v[it].toByte() }
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
}

/** A daily period in which the lights are on. 00:00-00:00 means unused. */
data class Timer(val sh: Int = 0, val sm: Int = 0, val eh: Int = 0, val em: Int = 0) {
    val isSet: Boolean get() = sh != 0 || sm != 0 || eh != 0 || em != 0
}

enum class Conn { Disconnected, Connecting, Connected }

data class LightState(
    val conn: Conn = Conn.Disconnected,
    val name: String? = null,
    val address: String? = null,
    val on: Boolean = false,
    val timersOn: Boolean = false,
    val brightness: Int = Proto.MAX_BRIGHTNESS,
    val mode: Int = Proto.ALL,
    val timers: List<Timer> = List(3) { Timer() },
    val message: String? = null,
)

/** A device seen while searching. likely = it looks like a Lights App controller. */
data class Found(val address: String, val name: String, val rssi: Int, val likely: Boolean)

@SuppressLint("MissingPermission")
class Lights(private val ctx: Context, private val scope: CoroutineScope) {
    private val prefs = ctx.getSharedPreferences("lights", Context.MODE_PRIVATE)
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private val _state = MutableStateFlow(
        LightState(name = prefs.getString("name", null), address = prefs.getString("address", null))
    )
    val state: StateFlow<LightState> = _state.asStateFlow()

    private val _found = MutableStateFlow<List<Found>>(emptyList())
    val found: StateFlow<List<Found>> = _found.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    val bluetoothOn: Boolean get() = adapter?.isEnabled == true

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeCh: BluetoothGattCharacteristic? = null
    @Volatile private var pending: CompletableDeferred<Boolean>? = null
    @Volatile private var userClosed = false
    private var retries = 0
    private var scanJob: Job? = null

    // Bluetooth allows one operation at a time, so everything goes through this queue.
    private val ops = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (op in ops) {
                try {
                    op()
                } catch (e: Exception) {
                    Log.w(TAG, "Bluetooth operation failed", e)
                }
            }
        }
    }

    // ---------- scanning ----------

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !bluetoothOn) {
            msg("Turn on Bluetooth first")
            return
        }
        stopScan()
        _found.value = emptyList()
        _scanning.value = true
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCb)
        scanJob = scope.launch {
            delay(25_000)
            stopScan()
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        if (!_scanning.value) return
        _scanning.value = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        } catch (e: Exception) {
            Log.w(TAG, "stopScan", e)
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            add(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { add(it) }
        }

        private fun add(result: ScanResult) {
            val rec = result.scanRecord
            val address = result.device.address
            val previous = _found.value.firstOrNull { it.address == address }
            val name = rec?.deviceName ?: result.device.name ?: previous?.name?.takeIf { !it.startsWith("Unnamed") }
            val hasService = rec?.serviceUuids?.any { it.uuid == Proto.SERVICE } == true
            val likely = previous?.likely == true || hasService ||
                (name != null && (name.startsWith("LED-", ignoreCase = true) || name.contains("light", ignoreCase = true)))
            val f = Found(address, name ?: "Unnamed device ($address)", result.rssi, likely)
            _found.update { list ->
                (list.filterNot { it.address == address } + f)
                    .sortedWith(compareByDescending<Found> { it.likely }.thenByDescending { it.rssi })
            }
        }

        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            msg("Searching failed (error $errorCode). Try turning Bluetooth off and on.")
        }
    }

    // ---------- connection ----------

    fun autoConnect() {
        val address = prefs.getString("address", null) ?: return
        if (gatt == null && bluetoothOn) connect(address, prefs.getString("name", null))
    }

    fun connect(address: String, name: String?) {
        stopScan()
        userClosed = false
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        writeCh = null
        _state.update { it.copy(conn = Conn.Connecting, address = address, name = name ?: it.name, message = null) }
        val device = adapter?.getRemoteDevice(address) ?: return
        gatt = device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        userClosed = true
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        writeCh = null
        pending?.complete(false)
        _state.update { it.copy(conn = Conn.Disconnected) }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                gatt = null
                writeCh = null
                pending?.complete(false)
                _state.update { it.copy(conn = Conn.Disconnected) }
                val address = _state.value.address
                if (!userClosed && address != null && retries < 5) {
                    retries++
                    val wait = 2000L * retries
                    scope.launch {
                        delay(wait)
                        if (gatt == null && !userClosed) connect(address, null)
                    }
                } else if (!userClosed) {
                    retries = 0
                    msg("Can't reach the lights. Are they plugged in and nearby? Is the Lights App closed?")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(Proto.SERVICE)
            val w = svc?.getCharacteristic(Proto.WRITE)
            val n = svc?.getCharacteristic(Proto.NOTIFY)
            if (w == null || n == null) {
                userClosed = true
                msg("This device doesn't look like a Lights App controller.")
                g.disconnect()
                return
            }
            writeCh = w
            retries = 0
            g.setCharacteristicNotification(n, true)
            val d = n.getDescriptor(Proto.CCCD)
            val devName = g.device.name
            prefs.edit()
                .putString("address", g.device.address)
                .putString("name", devName ?: _state.value.name)
                .apply()
            ops.trySend { if (d != null) enableNotify(g, d) }
            ops.trySend { _state.update { it.copy(conn = Conn.Connected, name = devName ?: it.name) } }
            refresh()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) c.value?.let { handle(it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handle(value)
        }
    }

    private fun handle(data: ByteArray) {
        val u = data.map { it.toInt() and 0xFF }
        when (u.size) {
            5 -> {
                // 0 off, 1 on, 2 off with timers, 3 on with timers
                val s = u[3]
                _state.update { it.copy(on = s != 0 && s != 2, timersOn = s > 1) }
            }
            18 -> {
                val mode = if (u[16] == 0x01) Proto.ALL else (u[17] and Proto.ALL).let { if (it == 0) Proto.ALL else it }
                val timers = (0 until 3).map { k ->
                    val o = 4 + k * 4
                    Timer(
                        u[o].coerceAtMost(23), u[o + 1].coerceAtMost(59),
                        u[o + 2].coerceAtMost(23), u[o + 3].coerceAtMost(59),
                    )
                }
                _state.update {
                    it.copy(
                        brightness = u[3].coerceIn(Proto.MIN_BRIGHTNESS, Proto.MAX_BRIGHTNESS),
                        mode = mode,
                        timers = timers,
                    )
                }
            }
        }
    }

    // ---------- writing ----------

    private fun send(bytes: ByteArray) {
        ops.trySend { write(bytes) }
    }

    @Suppress("DEPRECATION")
    private suspend fun write(data: ByteArray) {
        val g = gatt ?: return
        val c = writeCh ?: return
        val done = CompletableDeferred<Boolean>()
        pending = done
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.setValue(data)
            g.writeCharacteristic(c)
        }
        if (started) withTimeoutOrNull(3000) { done.await() }
        pending = null
    }

    @Suppress("DEPRECATION")
    private suspend fun enableNotify(g: BluetoothGatt, d: BluetoothGattDescriptor) {
        val done = CompletableDeferred<Boolean>()
        pending = done
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            g.writeDescriptor(d)
        }
        if (started) withTimeoutOrNull(3000) { done.await() }
        pending = null
    }

    // ---------- commands ----------

    fun setPower(on: Boolean) {
        _state.update { it.copy(on = on) }
        send(Proto.power(on, _state.value.timersOn))
    }

    fun setTimersOn(enabled: Boolean) {
        _state.update { it.copy(timersOn = enabled) }
        send(Proto.clock())
        send(Proto.power(_state.value.on, enabled))
    }

    fun setBrightness(level: Int) {
        _state.update { it.copy(brightness = level) }
        send(Proto.brightness(level))
    }

    fun setMode(mode: Int) {
        _state.update { it.copy(mode = mode) }
        send(Proto.mode(mode))
    }

    fun setTimers(timers: List<Timer>) {
        _state.update { it.copy(timers = timers) }
        send(Proto.clock())
        send(Proto.timers(timers))
    }

    fun refresh() {
        send(Proto.clock())
        send(Proto.QUERY)
    }

    fun restoreDefaults() {
        send(Proto.DEFAULTS)
        refresh()
    }

    // ---------- live effects (driven from the phone) ----------

    // Only the newest level matters: if Bluetooth is slower than the effect, old levels are skipped.
    private val liveLevel = MutableStateFlow<Int?>(null)

    init {
        scope.launch {
            liveLevel.collect { level ->
                if (level != null) {
                    val done = CompletableDeferred<Unit>()
                    ops.trySend {
                        try {
                            write(Proto.brightness(level))
                        } finally {
                            done.complete(Unit)
                        }
                    }
                    done.await()
                }
            }
        }
    }

    /** Switch the lights to steady light so the phone can drive the brightness. */
    fun beginLive() {
        if (!_state.value.on) {
            _state.update { it.copy(on = true) }
            send(Proto.power(true, _state.value.timersOn))
        }
        send(Proto.mode(0x40))
    }

    fun live(level: Int) {
        liveLevel.value = level.coerceIn(Proto.MIN_BRIGHTNESS, Proto.MAX_BRIGHTNESS)
    }

    /** Put back the effect and brightness that were set before. */
    fun endLive() {
        liveLevel.value = null
        send(Proto.mode(_state.value.mode))
        send(Proto.brightness(_state.value.brightness))
    }

    fun notify(text: String) = msg(text)

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun msg(text: String) = _state.update { it.copy(message = text) }

    companion object {
        private const val TAG = "Lights"
    }
}
