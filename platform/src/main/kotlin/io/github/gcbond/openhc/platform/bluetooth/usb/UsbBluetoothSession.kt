package io.github.gcbond.openhc.platform.bluetooth.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import io.github.gcbond.openhc.platform.usb.UsbCompat
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** One manually started Classic Bluetooth host for an eligible USB controller. */
class UsbBluetoothSession(
    context: Context,
    private val name: String,
    private val callback: Callback,
    private val log: (String) -> Unit,
) : Closeable {
    interface Callback {
        fun onReady(source: UsbBluetoothSession, address: String)
        fun onClosed(source: UsbBluetoothSession, problem: String?)
    }

    private val app = context.applicationContext ?: context
    private val permissionAction = "${app.packageName}.USB_BT_PERMISSION.${UUID.randomUUID()}"
    private val worker = HandlerThread("OpenHC-UsbBluetooth")
    private val started = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    @Volatile private var handler: Handler? = null
    @Volatile var isTerminated = false
        private set

    // Only accessed on the worker. HCI command completions have a separate USB reader.
    private lateinit var manager: UsbManager
    private var selectedDevice: Candidate? = null
    private var receiverRegistered = false
    private var permissionIntent: PendingIntent? = null
    private var permissionDeadline = 0L
    private var transport: UsbBtHci? = null
    private var keys: SharedPreferences? = null
    private var localAddress: String? = null
    private var scanning = false
    private var nextPresenceCheck = 0L
    private var incomingAddress: String? = null
    private var incomingDeadline = 0L
    private var phone: Link? = null
    private var serviceHandle = 0x10000L
    private val endpoints = linkedMapOf<Int, UsbRfcommEndpoint>()

    private data class Candidate(val device: UsbDevice, val profile: UsbBluetoothHardware.Profile) {
        val label: String get() = if (profile.knownCm591) "CM591（${device.idText()}）" else "标准 HCI 蓝牙棒（${device.idText()}）"

        fun sameDevice(other: UsbDevice): Boolean = device.deviceName == other.deviceName &&
            device.vendorId == other.vendorId && device.productId == other.productId
    }

    private class Link(
        val address: String,
        val handle: Int,
        val l2cap: L2capLayer,
        var encrypted: Boolean,
        var securityDeadline: Long,
    ) {
        var encryptionRequested = false
    }

    fun start() {
        check(started.compareAndSet(false, true))
        worker.start()
        val queue = Handler(worker.looper)
        handler = queue
        queue.post { runCatchingStage(::begin) }
    }

    /** Construct first, register and notify on start, as with a system RFCOMM endpoint. */
    fun listen(serviceName: String, uuid: UUID, events: RfcommEvents): RfcommEndpoint =
        UsbRfcommEndpoint(serviceName, uuid, events, ::post, ::postDelayed, ::openListener, ::retire)

    override fun close() {
        stopRequested.set(true)
        handler?.post { finish(null) }
    }

    private fun begin() {
        if (stopRequested.get()) return finish(null)
        if (!ACTIVE.compareAndSet(null, this)) throw IOException("上一条 USB 蓝牙连接还在收尾，请稍后重试")
        manager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: throw IOException("车机未提供 USB 主机接口")
        val connected = manager.deviceList.values
        val candidates = connected.mapNotNull { device ->
            UsbBluetoothHardware.classify(UsbDescriber.describe(device))?.let { Candidate(device, it) }
        }
        if (candidates.isEmpty()) {
            log("未发现支持的 HCI 接口；当前 USB ID：${connected.map { it.idText() }.distinct().take(12).joinToString().ifEmpty { "无" }}")
            throw IOException("未识别到 USB 蓝牙棒：请插入 CM591（10D7:B012）或带标准 HCI 接口的经典蓝牙棒")
        }
        val preferred = UsbBluetoothHardware.preferred(candidates) { it.profile }
        val selected = preferred.singleOrNull() ?: throw IOException("发现多只候选 USB 蓝牙棒，请只保留要用的一只再重试")
        val device = selected.device
        selectedDevice = selected
        log("已发现 ${selected.label}")
        val filter = IntentFilter(permissionAction).apply { addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
        UsbCompat.register(app, receiver, filter, checkNotNull(handler))
        receiverRegistered = true
        if (manager.hasPermission(device)) {
            openDevice(selected)
        } else {
            log("等待 USB 蓝牙授权")
            permissionDeadline = now() + PERMISSION_TIMEOUT_MS
            val request = UsbCompat.permissionIntent(app, permissionAction)
            permissionIntent = request
            manager.requestPermission(device, request)
            handler?.postDelayed(permissionPoll, PRESENCE_POLL_MS)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = runCatchingStage {
            val selected = selectedDevice ?: return@runCatchingStage
            val reported = UsbCompat.deviceExtra(intent) ?: return@runCatchingStage
            if (!selected.sameDevice(reported)) return@runCatchingStage
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> checkPresent(selected)
                permissionAction -> if (transport == null) {
                    if (!manager.hasPermission(selected.device)) throw IOException("未获得 USB 蓝牙授权，请重试并选择允许")
                    openDevice(selected)
                }
            }
        }
    }

    private val permissionPoll: Runnable = object : Runnable {
        override fun run() = runCatchingStage {
            val selected = selectedDevice ?: return@runCatchingStage
            if (transport != null) return@runCatchingStage
            checkPresent(selected)
            when {
                manager.hasPermission(selected.device) -> openDevice(selected)
                now() >= permissionDeadline -> throw IOException("等待 USB 蓝牙授权超时")
                else -> handler?.postDelayed(this, PRESENCE_POLL_MS)
            }
        }
    }

    private fun openDevice(selected: Candidate) {
        handler?.removeCallbacks(permissionPoll)
        permissionIntent?.cancel()
        permissionIntent = null
        checkPresent(selected)
        if (stopRequested.get()) return finish(null)
        val connection = manager.openDevice(selected.device) ?: throw IOException("无法打开已授权的 USB 蓝牙棒")
        val adapter = try {
            UsbBtHci.open(selected.device, connection, selected.profile)
        } catch (error: Exception) {
            runCatching { connection.close() }
            throw error
        }
        transport = adapter
        val address = adapter.initialize(name, stopRequested::get, log)
        if (stopRequested.get()) return finish(null)
        localAddress = address
        keys = app.getSharedPreferences("usb_bluetooth_link_keys", Context.MODE_PRIVATE)
        nextPresenceCheck = now() + PRESENCE_POLL_MS
        log("${selected.label}初始化完成，已读取蓝牙地址")
        callback.onReady(this, address)
        handler?.post(pump)
    }

    private fun openListener(endpoint: UsbRfcommEndpoint) {
        val adapter = transport
        if (adapter == null || stopRequested.get()) return endpoint.listenFailed("USB 蓝牙棒已关闭")
        if (endpoint.listenerClosed) return
        val channel = (1..30).firstOrNull { !endpoints.containsKey(it) }
            ?: return endpoint.listenFailed("USB 蓝牙没有空闲的 RFCOMM 通道")
        endpoint.register(channel, serviceHandle++)
        endpoints[channel] = endpoint
        if (!scanning) {
            // A timed-out command can still take effect. Try to switch scanning off on exit.
            scanning = true
            when (val result = adapter.sendCommand(HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(HciProtocol.SCAN_INQUIRY_AND_PAGE.toByte()), 900)) {
                is UsbBtHci.HciResult.Ok -> Unit
                is UsbBtHci.HciResult.Failed -> throw IOException("USB 蓝牙不可发现：${result.reason}")
            }
        }
        if (!endpoint.listenerClosed && !stopRequested.get()) endpoint.listening()
    }

    private fun retire(endpoint: UsbRfcommEndpoint) {
        if (endpoint.released && endpoints[endpoint.channel] === endpoint) {
            endpoints.remove(endpoint.channel)
        }
        if (scanning && endpoints.values.none { !it.listenerClosed }) {
            val result = transport?.sendCommand(HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(0), 300)
            if (result is UsbBtHci.HciResult.Ok) scanning = false
        }
    }

    private val pump: Runnable = object : Runnable {
        override fun run() = runCatchingStage {
            val adapter = transport ?: return@runCatchingStage
            val elapsed = now()
            if (elapsed >= nextPresenceCheck) {
                checkPresent(checkNotNull(selectedDevice))
                nextPresenceCheck = elapsed + PRESENCE_POLL_MS
            }
            if (incomingAddress != null && elapsed >= incomingDeadline) incomingAddress = null
            adapter.pollEvent(if (phone == null) USB_POLL_MS else 0)?.let { processEvent(adapter, it) }
            drainEvents(adapter)
            phone?.let { current ->
                val packets = adapter.pollAclPackets(USB_POLL_MS)
                // Disconnect also arrives on the interrupt pipe. Process it before queued ACL data.
                drainEvents(adapter)
                if (phone === current) {
                    for (packet in packets) {
                        if (stopRequested.get()) return@runCatchingStage
                        if (packet.handle == current.handle) current.l2cap.onAclData(packet)
                    }
                    if (!current.encrypted && now() >= current.securityDeadline) checkEncryption(adapter, current)
                }
            }
            if (!stopRequested.get()) handler?.post(this)
        }
    }

    private fun drainEvents(adapter: UsbBtHci) {
        repeat(16) {
            if (stopRequested.get()) return
            processEvent(adapter, adapter.pollEvent(0) ?: return)
        }
    }

    private fun processEvent(adapter: UsbBtHci, event: HciProtocol.HciEvent) {
        when (event.code) {
            HciProtocol.EVT_CONNECTION_REQUEST -> {
                val request = HciProtocol.parseConnectionRequest(event) ?: return
                val accept = request.linkType == 1 && phone == null && incomingAddress == null &&
                    endpoints.values.any(UsbRfcommEndpoint::canAccept)
                if (accept) {
                    val result = adapter.sendCommand(HciProtocol.OP_ACCEPT_CONNECTION_REQUEST, HciProtocol.encodeAcceptConnection(request.rawAddr))
                    if (result is UsbBtHci.HciResult.Ok) {
                        incomingAddress = request.bdAddr
                        incomingDeadline = now() + INCOMING_TIMEOUT_MS
                    } else {
                        log("USB 蓝牙控制器未接受连接请求")
                    }
                } else {
                    adapter.sendCommand(HciProtocol.OP_REJECT_CONNECTION_REQUEST, request.rawAddr + 0x0f.toByte(), 750)
                }
            }
            HciProtocol.EVT_CONNECTION_COMPLETE -> onConnected(adapter, event)
            HciProtocol.EVT_DISCONNECTION_COMPLETE -> {
                val disconnected = HciProtocol.parseDisconnectionComplete(event) ?: return
                val current = phone ?: return
                if (disconnected.status == 0 && disconnected.handle == current.handle) {
                    phone = null
                    current.l2cap.close()
                    log("USB 蓝牙 ACL 已断开（原因 0x${disconnected.reason.toString(16)}）")
                }
            }
            HciProtocol.EVT_AUTHENTICATION_COMPLETE -> onAuthenticated(adapter, event)
            HciProtocol.EVT_ENCRYPTION_CHANGE, HciProtocol.EVT_ENCRYPTION_CHANGE_V2 -> {
                val encryption = HciProtocol.parseEncryptionChange(event) ?: return
                val current = phone?.takeIf { it.handle == encryption.handle } ?: return
                if (encryption.status == HciProtocol.STATUS_COMMAND_DISALLOWED && !current.encrypted) return
                if (!encryption.enabled) throw IOException("USB 蓝牙链路未能保持加密（状态 0x${encryption.status.toString(16)}）")
                encrypted(current)
            }
            HciProtocol.EVT_HARDWARE_ERROR -> throw IOException("USB 蓝牙控制器报告硬件错误")
            else -> handlePairing(adapter, event)
        }
    }

    private fun onConnected(adapter: UsbBtHci, event: HciProtocol.HciEvent) {
        val connected = HciProtocol.parseConnectionComplete(event) ?: return
        val address = connected.bdAddr ?: return
        val expected = address == incomingAddress
        if (expected) incomingAddress = null
        if (connected.status != 0) {
            if (expected) log("USB 蓝牙 ACL 建立失败（状态 0x${connected.status.toString(16)}）")
            return
        }
        if (!expected || phone != null || event.params[9] != 1.toByte()) {
            adapter.sendCommand(HciProtocol.OP_DISCONNECT, HciProtocol.encodeDisconnect(connected.handle), 750)
            return
        }
        val l2cap = L2capLayer(connected.handle, { handle, data -> adapter.sendAcl(handle, data) }, log)
        val current = Link(address, connected.handle, l2cap, connected.encryptionEnabled, now() + AUTH_TIMEOUT_MS)
        phone = current
        l2cap.registerService(HciProtocol.L2CAP_PSM_SDP) { bearer ->
            val sdp = SdpServer { endpoints.values.mapNotNull(UsbRfcommEndpoint::serviceRecord) }
            val receive: (ByteArray) -> Unit = { request -> l2cap.send(bearer, sdp.handle(request, bearer.peerMtu)) }
            receive
        }
        l2cap.registerService(HciProtocol.L2CAP_PSM_RFCOMM) { bearer ->
            val rfcomm = RfcommLayer(
                { frame -> l2cap.send(bearer, frame) }, { bearer.peerMtu },
                { channel -> endpoints[channel]?.canAccept() == true }, log,
            )
            rfcomm.onDlcOpened = { dlc ->
                endpoints[dlc.serverChannel]?.accept(address, rfcomm, dlc, current.encrypted)
            }
            rfcomm.onDlcClosed = { channel -> endpoints[channel]?.peerClosed(rfcomm) }
            l2cap.onClose(bearer, rfcomm::close)
            rfcomm::onRfcommFrame
        }
        log("手机已连上 USB 蓝牙 ACL")
        if (!current.encrypted) {
            securityCommand(adapter, HciProtocol.OP_AUTHENTICATION_REQUESTED, HciProtocol.encodeAuthenticationRequested(current.handle))
        }
    }

    private fun onAuthenticated(adapter: UsbBtHci, event: HciProtocol.HciEvent) {
        if (event.params.size != 3) return
        val handle = (event.params[1].toInt() and 255) or ((event.params[2].toInt() and 15) shl 8)
        val current = phone?.takeIf { it.handle == handle && !it.encrypted && !it.encryptionRequested } ?: return
        val status = event.params[0].toInt() and 255
        if (status == HciProtocol.STATUS_COMMAND_DISALLOWED) return
        if (status != 0) throw IOException("USB 蓝牙配对失败（状态 0x${status.toString(16)}）")
        current.encryptionRequested = true
        current.securityDeadline = now() + ENCRYPTION_TIMEOUT_MS
        securityCommand(adapter, HciProtocol.OP_SET_CONNECTION_ENCRYPTION, HciProtocol.encodeSetConnectionEncryption(handle, true))
    }

    private fun securityCommand(adapter: UsbBtHci, opcode: Int, data: ByteArray) {
        val result = adapter.sendCommand(opcode, data)
        if (result is UsbBtHci.HciResult.Failed && result.status != HciProtocol.STATUS_COMMAND_DISALLOWED) {
            throw IOException("USB 蓝牙安全握手失败：${result.reason}")
        }
    }

    private fun checkEncryption(adapter: UsbBtHci, current: Link) {
        if (current.encryptionRequested) {
            val reply = adapter.sendCommand(HciProtocol.OP_READ_ENCRYPTION_KEY_SIZE, HciProtocol.encodeAuthenticationRequested(current.handle), 750)
            if (reply is UsbBtHci.HciResult.Ok && HciProtocol.hasValidEncryptionKeySize(current.handle, reply.value)) {
                encrypted(current)
                return
            }
        }
        throw IOException("USB 蓝牙链路未在时限内完成配对和加密")
    }

    private fun encrypted(current: Link) {
        if (current.encrypted) return
        current.encrypted = true
        log("USB 蓝牙链路加密已启用")
        endpoints.values.toList().forEach { it.deliver(current.address) }
    }

    private fun handlePairing(adapter: UsbBtHci, event: HciProtocol.HciEvent) {
        val size = when (event.code) {
            HciProtocol.EVT_LINK_KEY_NOTIFICATION -> 23
            HciProtocol.EVT_USER_CONFIRMATION_REQUEST -> 10
            HciProtocol.EVT_IO_CAPABILITY_REQUEST, HciProtocol.EVT_PIN_CODE_REQUEST, HciProtocol.EVT_LINK_KEY_REQUEST -> 6
            else -> return
        }
        if (event.params.size != size) return
        val address = HciProtocol.parseBdAddrBytes(event.params) ?: return
        if (address != phone?.address && address != incomingAddress) return
        val raw = event.params.copyOfRange(0, 6)
        val store = keys ?: return
        val keyName = "$localAddress/$address"
        when (event.code) {
            HciProtocol.EVT_IO_CAPABILITY_REQUEST -> adapter.sendCommand(
                HciProtocol.OP_IO_CAPABILITY_REQUEST_REPLY,
                raw + byteArrayOf(HciProtocol.IO_CAP_NO_INPUT_NO_OUTPUT.toByte(), 0, 0x04),
            )
            HciProtocol.EVT_USER_CONFIRMATION_REQUEST -> {
                log("USB 蓝牙请求配对，请在手机上完成确认")
                adapter.sendCommand(HciProtocol.OP_USER_CONFIRMATION_REQUEST_REPLY, raw)
            }
            HciProtocol.EVT_PIN_CODE_REQUEST -> adapter.sendCommand(HciProtocol.OP_PIN_CODE_REQUEST_NEGATIVE_REPLY, raw)
            HciProtocol.EVT_LINK_KEY_REQUEST -> {
                val key = store.getString(keyName, null)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
                if (key?.size == 16) {
                    adapter.sendCommand(HciProtocol.OP_LINK_KEY_REQUEST_REPLY, HciProtocol.encodeLinkKeyReply(raw, key))
                } else {
                    adapter.sendCommand(HciProtocol.OP_LINK_KEY_REQUEST_NEGATIVE_REPLY, raw)
                }
            }
            HciProtocol.EVT_LINK_KEY_NOTIFICATION -> {
                val key = Base64.encodeToString(event.params.copyOfRange(6, 22), Base64.NO_WRAP)
                store.edit().putString(keyName, key).apply()
            }
        }
    }

    private fun checkPresent(selected: Candidate) {
        if (manager.deviceList[selected.device.deviceName]?.let(selected::sameDevice) != true) {
            throw IOException("USB 蓝牙棒已拔出或更换，请重新开始无线连接")
        }
    }

    private fun post(task: () -> Unit) {
        handler?.post { runCatchingStage(task) }
    }

    private fun postDelayed(delayMs: Long, task: () -> Unit) {
        handler?.postDelayed({ runCatchingStage(task) }, delayMs)
    }

    private fun runCatchingStage(task: () -> Unit) {
        if (stopRequested.get()) return finish(null)
        try {
            task()
        } catch (error: Exception) {
            finish(if (stopRequested.get()) null else error.message ?: error.javaClass.simpleName)
        }
    }

    private fun finish(problem: String?) {
        if (isTerminated) return
        stopRequested.set(true)
        handler?.removeCallbacksAndMessages(null)
        runCatching { permissionIntent?.cancel() }
        permissionIntent = null
        if (receiverRegistered) runCatching { app.unregisterReceiver(receiver) }
        receiverRegistered = false
        endpoints.values.toList().forEach { it.dispose() }
        endpoints.clear()
        phone?.l2cap?.close()
        val adapter = transport
        if (adapter != null) {
            // Even when Stop follows a connection immediately, stop being discoverable before releasing USB.
            if (scanning) runCatching { adapter.sendCommand(HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(0), 300) }
            phone?.let { runCatching { adapter.sendCommand(HciProtocol.OP_DISCONNECT, HciProtocol.encodeDisconnect(it.handle), 300) } }
            runCatching { adapter.close() }
        }
        phone = null
        transport = null
        ACTIVE.compareAndSet(this, null)
        isTerminated = true
        worker.quit()
        callback.onClosed(this, problem)
    }

    private fun now() = SystemClock.uptimeMillis()

    companion object {
        private const val USB_POLL_MS = 25
        private const val PRESENCE_POLL_MS = 500L
        private const val PERMISSION_TIMEOUT_MS = 60_000L
        private const val INCOMING_TIMEOUT_MS = 5_000L
        private const val AUTH_TIMEOUT_MS = 35_000L
        private const val ENCRYPTION_TIMEOUT_MS = 5_000L
        private val ACTIVE = java.util.concurrent.atomic.AtomicReference<UsbBluetoothSession?>(null)

        private fun UsbDevice.idText(): String = String.format(Locale.ROOT, "%04X:%04X", vendorId, productId)
    }
}
