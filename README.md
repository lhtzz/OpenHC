# OpenHC · 比亚迪宋 DM 2017 车机适配

**开源的 HiCar 车机端。** 装在安卓车机上，华为手机用数据线或无线投屏到车机屏幕。本分支 `OpenHC-byd-songdm-2017` 面向比亚迪宋 DM 2017 的 Android 4.2.2 车机，代码基线为 OpenHC `0.3.0-android4`，当前源码版本为 `0.3.0-songdm17-v40236`（最近一次实车验证版本为 `v40234`；`v40235`、`v40236` 尚未试车验证）。

[更新记录](CHANGELOG.md) · [有线免 VPN](docs/ANDROID4-NOVPN.md) · [USB 蓝牙无线与开机发现](docs/ANDROID4-USB-BLUETOOTH.md) · [本地构建与签名](docs/LOCAL-BUILD-AND-SIGNING.md) · [第三方声明](docs/THIRD_PARTY_NOTICES.md) · [借鉴与来源](#借鉴与来源) · [从源码构建](#构建)

最低安装要求为 Android 4.1（API 16），不代表其它车机都能正常连接。按本分支指引构建 OHiCar；[上游 OpenHC 安装包](https://github.com/GGBondLab/OpenHC/releases/latest)不是本分支的车机适配包。

## 版本与验证状态

| 项 | 值 |
|---|---|
| 分支 | `OpenHC-byd-songdm-2017` |
| 源码基线 | 提交 `2048e03`（v40229 适配基线） |
| 当前源码版本 | `0.3.0-songdm17-v40236`（versionCode 40236） |
| 默认发布包名 | `io.github.gcbond.ohicar`（`-Popenhc.api17Profile=ohicar`） |
| songdm17 共存包 | 包名 `io.github.gcbond.openhc.songdm17`，应用名 `OpenHC`（`-Popenhc.api17Profile=songdm17`） |
| 最新本地构建 | `OpenHC-v40236.apk`（6,813,125 B，SHA-256 `782408FEAA2889F275FAA57B26736988EDF9D007A1E1D155862746D2CD9F785D`） |
| 最低系统 | Android 4.1（API 16） |
| v40229 基线记录 | 1,260 项单元测试通过；v1 签名及 Android 4.1/4.2 校验通过；内嵌连接身份、原生库与 v40228 基线一致；APK SHA-256 `9EC6D5FBD67DC7A2941E9CC3B6AA3728F0199306E17D5C8C285A9FD9D2A9FF55` |
| 当前构建校验 | v40236：app 287 项与 platform 单元测试通过、app lint 通过；v1/v2/v3 签名、内嵌连接身份、zipalign 校验通过 |
| 实车验证 | v40229～v40234 均已实车验证通过；v40234 的 CM591 发现时预热热点实测连接明显更顺畅 |
| 待复测 | v40235 的「热点先就绪再发 BLE 广播」、v40236 的「旧系统开热点前自动关车机 WiFi 并恢复」 |

发布构建、签名和校验的完整步骤见 [本地构建与签名](docs/LOCAL-BUILD-AND-SIGNING.md)。

## 默认设置（v40231 起）

新安装默认：**全屏显示关、插线自动连接开、主题浅色、记录诊断日志关、导航声道 10、音乐声道 6、开机广播延迟 10 秒**。

其他常用默认：仅有线连接关、有线免 VPN 开、使用 USB 蓝牙棒关、车机自带热点关、开机自动启动关、CM591 开机自动发现关、系统蓝牙自动回连开、把手机的声音放到车机上开、方向盘媒体键开。设置页里保存过的值优先于默认值。

## 连接条件

装在**车机**上，不是手机上。需要车机允许安装 APK，不需要 root、ADB、系统签名或车机预装 HiCar，也不需要注册账号。

- **有线**：车机需能访问手机切换后的 USB 网卡，手机需关闭「USB 调试」。默认用应用内 lwIP（[来源与许可](#借鉴与来源)）；若此前保存了 VPN 模式，可在「设置 → 连接方式 → 有线免 VPN」切换，下次连接生效。
- **无线**：有可用的系统经典蓝牙时可走系统蓝牙；只有原车蓝牙音乐、电话功能不代表第三方应用能访问它。也可用 CM591（`10D7:B012`）代替系统蓝牙；其它标准 USB HCI 设备仅尝试手动扫码，需逐款验证。需要主机加载厂商固件的型号（如 Realtek RTL8761 系列的 `0BDA:A729`）已移除专用支持。
- **热点**：蓝牙用于发现、认证和网络协商，手机最终加入车机 Wi‑Fi 热点传输投屏。旧车机无法稳定创建应用热点时，可改用已验证的车机自带热点。
- **手机**：需要支持 HiCar。本分支有华为 Mate 70 Pro+ 的实车记录，不保证其它手机或系统版本可用。

## 功能

- 画面：帧率自动跟随车机屏幕刷新率；清晰度三档可选；可全屏，也可保留车机底部导航栏。
- 触摸：多指操作，地图可以双指缩放。
- 声音：音乐和导航播报分开放；可以在设置里分别指定导航声道和音乐声道（编号同 DiPlay），带试听。
- 方向盘按键：上一首、下一首、播放 / 暂停。
- 免码回连：第一次输入车机上显示的连接码，之后不用再输。
- 无线自动发现：CM591 可在已配对、系统已授权的情况下试用开机 BLE 发现，由手机发起连接；v40235 起先开热点、等网卡 IPv4 就绪再发 BLE 广播，v40236 起旧系统开热点前先自动关闭车机 WiFi；免输配对码不等于免点手机端确认。
- 可选：开机自动打开、插线时静默连接、无线结束后恢复车机 Wi‑Fi；USB 设备是否需要再次授权由车机系统决定。诊断日志支持关闭记录和清空全部。

## 使用

1. 车机安装 OHiCar。已有 OHiCar 时优先用相同包名和签名覆盖升级，保留设置和配对；不要为升级先清理数据。若要和现有版本并存测试，可另打一个改过包名的安装包（见 [本地构建与签名](docs/LOCAL-BUILD-AND-SIGNING.md)），不同包名不能互相覆盖升级。
2. **有线**：首页点「开始」后插数据线，首次按手机提示确认并输入车机显示的连接码。
3. **USB 蓝牙无线**：在「设置 → 连接方式」关闭「只用数据线连接」、开启「使用 USB 蓝牙棒」，按提示授权，再从首页开始无线并扫码。先确认能认证、加入热点并正常投屏。
4. **CM591 开机发现（可选）**：先完成一次无线投屏并为 CM591 设置默认 USB 授权，再到「设置 → 启动」开启「CM591 开机自动发现」。开机广播延迟默认 10 秒（可选 5～32 秒，v40229 曾固定 32 秒），不主动拨号；v40235 起先把热点开好，等网卡 IPv4 就绪（最多 15 秒）后再发 BLE 广播，手机提示确认时点「连接」即可直接加入；等不到 IPv4 也会继续广播，认证后再按原逻辑重开热点。v40236 起旧系统开热点前会先自动关闭车机 WiFi（连不上热点时不再需要手动关），连接结束后自动恢复。失败可回到手动扫码。

## 实车验证范围

**v40229～v40234 已在 Android 4.2.2 + Mate 70 Pro+ 实车验证通过**：有线免 VPN、CM591 手动无线投屏、开机发现、冷启动、v40232 的开机广播延迟、v40233 的应用名/版本名，以及 v40234 的「CM591 发现广播后同步预热热点」（实测连接明显更顺畅）。**v40235 的「先开热点、等 IPv4 就绪再发广播」和 v40236 的「旧系统开热点前自动关车机 WiFi」尚未实车验证**。详细步骤和日志阶段见 [USB 蓝牙无线与开机发现](docs/ANDROID4-USB-BLUETOOTH.md)。

已知限制：

- 用过车机自带 HiCar 或同类应用的手机，第一次连 OpenHC 可能失败：在手机 HiCar 里删掉旧的车机记录，再扫码连接。
- 在安卓 8.0 以下使用普通个人热点可能改变车机保存的热点配置，也可能让手机走车机的数据网络。
- 无线连接期间车机开着热点，车机自己的 WiFi 会断开；结束后安卓 10 起的车机可能要手动打开 WiFi（或打开「无线结束后恢复车机 WiFi」）。
- v40235 起 CM591 开机发现会先开本地热点、等网卡 IPv4 就绪后再放 BLE 广播（最多等 15 秒）；等不到或热点开不了时仍会继续广播，认证后再重试开热点。v40236 起旧系统开热点前会先自动关掉车机 WiFi（最多等 2.5 秒），连接结束后自动恢复；所以等待期间车机 WiFi 会比以前更早断开。该版尚未实车验证。
- CM591 开机发现后，手机仍可能要求确认，不能用「免码连接」判断是否会弹确认。
- 车机热点在 2.4 GHz，和蓝牙在同一个频段：靠手机蓝牙自动连上后的一段时间里（蓝牙正忙），以及手机在后台频繁定位时，画面可能比较卡；连上以后关掉手机蓝牙能缓解（车机的蓝牙电话会跟着断）。无线时声音偶尔有很短的停顿。
- 通话和车机麦克风还没有验证。
- 安卓 10 起：OpenHC 在后台时，手机蓝牙连上车机要它自己弹出来、以及开机自动打开，都要先在设置 → 启动里打开悬浮窗权限；自己打开 OpenHC 再连则用不着。更新安装不会把它关掉。
- 开机自启和默认 USB 授权受车机系统限制。如果系统没有保存或应用默认授权，请先手动打开应用检查授权和连接日志。

## 报告问题

反馈此适配分支的问题时请注明分支名、APK 版本和连接方式。分享日志前请去除可识别设备的信息；不要上传连接身份、签名材料或认证数据。

请在 [Issues](https://github.com/GGBondLab/OpenHC/issues) 里写明：车机型号和安卓版本、手机型号和系统版本、有线还是无线、操作步骤、
期望和实际结果、出问题的时间。无需 ADB，可在「设置 → 诊断 → 查看连接日志」查看关键步骤和 USB 结束原因。
能接 ADB 的话，也可以附上 `adb logcat -v time | grep OpenHC-` 的输出。
安全问题和连接参数的说明见 [安全说明](SECURITY.md)。

## 构建

需要 JDK 17、Gradle 8.13、Android SDK 36 和 Android NDK r23c（`sdkmanager 'ndk;23.2.8568313'`）；发布签名还需要本机保留的 OHiCar 发布密钥库和口令。
JNI 用于应用内 lwIP 和 API 16～20 的 USB 网卡备用设置切换。安装包包含 `armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64` 原生库，
不支持仅提供旧 `armeabi` 或 MIPS ABI 的设备。

```sh
./gradlew check assembleDebug
```

调试安装包在 `app/build/outputs/apk/debug/`。代码结构见 [架构说明](docs/ARCHITECTURE.md)。

在 Windows PowerShell 中构建本机 OHiCar 发布包（应用 ID `io.github.gcbond.ohicar`）：

```powershell
.\gradlew.bat :app:packageRelease -Popenhc.api17Profile=ohicar
```

发布构建输出在 `app/build/outputs/apk/release/`。没有配置 `OPENHC_SIGNING` 时输出未签名包，需要用本机发布密钥再签名；Android 4.x 安装要求 APK 带 v1 签名，覆盖已有 OHiCar 必须沿用原签名。

需要与已装 OHiCar 并行安装的 `songdm17` 变体用 `-Popenhc.api17Profile=songdm17` 构建：包名 `io.github.gcbond.openhc.songdm17`，应用名 `OpenHC`，不能覆盖升级 OHiCar。连接身份及签名材料只在本机配置，含正式身份的安装包不随源码发布。完整的发布构建、签名、校验和共存安装步骤见 [本地构建与签名](docs/LOCAL-BUILD-AND-SIGNING.md)。

要连得上手机，还需要一份连接参数文件 `openhc-identity.json`（不随源码发布，格式见 [示例](docs/identity.example.json)）：
把它单独放进一个目录，在 `local.properties` 里写 `openhc.identity.dir=<目录>`（或设环境变量 `OPENHC_IDENTITY_DIR`），构建时会打进安装包。

## 参与

欢迎提 Issue 和 Pull Request。

## 借鉴与来源

本分支的投屏、蓝牙、网络和构建大量借鉴或移植了下面这些项目；完整组件、版本和许可证原文见 [第三方声明](docs/THIRD_PARTY_NOTICES.md)。

| 项目 | 用途 / 借鉴内容 | 许可 |
|---|---|---|
| [OpenHC](https://github.com/GGBondLab/OpenHC) | 基础工程与 HiCar 协议、音频、投屏实现；本分支在其上做安卓 4.x / API 17 适配 | GPL-3.0 |
| [DiPlay-API17](https://github.com/hange3514/DiPlay-API17) | USB 蓝牙 HCI / L2CAP / RFCOMM / SDP 栈的移植来源；**有线免 VPN** 的「应用内 lwIP 直接处理 USB 网卡、不建系统 VPN」思路也来自它（它走 CarPlay IPv6，本分支改按 HiCar IPv4 适配） | GPL-3.0 |
| [DiPlay-Legacy-Nissan](https://github.com/mp1314/DiPlay-Legacy-Nissan) | DiPlay-API17 的 USB 蓝牙栈原始来源 | GPL-3.0 |
| [DiPlay](https://github.com/shihabal3amri/DiPlay) | 安卓车机开源 CarPlay 接收端，本分支的很多思路参考它 | GPL-3.0 |
| [lwIP](https://savannah.nongnu.org/projects/lwip/) | **有线免 VPN** 的应用内 IPv4 / TCP / UDP；采用 `STABLE-2_2_1_RELEASE`，源码在 `platform/src/main/jni/thirdparty/lwip`（附 `COPYING` 与 `OPENHC-SOURCE.md`） | BSD-3-Clause |
| [OpenHarmony security_device_auth](https://gitee.com/openharmony/security_device_auth) | 配对认证（HiChain），已改写为 Kotlin；文件头保留原版权与许可声明 | Apache-2.0 |
| [ZXing](https://github.com/zxing/zxing) | 无线连接页的配对二维码（`com.google.zxing:core` 3.4.1） | Apache-2.0 |
| [Bouncy Castle](https://www.bouncycastle.org/) | X25519 / Ed25519（只用轻量级 API） | Bouncy Castle 许可（MIT 风格） |

移植或改写代码的文件头都保留了原版权与许可声明并注明改动；新增依赖时请同步更新 [第三方声明](docs/THIRD_PARTY_NOTICES.md)。

## 声明

HiCar 是华为技术有限公司的商标。本项目与华为及任何车企无关，未获得它们的授权或认可；按现状提供，使用风险自负。

## 许可证

[GPL-3.0-only](LICENSE)
