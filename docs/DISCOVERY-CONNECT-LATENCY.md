# 发现与连接阶段的时延分析（对照 HiCar 文档与成熟开源实现）

本文只讨论**从"车机准备好了"到"第一帧画面"**这一段，不涉及编码、解码、渲染和数据面吞吐。
所有"预期收益"都是按代码路径推算的数量级，**尚未实车测量**；每一条都写了验证方法，未测之前不要写进 README 的"已优化"。

## 0. 落地状态（v40238）

| 条目 | 状态 | 说明 |
|---|---|---|
| §5 阶段埋点 | **已实现** | 无线连接在投屏开始/收尾时打一条 `连接耗时（…）` 摘要；热点预热、广播时刻另记 |
| §4.1 广播间隔 200 ms → 30 ms | **已实现** | `UsbBluetoothSession.LE_ADVERTISING_INTERVAL_MS` |
| §4.3 RFCOMM 监听快起 | **已实现** | 30/60/120/240/300…，仍 10 轮 |
| §4.4 手动扫码预热热点 | **已实现** | 手机蓝牙连上即预热（USB 蓝牙棒路径） |
| §4.7 TCP_NODELAY | **已实现** | java.net `tcpNoDelay` + lwIP `tcp_nagle_disable` |
| §4.10 通道号缓存 | **未做** | 手机侧控制服务的通道号只能从 SDP 拿到，安卓公开接口读不到；要做需要自己实现 SDP 客户端，不属于"低成本" |
| §4.11 连接串并行化 | **未做** | 复看代码后收益只有本地监听开好那几毫秒（要 MAC 的那一个蓝牙往返省不掉），不值当改状态机 |
| §4.12 失败分级重试 | **已实现（v40239）** | 认证子通道超时可重试；重试 3 次、5/10/15 秒；补「握手后 20 秒没请求认证子通道」看门狗；认证子通道等待 5→15 秒 |
| §4.9 车机主动拨号 | **第一步（v40239，试验开关）** | 广播后由 CM591 主动建 ACL（HCI Create Connection），看手机 HiCar 会不会因此立刻发起 RFCOMM；25 秒无动静断开并重新广播。完整拨号（SDP 查通道 + 建 RFCOMM）要等这一步的结论 |
| §4.2 / §4.5 / §4.6 / §4.8 / §4.13 | 待做 | 见下文各自的收益与风险 |

下面保留原始分析，便于对照下一批改动。

## 0.1 2026-12-08～09 实车日志的结论（v40238）

14 次会话：8 次出画、4 次真失败、2 次手机不在场（120 秒发现超时）。冷启动到出画 43.6～58.0 秒，其中：

| 段 | 实测 | 结论 |
|---|---|---|
| 会话开始 → 广播 | 9.5～12.1 s | 全是「开机广播延迟 30 秒」这个设置剩下的等待（应用 19.5～20.7 秒就起来了）。**但 2026-12-09 的 v40239 实测证明不能简单改成 10 秒**：本地热点必须等开机后 30 秒才稳，见下面「0.2」 |
| 广播 → 手机 ACL | 7.9～28.0 s | 最大项；30 ms 广播下仍这么长，说明等的是手机侧扫描/确认，不是广播间隔 |
| 认证 | 0.65～1.07 s | 正常 |
| 热点 | 0.09～0.52 s | 预热生效（认证时热点已在） |
| 协商 | 0.18～0.50 s，两次 13.0/13.3 s | 手机在协商确认前停顿十几秒，疑似手机扫网；频率仍是推测值（§4.8） |
| 入网 + 会话 + PLAY + 首帧 | 2.5～3.5 s | 正常 |

失败全部落在认证子通道这一步：

1. 车机开好 FE36、回了通道号，手机 5 秒内没连（12-08 13:48、12-09 08:44）。成功时手机 0.1～0.4 秒就连上。这类失败**没有重试标记**，整次发现直接放弃，用户只能重启车机。
2. 手机连上控制通道、握手完成后既不请求认证子通道、也不关连接（08:33），**这个空档没有超时**，靠手机 9.3 秒后自己关连接才结束；重试 1 手机连上 8 ms 就关，重试 2 手机 120 秒没出现。

对应 v40239 的改动见下面 §0 状态表。

## 0.2 2026-12-09 晚些的实测：本地热点的开机窗口（v40239 → v40240）

把开机广播延迟降到 10/15/20 秒后，冷启动 5 次里成功 1 次，失败都不是认证或协商，而是**本地热点**：

| 现象 | 日志证据 |
|---|---|
| 热点被系统收回 | 开机后 19.1 秒申请，21.4 秒报「热点开起来了」，等到 7 秒上限时系统 AP 状态已经是 **11（DISABLED）**，网卡上没有 IPv4 |
| 热点开着但网卡没地址 | 开机后 64 秒申请，AP 状态一直是 **13（ENABLED）**，但 7 秒（重开后又是 7 秒）都只看到 ppp0，没有 wlan 地址 |
| 对照：30 秒申请全部正常 | v40238 的 8 次冷启动，热点都在开机后 30.1～30.6 秒申请，就绪只用 0.1～0.9 秒 |

结论：安卓 4.2 的旧接口热点在系统 Wi-Fi 服务初始化完之前开不稳。**热点是这条连接必须的，所以发现整体不能早于开机后 30 秒**——v40240 把这条做成硬下限（用「车机自带热点」时除外）。

这解释了为什么「手动扫码」一直能成功：手动扫码都在开机一分钟后，热点早已过了这个窗口。

## 1. 结论

1. 协议本身没有多少可压的：认证、设备会话、投屏 SETUP 都是严格的一问一答，且顺序由 HiCar 规定（认证先于 Wi-Fi 协商）。
   这几段合计约 1～2 秒，能挤出来的只有几十毫秒级（见 §4.7 TCP_NODELAY、§4.11 并行化）。
2. 时间主要花在四处的**等待**上：手机什么时候看到 BLE 广播、经典蓝牙什么时候连上、热点什么时候可用、
   手机什么时候入网。这四处都是"我们能改变条件、不能直接控制对端"的地方，也正是还有优化空间的地方。
3. 当前实现里有几处**串行点**是纯粹的实现选择，不是协议要求，改起来最便宜：
   - CM591 手动扫码时热点在**认证通过后**才开（开机发现路径已经提前了，手动路径没有）；
   - 车机拨号前每次都去取手机蓝牙名（`BluetoothDevice.getName()`）；
   - 车机拨号每次都按 SDP 查手机的控制服务通道号，没有缓存；
   - 连接结束后热点**立刻**关闭，下一次连接要撞 3.5 秒的最小申请间隔；
   - CM591 的 BLE 广播间隔是 200 ms（系统蓝牙路径是 100 ms）。
4. 不可控项要写在前面：手机端的确认弹窗、系统 `BOOT_COMPLETED`（实测约开机后 24～25 秒）、
   手机侧的 Wi-Fi 扫描策略与 DHCP。这三项决定了"再优化也只能到这个数"。

## 2. 现状分阶段

### 2.1 无线（CM591 或系统蓝牙 → 热点 → TCP）

| # | 阶段 | 现状 | 关键常量 / 位置 | 可压缩性 |
|---|---|---|---|---|
| W1 | 系统开机到应用能动 | 冷启动等 `BOOT_COMPLETED`，实测约 24～25 秒 | `app/.../startup/BootStartReceiver.kt` | 不可控（可用 USB 接入提前起，见 §4.2） |
| W2 | 冷启动缓冲 | 从**开机**算起 10 秒（可选 5～32） | `UsbBootDiscoveryPolicy.DEFAULT_BOOT_SETTLE_UPTIME_MS`（`startup/UsbBootDiscoveryPolicy.kt:34`） | 可压缩（§4.2） |
| W3 | 开 RFCOMM 监听 | 10 轮 × 300 ms 重试，冷启动可能用到后几轮 | `RfcommListeners.ROUNDS/INTERVAL_MS`（`platform/.../bluetooth/RfcommListeners.kt:443`） | 可压缩（§4.3） |
| W4 | 发 BLE 广播 | CM591：**200 ms**、不可连接；系统蓝牙：约 100 ms、低延迟档 | `UsbBleDiscovery.parameters()`（`platform/.../usb/UsbBleDiscovery.kt:48`）、`BleBeacon`（`platform/.../BleBeacon.kt:98`） | **可大幅压缩**（§4.1） |
| W5 | 手机发现 → 经典蓝牙连上 | 取决于手机侧扫描占空比与用户确认 | — | 半可控（§4.1、§4.9） |
| W6 | 蓝牙控制握手 | 5 秒超时，正常几百毫秒 | `WirelessTimeouts`（`core/session/.../WirelessReceiverConfig.kt:115`） | 基本到顶 |
| W7 | 认证子通道 + 认证 | 子通道 5 秒超时、认证 120 秒超时，正常 1～2 秒 | 同上 | 基本到顶 |
| W8 | 热点就绪 | 开机发现：广播确认即预热；**手动扫码（CM591）：认证后才开** | `WirelessController.syncHotspotStandby`（`wireless/WirelessController.kt:1770`）、`WirelessReceiverSession.startNetwork` | **可压缩 1～2 秒**（§4.4） |
| W9 | 热点重开 / 冷却 | 两次申请至少隔 **3.5 秒**；旧系统无 IPv4 时最多等 7 秒再关掉重开 | `LocalHotspotRules.MIN_GAP_MILLIS`（:302）、`addressWaitMillis`（:352） | 可压缩（§4.6） |
| W10 | 数据通道协商 | 协议要求认证后；实测手机约 1 秒后才发请求 | `WirelessReceiverSession`（协商应答等热点） | 半可控（§4.4） |
| W11 | 开 TCP 监听 → 要 MAC → 发连接串 | 串行：监听开好才要 MAC | `WirelessReceiverSession.onWifiControlListening`（:830） | 微优化（§4.11） |
| W12 | 手机入网 + TCP | 取决于热点频率/信道报得对不对、DHCP | 连接串里的频率一般来自**推测值**（`LocalHotspotRules.estimateFrequency`） | 可改善（§4.8） |
| W13 | 设备会话 + 投屏 SETUP/PLAY | 多轮一问一答，几十毫秒级 | `core/dmsdp`、`core/hisight` | 基本到顶（§4.7） |

### 2.2 有线

| # | 阶段 | 现状 | 位置 |
|---|---|---|---|
| C1 | 插线识别 | USB 广播 + 150 ms 轮询（前 8 秒快轮询） | `WiredSession.FAST_DISCOVERY_POLL_MS`（`platform/.../usb/WiredSession.kt:563`） |
| C2 | 第一次 USB 授权 | 系统弹窗，未授权时是**数秒到十数秒级**的人工时间 | `WiredSession.awaitPermission` |
| C3 | 发 carInfo | 失败重试 3 次、间隔 300 ms | `WiredSession.CAR_INFO_ATTEMPTS/RETRY_DELAY_MS`（:567-568） |
| C4 | 手机切成 USB 网卡 | 1～3 秒（手机侧） | — |
| C5 | 第二次 USB 授权 | 网卡是**另一台设备**，通常要再授权一次 | `WiredSession.awaitPermission` |
| C6 | 网络 + 控制握手 + 认证 + 设备会话 + 投屏 | 同无线 W6/W7/W13 | — |
| C7 | 断开后重连 | 要求"拔线等 5 秒再插" | `ConnectionController.REPLUG_ABSENT_MS`（:982） |

## 3. 对照

### 3.1 HiCar 官方文档（对得上 / 对不上）

- 流程是固定的四段：**蓝牙服务发现 → 配对 → RFCOMM 连接 → Wi-Fi 连接**；BLE 广播的唯一作用是把车机的
  **BR 地址**交给手机（BLE 侧用随机地址，固定地址必须让手机拿到）。
  [wireless-connection-process](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/wireless-connection-process-0000001052464951)
  · [配置 BLE](https://device.harmonyos.com/cn/docs/devicepartner/DP-HiCar-Guides/config-ble-0000001055654311)
- RFCOMM 上先建**蓝牙数据通道**（专门用于鉴权），鉴权之后才协商 Wi-Fi 参数。我们的实现顺序与之相同，
  所以"把热点提前到认证之前"只能省**本地动作**的时间，不能省协议往返。
  [note](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/note-0000001194049481)
- 组网是**车机开 AP、手机当 STA**，不是 P2P 协商；开热点默认会关掉车机 Wi-Fi（`persist.sys.hicar.apsta.coexist` 缺省 0），
  `persist.sys.hicar.reuse.ap` 允许**复用**车机已有热点。这两条正好解释了 v40235/v40236 为什么容易踩：
  我们改的正是"什么时候开这个会顶掉车机 Wi-Fi 的热点"。
  [无线连接参数](https://device.harmonyos.com/cn/docs/devicepartner/dp-hicar-guides/wifi-parm-0000001261116881)
- 频段：HiCar 默认用 5 GHz 信道 **36/40/44/48/149**，厂商可配，手机在列表内协商。
  [设置无线连接参数](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/setting-wireless-connection-parameters-0000001147240376)
- 控制/认证是 RFCOMM UUID `0000FE35`；华为甚至建议**直接按通道号建 socket、不走 SDP**。
  [车机蓝牙推荐使用 HiCar](https://developer.huawei.com/consumer/cn/doc/hicar-guides/bluetooth-recommended-connection-0000002681975994)
- 官方文档没有给出"连接时延"的数值指标；SDK 只暴露广播的 min/max interval 与 timeout，没有推荐值。
- 广播载荷：我们的 `BleAdvertisement.payload` 里**没有** BR 地址，手机拿的是广播的**发送地址**。
  文档说地址必须让手机拿到——用系统蓝牙发广播时如果控制器开了 LE 隐私（随机地址），这条路会断。
  应用里已有"声明随机地址"的调试开关，这里只记为待核对项，不当作时延问题。

### 3.2 成熟开源实现的可借鉴点

- **LinkeZhang 的 OpenHC 分支**：部分车机 SDP 查得到通道号却不建链，只能 30→1 逐个试，一次要"省掉二十来秒"；
  记住通道号之后"**1 秒内连上**"。并且明确反对"以手机蓝牙已连作为拨号前置条件"。
  [releases](https://github.com/LinkeZhang/OpenHC/releases)
- **DiPlay**：每次无线连接前做一次本机地址名解析，在 BYD Android 10 上要 **20 秒**，改成直接取地址后约 **50 ms**。
  这是整条链上单点收益最大的一类问题（我们目前没有这个解析，但有同类的 `getName()`）。[DiPlay 0.2.22](https://github.com/shihabal3amri/DiPlay/releases/tag/v0.2.22)
- **AA Wireless 方案**：整条链 30 秒～1.5 分钟，作者归因于"链路重试被放大"。[issue #253](https://github.com/nisargjhaveri/WirelessAndroidAutoDongle/issues/253)
- **CarPlay 工程数据**（量级参考）：发现 1～3 秒、凭据交换 <1 秒、Wi-Fi 关联 1～2 秒，整机 5～8 秒。[DIYCarPlay](https://diycarplay.com/blog/wireless-carplay-bluetooth-wifi-pairing/)
- **Android 平台**：BLE 三档广播约 1000/250/100 ms，规范区间 20 ms～10.24 s；发现期望时延粗略为
  "广播间隔/2 + 扫描占空比惩罚"。SoftAP 在 AOSP 里启 hostapd 后固定等 2 秒才算就绪。

## 4. 优化方案

按"收益/风险/改动量"排序。**每条都要求先有测量（§5）再上车**。

### 4.1 CM591 广播间隔 200 ms → 20～30 ms（发现阶段最便宜的杠杆）

- **现状**：`UsbBleDiscovery.parameters()` 写死 `0x0140`（320 × 0.625 ms = 200 ms），`ADV_NONCONN_IND`，37/38/39 三信道。
- **改法**：前 30 秒用 30 ms（单位 0.625 ms，对应 48，即 `0x0030` 小端 `30 00`），之后退到 100 ms（对应 160）；
  两个值做成可调设置，便于 A/B。
- **预期**：如果手机是低占空比扫描（典型 1.28 s 一次、窗口 11.25 ms），命中概率 = 窗口/间隔：
  200 ms 时约 5.6%（期望约 18 个扫描周期，约 23 秒），30 ms 时约 37%（期望约 3 秒）。
  如果手机是连续扫描，收益只有"间隔的一半"这种量级（100 ms）。
- **风险**：与 2.4 GHz 热点共存时的空口占用（3 信道、30 ms 间隔约占 1～2% 空口，可接受）；USB 供电无功耗顾虑。
- **验证**：对比日志"CM591 已确认启动 BLE 发现广播" → `PhoneBluetoothConnected` 的差值分布（P50/P95），
  只取没有人工确认的那几次。

### 4.2 用"就绪信号"代替固定的开机缓冲

- **现状**：冷启动缓冲从**开机**算起固定 10 秒，不看 USB 是否就绪、蓝牙栈是否起来。
- **改法**：条件改为"USB 就绪（HCI Reset 成功、监听已开）+ 1～2 秒缓冲"，上限仍受 10 秒约束；
  并把默认档位从 10 秒降到 5 秒（有三次冷启动日志支撑后再改）。
- **依据**：应用已经有"CM591 默认 USB 授权"这条早期入口（`UsbBootDiscoveryPolicy.Trigger.USB_DEFAULT_GRANT`），
  USB 枚举通常远早于 `BOOT_COMPLETED`；如果能从这条入口起来，广播可以提前十几秒。
- **风险**：冷启动蓝牙协议栈不稳（早期版本固定 32 秒就是为这个），所以要保留"堆栈没起来就回退到时间点"的逻辑。
- **验证**：日志里"开始自动发现（开机后 X ms）"与"已确认启动 BLE 发现广播（开机后 X ms）"。

### 4.3 RFCOMM 监听重试改成"快起"

- **现状**：10 轮 × 300 ms，冷启动最坏要等 2.7 秒才能出 `PairingReady`（广播要等它）。
- **改法**：间隔改成 30/60/120/240/300/300…（轮数不变），前几轮几乎立刻重试。
- **预期**：冷启动最多省 1.5～2 秒；对热启动无影响。
- **风险**：极低（AOSP 自己也是 10 次 × 300 ms，我们只是把前几次压缩）。
- **验证**："开监听成了（第 N 轮）"与 `PairingReady` 的时间差。

### 4.4 手动扫码（CM591）在"手机蓝牙连上"时预热热点

- **现状**：`syncHotspotStandby` 对 `Kind.MANUAL` + USB 的组合返回 false，热点只能等认证通过、
  会话发出 `StartWifiNetwork` 才开（`WirelessReceiverSession.startNetwork`）。开机发现路径（`USB_BOOT`）已经在广播确认时预热。
- **改法**：收到 `PhoneBluetoothConnected` 就预热（此时手机已经找到车机，不会白顶掉车机 Wi-Fi）；
  想更激进可以在点"开始"时就预热（与系统蓝牙路径现有的行为一致）。
- **预期**：认证后到"协商应答"之间省掉热点开启的 1～2 秒（旧接口轮询 250 ms + 系统开热点）。
- **风险**：低。注意 v40235 的教训是"开热点**早于广播**"，这里是在手机已经连上来之后，性质不同。
- **验证**：`Authenticated` → `WifiNetworkReady`（若已预热，应为"已经就绪"）、`DataChannelNegotiated` 的间隔。

### 4.5 车机拨号前不再取手机蓝牙名

- **现状**：`beginReconnect` 每次都 `adapter.getRemoteDevice(address).name`（`WirelessController.kt:1053`、:1114）；
  取不到就**直接放弃拨号**。名字只用于请手机开认证子通道时的业务标签。
- **改法**：首次连成功后把名字和地址一起存进 `known_phones`（现在是只存地址，`WirelessPreferences.rememberPhone`）；
  拨号只读缓存；缓存为空时用"上次成功的名字/设备名兜底"，或异步取名字、取不到先用占位值并日志标注。
- **预期**：去掉一次远端名请求（几十毫秒到数秒，视车机栈而定），并消除"读不到名字就不拨"这个静默失败。
- **风险**：低；需要确认协议对业务标签是否允许为空或与实际蓝牙名不一致（实车只验证过一致的情况）。
- **验证**：日志"读不到这台手机的蓝牙名，不拨"是否消失；拨号时刻到 `PhoneBluetoothConnected` 的间隔。

### 4.6 热点"懒关闭"，避开 3.5 秒冷却

- **现状**：一次连接结束 `syncHotspotStandby` 立刻 `coolDown`；下一次连接要重新申请，
  受 `MIN_GAP_MILLIS = 3500` 约束，还要再等系统开热点。
- **改法**：用户"停止"或空闲超过 60～120 秒才关；连接自己断掉、或马上要重试的场景保持热着。
- **预期**：停止后立刻重连省 3.5 秒 + 开热点 1～2 秒；CM591 的 3/6 秒自动重试也不再撞冷却。
- **风险**：中——车机 Wi-Fi 被占用更久（单射频车机这段时间上不了网），需要设置项和默认值取舍。
- **验证**：连续"停止 → 开始"三次，看 `WifiNetworkReady` 的时刻。

### 4.7 TCP_NODELAY

- **现状**：`SystemSessionSockets` 创建 socket 后没有设 `tcpNoDelay`（`core/session/SessionSockets.kt:72-82`）；
  lwIP 侧 `oh_tcp_connect` / accept 也没 `tcp_nagle_disable`（`platform/src/main/jni/lwip-ipv4/session_sockets.c:165`）。
- **改法**：两条后端都在建连后打开；写路径保持"一帧一次 write"。
- **预期**：严格一问一答的握手几乎为 0；连发小包（服务列表、时间同步、触摸）时每段最多 40 ms 的延迟与合并。
- **风险**：可忽略（帧本身已经是应用层整包）。
- **验证**：不好单独测，作为常规加固。

### 4.8 让连接串里的频率/信道是实测值

- **现状**：旧接口热点不设信道（`LegacyHotspot.configuration()` 只写 SSID/口令），
  频率多半是**推测值**（2.4 GHz 第 6 信道）。连接串里之所以带信道号，多半就是让手机按已知信道去找网
  （这一点在 `core/nearby/README.md` 里标为未验证）；猜错时至少会多一轮扫描，重时直接连不上。
- **改法**：在旧接口上用反射写 `apBand`/`apChannel`（字节能写才写，失败回退），或开好后从
  `getWifiApConfiguration()` 读回真实信道（`LegacyHotspot.bandHint` 已经在做，只是安卓 4.x 上 `WifiConfiguration`
  没有这两个字段，读不到）；车机支持 5 GHz 时优先 36/40/44/48/149，与 HiCar 文档的默认列表对齐。
- **预期**：消除"频率推测错 → 手机找不到网 → 重开热点"的整轮代价（3.5 秒 + 7 秒 + 重试）；
  5 GHz 还顺带避开蓝牙/2.4 GHz 共存造成的卡顿。
- **风险**：中——老车机不吃隐藏字段、或不支持 5 GHz；必须保留"读不到就按现在的推测值"的退路。
- **验证**：日志"热点就绪…频率：X（系统回报/配置/推测）"，以及连接串信道号与手机是否一次入网。

### 4.9 开机回连改成"广播 + 拨号"并行

- **现状**：`USB_BOOT` 只发广播等手机来连；`Kind.RECONNECT` 只在"手机蓝牙已连上车机"或"界面回到前台"时才拨。
  `startWithDial` 这个"广播同时拨号"的入口只用在手动点开始时。
- **改法**：`USB_BOOT` 的会话改用 `startWithDial`：广播照发，同时拨最近那台已配对手机；
  谁先连上走谁（会话已经实现）。`ReconnectTriggers` 里"必须先看到蓝牙已连"的前置条件放宽。
- **依据**：华为文档建议按通道号建 socket、LinkeZhang 明确"不应以蓝牙已连作为拨号前置条件"；原厂车机也是车机主动拨。
- **预期**：省掉"手机侧扫描 + 建立 ACL"整段（数秒），且不依赖手机侧 HiCar 是否在扫描。
- **风险**：中——手机没跑 HiCar 服务时这次拨号必然失败（不影响广播路径）；可能在手机上弹出提示。
  需要 A/B 开关，并确认失败时不消耗"一次蓝牙连接只拨一次"的名额以外的东西。

### 4.10 缓存车机拨号的 RFCOMM 通道号

- **现状**：`RfcommClient` 在 `channel == null` 时走 `createInsecureRfcommSocketToServiceRecord`，每次都要 SDP；
  只有认证子通道用的是手机在应答里给的通道号。
- **改法**：首次拨通后记下控制服务用的通道号（`LocalHotspot` 那类设置里），下次先按通道号直连，失败回退 SDP。
- **预期**：省一次 SDP 往返（0.1～1 秒），并规避"SDP 查得到却不建链"这类车机栈问题。
- **风险**：低（有回退）；通道号在手机重装 HiCar 后可能变，靠回退兜住。
- **验证**：日志区分"按通道号直连"与"按 SDP 查"。

### 4.11 连接串路径并行化

- 热点一就绪就先把 WiFi 上的控制监听开好（端口只在连接串里用到），不要等协商确认；
- 要 MAC 与开监听并行发出，省一个蓝牙往返（`WirelessReceiverSession.onWifiControlListening`）。
- 预期：几十毫秒；风险：低。

### 4.12 分级重试扩展到回连路径

- **现状**：只有 `USB_BOOT` 有 3 秒/6 秒的重试预算；`RECONNECT` 遇到暂态失败只能等下一次蓝牙连接或界面回到前台。
- **改法**：对明确是暂态的失败（蓝牙握手超时、认证超时、入网超时）给两次 2 秒/5 秒重试，
  对"手机明确拒绝 / 要输码"不重试（现有 `retryHint` 已经能区分）。
- **预期**：把"第一次没连上"从"等一分钟"变成"多等几秒"。
- **风险**：中——可能让手机多弹一次确认；需要实际观察。

### 4.13 有线两处

- **重插等待 5 秒**（`REPLUG_ABSENT_MS`）：实测手机约 1.5 秒退回普通状态，可以试 3 秒；
  但要保留"发过 carInfo 后手机不理"的保护，失败时退回 5 秒。
- **第二次 USB 授权**：网卡是另一台设备，通常要再点一次授权。这往往是**有线首连最大的时间项**，
  目前只能引导用户勾"始终允许"。值得在界面上把这一步做成显式提示（现在的进度提示不够突出）。

## 5. 先做的测量（P0）

没有这一步，上面所有数字都只是估算。

1. 在 `WirelessController` 与 `ConnectionController` 的会话结束时输出**一条**摘要行，例如：
   `连接耗时：广播 3200ms｜蓝牙 1800ms｜认证 1200ms｜协商 1000ms｜热点 0ms（已预热）｜入网 2400ms｜会话 900ms｜首帧 200ms`。
   时间一律用 `SystemClock.elapsedRealtime()`（开机阶段墙钟可能跳变，代码里已经在这么做）。
2. 阶段取点直接复用现有事件：`TrustedReconnectReady`（广播前）、`BeaconStatus.Advertising`（广播已发）、
   `PhoneBluetoothConnected`、`AuthStarted`/`Authenticated`、`WifiNetworkReady`、`DataChannelNegotiated`、
   `ConnectionInfoSent`、`PhoneConnected`、`DeviceSessionReady`、`PlayAccepted`、`VideoStarted`。
3. 基线：三次冷启动 + 三次"停止后重连"，分别看 P50/P95；再区分"有手机确认"和"无确认"两类样本。
4. 每个改动都配一个设置开关或调试项，按"三次冷启动"为一组对照（README 里已经写了这个纪律）。

## 6. 不建议现在做

- **热点先开好再发广播**（v40235）：实车失败率高，已回退。若要重试，限制成"热点本来就是开的、只是没关"这种不产生新开热点动作的情形。
- **开热点前自动关车机 Wi-Fi**（v40236）：改变了车主的网络状态，失败面更大。
- **用静态 IP 跳过 DHCP**：手机侧行为不受控，收益约 0.2～1 秒，风险高。
- **改走 Wi-Fi Direct**：协议里虽然有"直连组"格式，但老车机的 P2P 支持不确定，改造面也大；HiCar 文档描述的就是 AP + STA。

## 7. 建议批次

| 批次 | 内容 | 理由 |
|---|---|---|
| 1 | §5 埋点 + §4.3 + §4.5 + §4.7 + §4.10 | 全部不改变连接时序，风险最低，先把测量和"静默失败"修掉 |
| 2 | §4.1 广播间隔 + §4.4 手动预热 | 收益最大、可单开关回退，适合一起实车对照 |
| 3 | §4.6 懒关闭 + §4.11 并行 + §4.9 广播+拨号并行 | 有行为变化，需要单独的 A/B |
| 4 | §4.8 显式信道/5 GHz + §4.12 分级重试 + §4.13 | 依赖车机硬件和实车观察 |

## 8. 参考

- HiCar：[无线连接流程](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/wireless-connection-process-0000001052464951)、
  [配置 BLE](https://device.harmonyos.com/cn/docs/devicepartner/DP-HiCar-Guides/config-ble-0000001055654311)、
  [无线连接参数](https://device.harmonyos.com/cn/docs/devicepartner/dp-hicar-guides/wifi-parm-0000001261116881)、
  [设置无线连接参数](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/setting-wireless-connection-parameters-0000001147240376)、
  [车机蓝牙推荐使用 HiCar](https://developer.huawei.com/consumer/cn/doc/hicar-guides/bluetooth-recommended-connection-0000002681975994)
- 开源：[LinkeZhang/OpenHC releases](https://github.com/LinkeZhang/OpenHC/releases)、
  [DiPlay v0.2.22](https://github.com/shihabal3amri/DiPlay/releases/tag/v0.2.22)、
  [WirelessAndroidAutoDongle #253](https://github.com/nisargjhaveri/WirelessAndroidAutoDongle/issues/253)
- 平台：[AOSP SoftAP](https://source.android.com/docs/core/connect/wifi-softap)
