// 安卓适配层：把协议核心需要的「字节进出」接到安卓的 USB、网络、编解码、蓝牙、WiFi 上。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.gcbond.openhc.platform"
    compileSdk = libs.versions.compileSdk.get().toInt()
    // r23c 仍能为 Android 4.1（API 16）构建 32 位库；新 NDK 已去掉 Jelly Bean 支持。
    ndkVersion = "23.2.8568313"

    externalNativeBuild {
        ndkBuild { path = file("src/main/jni/Android.mk") }
    }

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(project(":core:common"))
    // lwIP 有线后端复用会话执行器的 I/O 接口，不为 Android 重写协议层。
    api(project(":core:session"))
    // media 包的对外接口直接用协议层的类型（解码器实现 AccessUnitSink，触控换算产出 HiSightInput），
    // 所以用 api 暴露给依赖方。
    api(project(":core:hisight"))
    // bluetooth 包的 GATT 服务端按 nearby 的布局挂服务、按它的规则回应请求（只在内部用，不出现在对外接口上）。
    implementation(project(":core:nearby"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
