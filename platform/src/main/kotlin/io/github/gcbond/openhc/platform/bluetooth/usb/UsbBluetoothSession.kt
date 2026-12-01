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
import io.github.gcbond.openhc.platform.bluetooth.usb.UsbBluetoothTrace.Stage
import io.github.gcbond.openhc.platform.usb.UsbCompat
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Classic Bluetooth transport; boot discovery uses CM591 and existing permissions and link keys only. */
class UsbBluetoothSession(
    context: Context,
    private val name: String,
    private val callback: Callback,
    private val bootDiscovery: Boolean = false,
    private val log: (String) -> Unit,
) : Closeable {
    enum class Cm591Availability(val description: String) {
        MISSING("未枚举到 CM591（10D7:B012）"),
        MULTIPLE("插有多只 CM591，不能自动选择"),
        NO_PERMISSION("车机没授予 CM591 的 USB 访问权"),
        USB_UNAVAILABLE("车机 USB 主机接口不可用"),
        READY("CM591 已获 USB 授权"),
    }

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
    private var discovery: UsbBleDiscovery? = null
    private var keys: SharedPreferences? = null
    private var localAddress: String? = null
    private var scanning = false
    private var nextPresenceCheck = 0L
    private var incomingAddress: String? = null
    private var incomingDeadline = 0L
    private var phone: Link? = null
    private var serviceHandle = 0x10000L
    private val endpoints = linkedMapOf<Int, UsbRfcommEndpoint>()
    private val trace = UsbBluetoothTrace(log)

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
        val connectedAt: Long,
        var securityDeadline: Long,
    ) {
        var encryptionRequested = false
        var receivedAclData = false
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

    /** 只有开机模式且经典蓝牙监听已打开时，才向控制器提交 BLE 发现广播。回调在 USB 工作线程。 */
    fun startDiscovery(data: ByteArray, onResult: (String?) -> Unit) {
        val snapshot = data.copyOf()
        post {
            val beacon = discovery
            val problem = when {
                !bootDiscovery || beacon == null -> "当前没有可用的 USB BLE 广播会话"
                !scanning || endpoints.values.none(UsbRfcommEndpoint::canAccept) -> "USB 经典蓝牙监听还未就绪"
                else -> beacon.start(snapshot)
            }
            onResult(problem)
        }
    }

    fun stopDiscovery() = post { stopDiscoveryOnWorker(resetOnFailure = false) }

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
        val candidates = candidates(connected, cm591Only = bootDiscovery)
        if (candidates.isEmpty()) {
            if (bootDiscovery) throw IOException("开机发现需要一只可用的 CM591（10D7:B012）")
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
            log("USB 蓝牙棒已有系统授权，本次不再申请")
            openDevice(selected)
        } else {
            if (bootDiscovery) throw IOException("CM591 未获系统授权，开机发现不弹框；请手动开始无线连接")
            log("USB 蓝牙棒当前无系统授权，向车机申请")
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
        val justRequested = permissionIntent != null
        permissionIntent?.cancel()
        permissionIntent = null
        checkPresent(selected)
        if (stopRequested.get()) return finish(null)
        if (justRequested) log("USB 蓝牙棒已获系统授权")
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
        if (bootDiscovery) {
            val hasKey = keys?.all?.any { (id, key) ->
                id.startsWith("$address/") && decodeLinkKey(key as? String)?.let { it.fill(0); true } == true
            } == true
            if (!hasKey) throw IOException("这只 CM591 没有保存经典蓝牙配对记录，请先手动扫码投屏一次")
            discovery = UsbBleDiscovery { opcode, params -> adapter.sendCommand(opcode, params, 900) }
        }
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
            if (selectedDevice?.profile?.knownCm591 == false) logScanMode(adapter)
            trace.listening(now())
        }
        if (!endpoint.listenerClosed && !stopRequested.get()) endpoint.listening()
    }

    private fun logScanMode(adapter: UsbBtHci) {
        when (val result = adapter.sendCommand(HciProtocol.OP_READ_SCAN_ENABLE, timeoutMs = 900)) {
            is UsbBtHci.HciResult.Ok -> {
                val scan = HciProtocol.parseScanEnable(result.value)
                if (scan == null) {
                    log("经典蓝牙扫描读回格式异常，无法确认发现和接入状态")
                } else {
                    val inquiry = if (scan and HciProtocol.SCAN_INQUIRY != 0) "开" else "关"
                    val page = if (scan and HciProtocol.SCAN_PAGE != 0) "开" else "关"
                    log("经典蓝牙扫描读回 0x${scan.toString(16)}（发现=$inquiry，接入=$page）")
                }
            }
            is UsbBtHci.HciResult.Failed -> log("经典蓝牙扫描状态未能读回：${result.reason}")
        }
    }

    private fun retire(endpoint: UsbRfcommEndpoint) {
        if (endpoint.released && endpoints[endpoint.channel] === endpoint) {
            endpoints.remove(endpoint.channel)
        }
        if (scanning && endpoints.values.none { !it.listenerClosed }) {
            trace.noLongerListening()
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
            if (incomingAddress != null && elapsed >= incomingDeadline) {
                incomingAddress = null
                trace.note(Stage.TIMEOUT, "USB 蓝牙已接受请求，但等待 ACL 建立超时")
            }
            adapter.pollEvent(if (phone == null) USB_POLL_MS else 0)?.let { processEvent(adapter, it) }
            drainEvents(adapter)
            if (endpoints.values.any(UsbRfcommEndpoint::canAccept)) trace.tick(now())
            phone?.let { current ->
                val packets = adapter.pollAclPackets(USB_POLL_MS)
                // Disconnect also arrives on the interrupt pipe. Process it before queued ACL data.
                drainEvents(adapter)
                if (phone === current) {
                    for (packet in packets) {
                        if (stopRequested.get()) return@runCatchingStage
                        if (packet.handle == current.handle) {
                            if (!current.receivedAclData && bootDiscovery) {
                                current.receivedAclData = true
                                trace.note(Stage.ACL_DATA, "USB 蓝牙收到首个 ACL 数据（链路建立后 ${now() - current.connectedAt}ms）")
                            }
                            current.l2cap.onAclData(packet)
                        }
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
                trace.connectionRequest(request.linkType)
                val known = !bootDiscovery || readLinkKey(request.bdAddr)?.let { it.fill(0); true } == true
                val accept = request.linkType == 1 && phone == null && incomingAddress == null &&
                    known && endpoints.values.any(UsbRfcommEndpoint::canAccept)
                if (accept) {
                    when (val result = adapter.sendCommand(HciProtocol.OP_ACCEPT_CONNECTION_REQUEST, HciProtocol.encodeAcceptConnection(request.rawAddr))) {
                        is UsbBtHci.HciResult.Ok -> {
                            incomingAddress = request.bdAddr
                            incomingDeadline = now() + INCOMING_TIMEOUT_MS
                            trace.note(Stage.ACCEPT, "USB 蓝牙控制器已接受请求，等待建立 ACL")
                        }
                        is UsbBtHci.HciResult.Failed -> trace.note(Stage.ACCEPT, "USB 蓝牙控制器未接受请求：${result.reason}")
                    }
                } else {
                    val reason = when {
                        request.linkType != 1 -> "不是 ACL 请求"
                        phone != null || incomingAddress != null -> "已有正在接入的链路"
                        !known -> "开机发现仅接受已有蓝牙配对的手机"
                        else -> "RFCOMM 服务未就绪或已占用"
                    }
                    trace.note(Stage.REJECT, "本次不接受 USB 蓝牙请求：$reason")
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
            HciProtocol.EVT_SIMPLE_PAIRING_COMPLETE -> {
                if (event.params.size != 7) return
                val address = HciProtocol.parseBdAddrBytes(event.params, 1) ?: return
                if (address == phone?.address || address == incomingAddress) {
                    val status = event.params[0].toInt() and 255
                    trace.note(Stage.PAIRING, "USB 蓝牙 SSP 完成事件（状态 0x${status.toString(16)}）")
                }
            }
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
            if (expected || event.params[9] == 1.toByte()) {
                trace.note(Stage.ACL, "USB 蓝牙 ACL 建立失败（状态 0x${connected.status.toString(16)}）")
            }
            return
        }
        if (!expected || phone != null || event.params[9] != 1.toByte()) {
            if (event.params[9] == 1.toByte()) trace.note(Stage.ACL, "USB 蓝牙 ACL 未对应已接受的请求，已安排断开")
            adapter.sendCommand(HciProtocol.OP_DISCONNECT, HciProtocol.encodeDisconnect(connected.handle), 750)
            return
        }
        val l2cap = L2capLayer(connected.handle, { handle, data -> adapter.sendAcl(handle, data) }, log)
        val connectedAt = now()
        val current = Link(address, connected.handle, l2cap, connected.encryptionEnabled, connectedAt, connectedAt + AUTH_TIMEOUT_MS)
        phone = current
        l2cap.registerService(HciProtocol.L2CAP_PSM_SDP) { bearer ->
            val sdp = SdpServer { endpoints.values.mapNotNull(UsbRfcommEndpoint::serviceRecord) }
            val receive: (ByteArray) -> Unit = { request ->
                trace.note(Stage.SDP, "USB 蓝牙收到 SDP 服务查询（ACL 建立后 ${now() - current.connectedAt}ms）")
                l2cap.send(bearer, sdp.handle(request, bearer.peerMtu))
            }
            receive
        }
        l2cap.registerService(HciProtocol.L2CAP_PSM_RFCOMM) { bearer ->
            val rfcomm = RfcommLayer(
                { frame -> l2cap.send(bearer, frame) }, { bearer.peerMtu },
                { channel -> endpoints[channel]?.canAccept() == true }, log,
            )
            rfcomm.onDlcOpened = { dlc ->
                endpoints[dlc.serverChannel]?.let { endpoint ->
                    trace.note(Stage.RFCOMM, "USB 蓝牙 RFCOMM 通道 ${dlc.serverChannel} 已打开（ACL 建立后 ${now() - current.connectedAt}ms）")
                    endpoint.accept(address, rfcomm, dlc, current.encrypted)
                }
            }
            rfcomm.onDlcClosed = { channel -> endpoints[channel]?.peerClosed(rfcomm) }
            l2cap.onClose(bearer, rfcomm::close)
            rfcomm::onRfcommFrame
        }
        trace.note(Stage.ACL, "USB 蓝牙 ACL 已建立（加密=${if (current.encrypted) "已启用" else "尚未启用"}）")
        if (!current.encrypted) {
            securityCommand(adapter, HciProtocol.OP_AUTHENTICATION_REQUESTED, HciProtocol.encodeAuthenticationRequested(current.handle))
        }
    }

    private fun onAuthenticated(adapter: UsbBtHci, event: HciProtocol.HciEvent) {
        if (event.params.size != 3) return
        val handle = (event.params[1].toInt() and 255) or ((event.params[2].toInt() and 15) shl 8)
        val current = phone?.takeIf { it.handle == handle && !it.encrypted && !it.encryptionRequested } ?: return
        val status = event.params[0].toInt() and 255
        trace.note(Stage.AUTH, "USB 蓝牙认证完成事件（状态 0x${status.toString(16)}）")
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
        trace.note(Stage.ENCRYPTION, "USB 蓝牙链路加密已启用")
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
        // 自动发现不创建或覆盖经典蓝牙密钥：过期或缺失都回到手动扫码处理。
        if (bootDiscovery) when (event.code) {
            HciProtocol.EVT_IO_CAPABILITY_REQUEST -> {
                trace.note(Stage.PAIRING, "开机发现拒绝重新蓝牙配对，请手动扫码")
                adapter.sendCommand(HciProtocol.OP_IO_CAPABILITY_REQUEST_NEGATIVE_REPLY, raw + 0x05.toByte())
                return
            }
            HciProtocol.EVT_USER_CONFIRMATION_REQUEST -> {
                adapter.sendCommand(HciProtocol.OP_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY, raw)
                return
            }
            HciProtocol.EVT_LINK_KEY_NOTIFICATION -> return
        }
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
                val key = readLinkKey(address)
                if (key != null) {
                    try {
                        adapter.sendCommand(HciProtocol.OP_LINK_KEY_REQUEST_REPLY, HciProtocol.encodeLinkKeyReply(raw, key))
                    } finally { key.fill(0) }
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

    private fun readLinkKey(address: String): ByteArray? = decodeLinkKey(keys?.getString("$localAddress/$address", null))

    private fun stopDiscoveryOnWorker(resetOnFailure: Boolean) {
        val failure = discovery?.stop() ?: return
        log("USB BLE 广播未确认停止：$failure")
        if (resetOnFailure && transport?.sendCommand(HciProtocol.OP_RESET, timeoutMs = 750) is UsbBtHci.HciResult.Ok) {
            log("已重置 USB 控制器以终止广播")
        }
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
            stopDiscoveryOnWorker(resetOnFailure = true)
            // Even when Stop follows a connection immediately, stop being discoverable before releasing USB.
            if (scanning) runCatching { adapter.sendCommand(HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(0), 300) }
            phone?.let { runCatching { adapter.sendCommand(HciProtocol.OP_DISCONNECT, HciProtocol.encodeDisconnect(it.handle), 300) } }
            runCatching { adapter.close() }
        }
        phone = null
        discovery = null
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
        private const val WIRED_ADDRESS_TIMEOUT_MS = 450
        private val ACTIVE = AtomicReference<Any?>(null)
        private val ADDRESS_PROBE = Any()

        private fun candidates(devices: Collection<UsbDevice>, cm591Only: Boolean = false): List<Candidate> =
            devices.mapNotNull { device ->
                if (cm591Only && !UsbBluetoothHardware.isCm591(device.vendorId, device.productId)) return@mapNotNull null
                UsbBluetoothHardware.classify(UsbDescriber.describe(device))?.let { Candidate(device, it) }
            }

        /**
         * 供有线选车机身份，只读已授权且唯一优先的蓝牙棒。和无线共用占用闸门，
         * 不重置控制器、不强占驱动、不申请权限；读不到时不能挡住插线。
         */
        fun readAuthorizedAddress(context: Context, log: (String) -> Unit = {}): String? {
            try {
                val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
                val selected = UsbBluetoothHardware.preferred(candidates(manager.deviceList.values)) { it.profile }
                    .singleOrNull() ?: return null
                if (!manager.hasPermission(selected.device)) {
                    log("蓝牙棒没有 USB 授权，有线不弹授权框，继续选用其它地址")
                    return null
                }
                if (!ACTIVE.compareAndSet(null, ADDRESS_PROBE)) {
                    log("USB 蓝牙正在使用，有线本次不探测蓝牙棒地址")
                    return null
                }
                try {
                    val connection = manager.openDevice(selected.device) ?: return null
                    val hci = try {
                        UsbBtHci.open(selected.device, connection, selected.profile, forceClaim = false)
                    } catch (e: Exception) {
                        runCatching { connection.close() }
                        throw e
                    }
                    return hci.use { it.readAddress(WIRED_ADDRESS_TIMEOUT_MS) }.also {
                        if (it == null) log("USB 蓝牙棒未及时返回有效地址，有线继续选用其它地址")
                    }
                } finally {
                    ACTIVE.compareAndSet(ADDRESS_PROBE, null)
                }
            } catch (_: IOException) {
                log("无法只读打开 USB 蓝牙棒，有线继续选用其它地址")
            } catch (_: RuntimeException) {
                log("无法访问 USB 蓝牙棒，有线继续选用其它地址")
            }
            return null
        }

        /** Read-only boot probe, waits in the caller for enumeration/default permission. Never requests permission. */
        fun cm591Availability(context: Context): Cm591Availability = try {
            val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            val devices = usb?.deviceList?.values?.filter { UsbBluetoothHardware.isCm591(it.vendorId, it.productId) }
            when {
                usb == null || devices == null -> Cm591Availability.USB_UNAVAILABLE
                devices.isEmpty() -> Cm591Availability.MISSING
                devices.size != 1 -> Cm591Availability.MULTIPLE
                !usb.hasPermission(devices.single()) -> Cm591Availability.NO_PERMISSION
                else -> Cm591Availability.READY
            }
        } catch (_: RuntimeException) {
            Cm591Availability.USB_UNAVAILABLE
        }

        private fun decodeLinkKey(encoded: String?): ByteArray? = encoded?.let {
            runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull()?.takeIf { bytes -> bytes.size == 16 }
        }

        private fun UsbDevice.idText(): String = String.format(Locale.ROOT, "%04X:%04X", vendorId, productId)
    }
}
