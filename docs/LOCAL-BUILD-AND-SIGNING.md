# 本地发布构建与签名

本分支的正式安装包需要连接身份和 OHiCar 发布签名材料，这些文件不随源码分发。本文记录从当前源码重建、签名、校验同签名安装包的步骤，以及制作可与已装版本并存的测试包的方法。

> 签名密钥、口令、证书和连接身份只保留在本机（例如 `.private/` 或仓库外目录）；不要提交、上传或贴到 Issue。仓库的 `.gitignore` 已排除 `.private/`、`*.p12`、`*.jks`、`*.keystore`、`*.apk`、`openhc-identity.json` 等文件。

## 1. 准备

- JDK 17，设置 `JAVA_HOME`
- Gradle 8.13（仓库 wrapper 或本机安装）
- Android SDK：platform 36、build-tools 35.0.0
- Android NDK：`23.2.8568313`（`sdkmanager 'ndk;23.2.8568313'`）
- 连接身份目录：只放一个 `openhc-identity.json`（格式见 [示例](identity.example.json)）
- 发布签名材料（仅维护者本机）：密钥库、别名和口令；口令建议用 Windows DPAPI 等方式加密保存，并与密钥库分开备份

环境变量示例（PowerShell）：

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:GRADLE_USER_HOME = 'C:\path\to\gradle-user'
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:OPENHC_IDENTITY_DIR = 'C:\path\to\identity-dir'
$env:OPENHC_SIGNING = ''
```

没有外网时可加 `--offline` 并复用本机 Gradle 缓存。

## 2. 构建未签名发布包

```powershell
.\gradlew.bat --no-daemon --offline --console=plain --max-workers 4 `
  -Pkotlin.compiler.execution.strategy=in-process `
  -Popenhc.api17Profile=ohicar `
  -Pandroid.aapt2FromMavenOverride="$env:ANDROID_HOME\build-tools\35.0.0\aapt2.exe" `
  :app:packageRelease
```

未配置签名时，产物为 `app\build\outputs\apk\release\app-release-unsigned.apk`。每次发布应把 `app/build.gradle.kts` 里的 `api17VersionCode` 加 1，并更新 [更新记录](../CHANGELOG.md)。

## 3. 签名

Android 4.x 安装要求 APK 带 v1 签名；覆盖升级已装 OHiCar 必须使用原证书。

```powershell
$pass = ConvertTo-SecureString -String ([IO.File]::ReadAllText('D:\path\.private\ohicar-release.dpapi')).Trim()
$ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($pass)
try {
  $env:OHICAR_RELEASE_KEYPASS = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)
  & "$env:JAVA_HOME\bin\java.exe" -jar "$env:ANDROID_HOME\build-tools\35.0.0\lib\apksigner.jar" sign `
    --min-sdk-version 16 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false `
    --ks 'D:\path\.private\ohicar-release.p12' --ks-type PKCS12 --ks-key-alias ohicar-release `
    --ks-pass env:OHICAR_RELEASE_KEYPASS --key-pass env:OHICAR_RELEASE_KEYPASS `
    --out OHiCar-v40233.apk app\build\outputs\apk\release\app-release-unsigned.apk
} finally {
  Remove-Item Env:OHICAR_RELEASE_KEYPASS -ErrorAction SilentlyContinue
  [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr); $pass.Dispose()
}
```

`.dpapi` 是用当前 Windows 账户加密的口令文件，换机器或换用户后无法解密；务必另行备份口令和密钥库。

## 4. 校验

```powershell
$bt = "$env:ANDROID_HOME\build-tools\35.0.0"
$apk = '.\OHiCar-v40233.apk'
& "$env:JAVA_HOME\bin\java.exe" -jar "$bt\lib\apksigner.jar" verify --min-sdk-version 16 --max-sdk-version 17 --verbose --print-certs $apk
& "$bt\aapt.exe" dump badging $apk
& "$bt\zipalign.exe" -c 4 $apk
python -B tools\check_legacy_usb_layout.py $apk --require-lwip
```

应确认：

- 包名、versionCode/versionName、`sdkVersion:'16'`、`application-label` 符合预期，且没有 `application-debuggable`
- v1 验签通过；证书 SHA-256 与已知良好包一致（v40228/v40229 为 `2c753cdbbae00bbe9d4066689241bf4e87fbed752d042503fa5e3c25fe98f888`）
- `assets/openhc-identity.json` 与 `OPENHC_IDENTITY_DIR` 中的文件一致
- 原生库布局检查通过（4 KiB ELF）

重新构建的原生库字节可能因构建路径不同而与旧包不同，不要仅凭 `.so` 哈希判断失败；以证书、内嵌身份、ELF 布局检查和实车验证为准。

## 5. 与已安装版本共存

默认 `io.github.gcbond.ohicar` 与已装 OHiCar 同包名，只能覆盖升级。仓库内置了 `songdm17` profile：包名 `io.github.gcbond.openhc.songdm17`、应用名 `OpenHC`，用于并行安装：

```powershell
.\gradlew.bat :app:packageRelease -Popenhc.api17Profile=songdm17
```

构建产物建议按 `OpenHC-v<versionCode>.apk` 这类带版本号的文件名保存。其它包名可以临时修改 `app/build.gradle.kts` 的 `applicationId`、`versionName` 和 `app_name`，再用同一发布密钥签名。不同包名不能互相升级；FileProvider authority 由 applicationId 和 `context.packageName` 自动生成，改包名后请重新跑上面的校验。

## 6. 发布注意

- 不要提交 APK、连接身份、签名材料、口令、实车日志或抓包；提交前可运行 `python -B tools/check_public_tree.py` 复核公开树。
- 正式发布包必须包含连接身份，否则装到车机后无法完成认证；身份文件本身不随源码发布。
- 记录版本号、APK SHA-256、签名证书指纹、单元测试和实车验证结果，便于下一次覆盖升级核对。
