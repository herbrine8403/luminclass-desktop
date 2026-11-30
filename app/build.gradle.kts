import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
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
}

compose.desktop {
    application {
        mainClass = "com.luminclass.desktop.MainKt"

        nativeDistributions {
            // 交付物必须是 .exe 安装包（jpackage 的 exe 类型，Windows 上由 WiX 生成）
            targetFormats(TargetFormat.Exe)
            packageName = "LuminClass"
            packageVersion = "0.1.0"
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
