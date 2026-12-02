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
            packageVersion = "0.2.13"
            description = "LuminClass Desktop"
            vendor = "LuminClass"
            copyright = "© 2026 LuminClass"

            /*
             * jdeps 推出来的模块集合不一定够：Compose 的窗口走 AWT/Swing，
             * 少一个 java.desktop 就是启动即 NoClassDefFoundError——而 javaw
             * 没有控制台，表现正好是「双击没反应，界面也不出现」。
             * 所以这里显式补齐，宁可 runtime 大几 MB。
             */
            modules(
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                // HttpClient（HubClient / AgnesClient）就在这个模块里。
                // 漏了它的表现和这次一模一样：jdeps 按静态引用推不出来，
                // 一构造 HttpClient 就 NoClassDefFoundError，
                // 而 Compose 会把组合异常吞掉、进程还以 0 退出。
                "java.net.http",
                "java.sql",
                "java.xml",
                "jdk.unsupported",
                "jdk.unsupported.desktop",
                "jdk.crypto.ec",
                "jdk.charsets",
                "java.instrument"
            )

            windows {
                menuGroup = "LuminClass"
                shortcut = true
                menu = true
                perUserInstall = true
                dirChooser = true
                upgradeUuid = "f323be15-b947-4e74-8103-8a085e513509"
                // 给 jpackage 壳也带上图标（真正发布的是自建启动器，见下面 doLast）
                iconFile.set(rootProject.layout.projectDirectory.file("launcher/luminclass.ico"))
            }
        }
    }
}

/*
 * 用自建启动器替换 jpackage 生成的壳。
 *
 * 原因见 launcher/launcher.c 顶部注释：jpackage 的本地启动器在中文路径下
 * 直接起不来（Failed to launch JVM，退出码 2），而 per-user 安装默认落在
 * %LOCALAPPDATA%，国内用户名基本是中文，等于默认打不开。
 *
 * 另外 jpackage 会从 runtime 里剥掉 java.exe / javaw.exe，所以还要从构建用的
 * JDK 补一份 javaw.exe，否则新启动器没东西可调用。
 */
val appImageRoot = layout.buildDirectory.dir("compose/binaries/main/app/LuminClass")

tasks.matching { it.name.startsWith("createDistributable") }.configureEach {
    doLast {
        val dir = appImageRoot.get().asFile
        if (!dir.isDirectory) {
            logger.warn("[launcher] 未找到 app-image 目录，跳过替换：${dir.absolutePath}")
            return@doLast
        }

        val custom = rootProject.layout.projectDirectory.file("launcher/LuminClass.exe").asFile
        if (custom.isFile) {
            custom.copyTo(File(dir, "LuminClass.exe"), overwrite = true)
            logger.lifecycle("[launcher] 已替换为自建启动器（${custom.length()} 字节）")
        } else {
            logger.warn("[launcher] 警告：launcher/LuminClass.exe 不存在，保留 jpackage 默认启动器；" +
                "它在中文路径下会报 Failed to launch JVM")
        }

        // javaw 是正常启动用的（无控制台）；java 留着排障用——只有它会把堆栈吐到 stderr，
        // 现场出问题时能在命令行里看到真实报错，而不是靠猜。
        val jhome = File(System.getProperty("java.home"), "bin")
        for (name in listOf("javaw.exe", "java.exe")) {
            val src = File(jhome, name)
            val target = File(dir, "runtime/bin/$name")
            if (src.isFile && target.parentFile.isDirectory) {
                src.copyTo(target, overwrite = true)
                logger.lifecycle("[launcher] 已补齐 runtime/bin/$name")
            } else {
                logger.warn("[launcher] 警告：无法补齐 $name（源 ${src.absolutePath}）")
            }
        }
    }
}
