import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    kotlin("plugin.serialization")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

    // sherpa-onnx 未发布到可访问的 Maven 仓库（Maven Central 在本网络不可达），
    // 故将官方 release 的 jar 随仓库分发。原生库按当前构建平台二选一。
    implementation(files("libs/sherpa-onnx-jvm-2.0.3.jar"))
    val osName = System.getProperty("os.name").lowercase()
    val nativeJar = if (osName.contains("win")) {
        "sherpa-onnx-native-lib-win-x64-2.0.3.jar"
    } else {
        "sherpa-onnx-native-lib-linux-x64-2.0.3.jar"
    }
    runtimeOnly(files("libs/$nativeJar"))
}

compose.desktop {
    application {
        mainClass = "com.luminclass.desktop.MainKt"

        nativeDistributions {
            // 交付物必须是 .exe 安装包（jpackage 的 exe 类型，Windows 上由 WiX 生成）
            targetFormats(TargetFormat.Exe)
            packageName = "LuminClass"
            packageVersion = "0.2.1"
            description = "LuminClass Desktop"
            vendor = "LuminClass"
            copyright = "© 2026 LuminClass"

            windows {
                menuGroup = "LuminClass"
                shortcut = true
                menu = true
                perUserInstall = true
                dirChooser = true
                upgradeUuid = "f323be15-b947-4e74-8103-8a085e513509"
            }
        }
    }
}
