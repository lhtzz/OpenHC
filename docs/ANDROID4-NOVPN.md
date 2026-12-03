# API 17 有线免 VPN

从 v40212 起，首次安装和未保存连接方式的旧版升级都默认用 lwIP。v40211 中保存过的开关选择会继续生效。设置入口是「设置 → 连接方式 → 有线免 VPN」，修改在下次有线连接时生效。

lwIP 在应用内处理有线 IPv4、TCP 和 UDP。系统仍负责授予 USB 设备权限。关闭「有线免 VPN」可改用系统 VPN。切换后停止当前连接，再拔插数据线。系统要求确认 VPN 时按车机提示操作。

## 实现

- lwIP 采用 [上游 lwIP](https://savannah.nongnu.org/projects/lwip/) 的 `STABLE-2_2_1_RELEASE`（`77dcd25a72509eb83f72b033d219b1d40cd8eb95`），通过 `NO_SYS=1` 的 raw API 处理本地 USB 网段内的 IPv4；源码与许可证见 `platform/src/main/jni/thirdparty/lwip/`（BSD-3-Clause）。
- `LwipIpv4Tunnel` 提供 `NcmDataPath` 的数据包接口和 `SocketRunner` 的套接字接口。两个有线方式共用 USB NCM、ARP 和 HiCar 会话。无线、系统 VPN 和桌面工具使用 `java.net` 后端。
- 先启动应用内 IPv4 接口和控制监听，再发送 `carInfo`。会话结束后释放套接字和 IPv4 接口。旧车机的 32 位原生库按 4 KiB ELF 布局构建。

## 构建和验证

本机 OHiCar 发布包使用 `./gradlew :app:assembleRelease -Popenhc.api17Profile=ohicar`。通过 `OPENHC_IDENTITY_DIR` 提供连接身份，通过 `OPENHC_SIGNING` 配置本机签名。覆盖已安装的 OHiCar 需要原签名。发布包需包含 Android 4.x 使用的 v1 签名。

`python3 tools/test_lwip_ipv4.py` 使用合成报文验证 TCP 监听、拨号和双向数据、UDP、队列边界以及接口重开。v40211 的 lwIP 有线方式已获 Android 4.2.2 车机实测通过。v40212 调整默认值，实车升级后可直接复测冷启动插线和拔插回连。
