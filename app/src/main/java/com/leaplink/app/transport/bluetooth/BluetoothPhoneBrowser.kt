package com.leaplink.app.transport.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reuses Android bonds and lets Android own the pairing-code confirmation. */
@SuppressLint("MissingPermission")
class BluetoothPhoneBrowser(private val context: Context, private val scope: CoroutineScope) : AutoCloseable {
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val lock = Any()
    private val refreshMutex = Mutex()
    private val mutable = MutableStateFlow<List<BluetoothPhone>>(emptyList())
    val phones = mutable.asStateFlow()
    private val scanningMutable = MutableStateFlow(false)
    val scanning = scanningMutable.asStateFlow()
    private var registered = false
    private var ownsDiscovery = false
    private var connected = emptySet<String>()
    private var connectionRevision = 0L
    private val discoveredAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val servicesAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    var onConnectedPhone: ((BluetoothPhone) -> Unit)? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1) != android.bluetooth.BluetoothAdapter.STATE_ON) {
                synchronized(lock) {
                    connected = emptySet()
                    connectionRevision++
                    mutable.value = mutable.value.map { it.copy(connected = false) }
                }
            }
            if (intent.action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED ||
                intent.action == android.bluetooth.BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED) {
                scope.launch { runCatching { refresh(scan = false) } }
                return
            }
            if (intent.action == android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED) {
                ownsDiscovery = false
                scanningMutable.value = false
                return
            }
            @Suppress("DEPRECATION") val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val now = android.os.SystemClock.elapsedRealtime()
            if (intent.action == BluetoothDevice.ACTION_FOUND) discoveredAt[device.address] = now
            @Suppress("DEPRECATION") val serviceReply = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
            if (intent.action == BluetoothDevice.ACTION_UUID && !serviceReply.isNullOrEmpty()) servicesAt[device.address] = now
            synchronized(lock) {
                if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) { connected = connected + device.address; connectionRevision++ }
                if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED) { connected = connected - device.address; connectionRevision++ }
            }
            update(device, intent.action == BluetoothDevice.ACTION_FOUND)
            if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) scope.launch {
                PhoneDiscoveryPolicy.autoCandidate(phones.value)?.let { onConnectedPhone?.invoke(it) }
            }
        }
    }

    fun missingPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else add(Manifest.permission.ACCESS_FINE_LOCATION)
    }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()

    fun missingObservationPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31 &&
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
        arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    suspend fun refresh(scan: Boolean): Unit = withContext(Dispatchers.IO) { refreshMutex.withLock {
        check((if (scan) missingPermissions() else missingObservationPermissions()).isEmpty()) {
            "Permita Bluetooth e dispositivos próximos para continuar." }
        val bt = adapter ?: error("Bluetooth indisponível nesta central.")
        check(bt.isEnabled) { "Ative o Bluetooth da central para continuar." }
        if (!registered) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_UUID)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(android.bluetooth.BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            }, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        }
        val revision = synchronized(lock) { connectionRevision }
        val inspected = PhoneBluetoothConnections.connectedAddresses(context, bt)
        synchronized(lock) {
            // A completed profile query must not overwrite an ACL event received during it.
            if (connectionRevision == revision) connected = inspected
            mutable.value = mutable.value.map { it.copy(connected = it.address in connected) }
        }
        bt.bondedDevices.orEmpty().forEach { update(it, false) }
        if (scan && !bt.isDiscovering) {
            synchronized(lock) { mutable.value = mutable.value.map { it.copy(seenInDiscovery = false) } }
            ownsDiscovery = bt.startDiscovery()
            scanningMutable.value = ownsDiscovery
        }
    } }

    private fun update(device: BluetoothDevice, discovered: Boolean) = synchronized(lock) {
        runCatching {
            val services = device.uuids.orEmpty().map { it.uuid.toString() }.toSet()
            val name = device.name.orEmpty()
            val remembered = com.leaplink.app.data.WirelessPhonesStore.get(context).phones.value
                .firstOrNull { it.address.equals(device.address, true) }
            if (remembered == null && !PhoneDiscoveryPolicy.isPhone(device.bluetoothClass?.majorDeviceClass, name, services)) return@synchronized
            val previous = mutable.value.firstOrNull { it.address == device.address }
            val phone = BluetoothPhone(device.address, name.ifBlank { "Telefone" },
                remembered?.protocol ?: PhoneDiscoveryPolicy.protocol(name, services), device.bondState == BluetoothDevice.BOND_BONDED,
                device.address in connected, discovered || previous?.seenInDiscovery == true)
            mutable.value = (mutable.value.filterNot { it.address == phone.address } + phone)
                .sortedWith(compareByDescending<BluetoothPhone> { it.connected }.thenByDescending { it.bonded }.thenBy { it.name })
        }
    }

    /** A fresh scan confirms presence without assuming a stored bond means the phone is nearby. */
    suspend fun prepare(address: String, log: (String, String) -> Unit): BluetoothPhone {
        refresh(scan = false)
        val device = adapter?.getRemoteDevice(address) ?: error("Bluetooth indisponível.")
        val known = phones.value.firstOrNull { it.address.equals(address, true) }
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            log("pairing", "requested")
            check(withContext(Dispatchers.IO) { device.createBond() }) { "Não foi possível iniciar o pareamento." }
            withTimeout(60_000) {
                var bondingObserved = false
                while (device.bondState != BluetoothDevice.BOND_BONDED) {
                    if (device.bondState == BluetoothDevice.BOND_BONDING) bondingObserved = true
                    delay(200)
                    if (bondingObserved && device.bondState == BluetoothDevice.BOND_NONE) error("Pareamento cancelado ou recusado.")
                }
            }
            log("pairing", "confirmed")
        } else log("pairing", "reused")
        val serviceRequestAt = android.os.SystemClock.elapsedRealtime()
        val requestedServices = withContext(Dispatchers.IO) { device.fetchUuidsWithSdp() }
        if (requestedServices && known?.connected != true) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 3000
            while ((servicesAt[address] ?: 0L) < serviceRequestAt && android.os.SystemClock.elapsedRealtime() < deadline) delay(100)
        }
        update(device, false)
        val current = phones.value.firstOrNull { it.address.equals(address, true) }
        val recentDiscovery = discoveredAt[address]?.let { android.os.SystemClock.elapsedRealtime() - it < 10_000 } == true
        val serviceResponded = (servicesAt[address] ?: -1L) >= serviceRequestAt
        // CarPlay itself confirms presence by receiving iAP2 over RFCOMM. For Android
        // a current ACL/profile or a fresh discovery result is required before Wi-Fi.
        if (current?.connected != true && !recentDiscovery && !serviceResponded && current?.protocol != com.leaplink.app.protocol.ProtocolKind.CARPLAY) {
            synchronized(lock) { mutable.value = mutable.value.map { it.copy(seenInDiscovery = false) } }
            refresh(scan = true)
            withTimeout(18_000) {
                while (phones.value.none { it.address.equals(address, true) && (it.seenInDiscovery || it.connected) }) delay(200)
            }
            log("bluetooth_presence", "discovered")
        } else log("bluetooth_presence", when { current?.connected == true -> "connected_profile"
            serviceResponded -> "sdp_response"
            recentDiscovery -> "discovered"
            else -> "awaiting_carplay_rfcomm" })
        stopScan()
        return phones.value.firstOrNull { it.address.equals(address, true) }
            ?: error("O Bluetooth não identificou este aparelho como telefone.")
    }

    fun stopScan() {
        if (ownsDiscovery) runCatching { adapter?.cancelDiscovery() }
        ownsDiscovery = false
        scanningMutable.value = false
    }
    override fun close() {
        stopScan()
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }
}
