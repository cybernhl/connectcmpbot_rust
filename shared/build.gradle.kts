import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    `maven-publish`
}

// JitPack 發布：版號字母遞增（0.0.A 起步），正式版號由專案主人自己改。
// JitPack 以 git tag 為版本，座標 com.github.cybernhl.connectcmpbot_rust:shared:<tag>。
group = "com.github.cybernhl.connectcmpbot_rust"
version = "0.0.U"

kotlin {
    jvmToolchain(17)
    jvm()
    
    androidLibrary {
       namespace = "org.connectbot"
       // API 37 起 platform 帶 minor 版號（android-37.1）；termlib 0.4.0 AAR
       // 要求 minCompileSdk 37.1，須明示 minorApiLevel，否則 AGP 以 hash
       // android-37 查找、JitPack SDK 只有 android-37.0 目錄而失敗。
       compileSdk {
           version = release(37) {
               minorApiLevel = 1
           }
       }
       minSdk = 24
    
       compilerOptions {
           jvmTarget = JvmTarget.JVM_17
       }
       androidResources {
           enable = true
       }
       withHostTest {
           isIncludeAndroidResources = true
       }
       // Android emulator instrumented test（CI KVM job，termlib 基本檢查）。
       withDeviceTest {
           instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
       }
    }

//    val xcfName = "shared"
//    listOf(
//        iosArm64(),
//        iosSimulatorArm64()
//    ).forEach { iosTarget ->
//        iosTarget.binaries.framework {
//            baseName = xcfName
//            isStatic = true
//        }
//    }
    
    sourceSets {
        commonMain.dependencies {

            implementation(libs.kotlin.stdlib)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
            // 通訊層在 shared-communication（介面 + FakeTransport）。
            // termlib：common 抽象在 org.connectbot.terminal.ui，Android
            // actual 接真 termlib，JVM/Desktop actual 為 libvterm JNI
            // （0.0.S，native 建置見檔尾 buildCbTermNativeJvm）。
            implementation(project(":shared-communication"))

            //UI
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.material)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(compose.components.uiToolingPreview)

            implementation(libs.jetbrains.androidx.lifecycle.viewmodel)
            implementation(libs.jetbrains.androidx.lifecycle.viewmodel.compose)
            implementation(libs.jetbrains.androidx.lifecycle.runtime.compose)
            implementation(libs.jetbrains.androidx.navigation.compose)

            // Room
            implementation(libs.androidx.room.runtime)
            implementation(libs.sqlite.bundled)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }

        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.test.runner)
            implementation(libs.junit)
        }

        androidMain.dependencies {
            // 真 termlib（Apache-2.0，libvterm native），版本與已同步
            // connectbot fork 相同；只有 Android artifact，故只掛 androidMain。
            implementation(libs.termlib)
            implementation(libs.androidx.room.sqlite.wrapper)
//            implementation(libs.compose.uiToolingPreview)
        }
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    // Room KMP: compiler 須 per-target 掛載，單一 ksp(...) 在 KMP 下不生效。
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspJvm", libs.androidx.room.compiler)
}

ksp {
    arg("room.generateKotlin", "true")
}

compose.resources {
    publicResClass = true
    packageOfResClass = "org.connectbot"
    generateResClass = always
}

// Room KSP 只掛 per-target：commonMainMetadata 產物含 actual Impl，
// 掛進 commonMain 會與 per-target 產物 Redeclaration（Kotlin 2.4 實測）。

// 測試輸出全開：Desktop termlib JVM 測試證據（DESKTOP-TERMLIB-TEST-OK）
// 與失敗訊息直接進 CI log，CI 以 marker grep 確認測試真的有執行。
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// ---------------------------------------------------------------------------
// Desktop libvterm JNI native 建置（cb_term，0.0.S 路線調整）
//
// 原始碼在 src/jvmMain/cpp（Terminal.cpp JNI wrapper + vendored libvterm，
// 見該目錄 README）。五 target 進 JVM jar 資源 /native/<os>-<arch>/，
// TerminalNative loader 依 OS/arch 解出載入（比照 russh-ffi）。
// - linux/macos：zig cc/c++ cross（-PcbTermNativeCross=zigbuild 時全部
//   cross；本機非 cross 模式 host target 用 host cc/c++）。
// - windows-x86_64：mingw-w64 / llvm-mingw g++（JNIEXPORT dllexport
//   保證 export，比照 russh-ffi 的 mingw 分工；JitPack 無 sudo，
//   llvm-mingw tarball 在 PATH）。
// - -PcbTermNativeRequired=a,b 指定必須成功的子目錄，缺任一 build 失敗
//   （不靜默吞掉）；未指定只要求 host 平台。
// - -PcbTermNativePrebuiltDir=<dir>：複製 <dir>/native/** 進 jar 資源、
//   不編譯（CI 用 Linux cross 產物在 Windows/macOS runner 驗證載入）。
// - -PcbTermNative=false：停用（只編 Kotlin；Desktop 終端機載入會
//   明確報錯，不假裝可用）。
// JNI header：複製 JDK jni.h 到 build 目錄與目標平台 jni-md/<os>/jni_md.h
// 並排，cross 時 JNIEXPORT/JNICALL 定義才正確（見 cpp/jni-md）。
// ---------------------------------------------------------------------------

val cbTermNativeEnabled: Boolean =
    providers.gradleProperty("cbTermNative").map { it.toBoolean() }.getOrElse(true)
val cbTermCppDir = layout.projectDirectory.dir("src/jvmMain/cpp")
val generatedCbTermNative = layout.buildDirectory.dir("generated/cbTermNative/jvmResources")
val cbTermNativeCross: String? = providers.gradleProperty("cbTermNativeCross").orNull
val cbTermNativePrebuiltDir: String? = providers.gradleProperty("cbTermNativePrebuiltDir").orNull

// (jar 子目錄, lib 檔名, zig target, jni-md 平台目錄)
val cbTermJvmTargets = listOf(
    listOf("windows-x86_64", "jni_cb_term.dll", "x86_64-windows-gnu", "win32"),
    listOf("linux-x86_64", "libjni_cb_term.so", "x86_64-linux-gnu", "linux"),
    listOf("linux-aarch64", "libjni_cb_term.so", "aarch64-linux-gnu", "linux"),
    listOf("macos-x86_64", "libjni_cb_term.dylib", "x86_64-macos-none", "darwin"),
    listOf("macos-aarch64", "libjni_cb_term.dylib", "aarch64-macos-none", "darwin")
)
val cbTermHostSubDir: String = run {
    val osName = System.getProperty("os.name").lowercase()
    val osArch = System.getProperty("os.arch").lowercase()
    val arch = if (osArch == "aarch64" || osArch == "arm64") "aarch64" else "x86_64"
    when {
        osName.contains("windows") -> "windows-$arch"
        osName.contains("mac") -> "macos-$arch"
        else -> "linux-$arch"
    }
}
val cbTermNativeRequired: Set<String> =
    providers.gradleProperty("cbTermNativeRequired").orNull
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        ?: setOf(cbTermHostSubDir)

val buildCbTermNativeJvm by tasks.registering {
    notCompatibleWithConfigurationCache("cb_term native build captures script paths")
    onlyIf { cbTermNativeEnabled }
    inputs.dir(cbTermCppDir)
    if (cbTermNativePrebuiltDir != null) inputs.dir(cbTermNativePrebuiltDir)
    outputs.dir(generatedCbTermNative)

    doLast {
        val outNative = generatedCbTermNative.get().dir("native").asFile
        outNative.deleteRecursively()

        if (cbTermNativePrebuiltDir != null) {
            val prebuiltRoot = File(cbTermNativePrebuiltDir)
            val srcNative = File(prebuiltRoot, "native").takeIf { it.isDirectory } ?: prebuiltRoot
            check(srcNative.isDirectory) { "cbTermNativePrebuiltDir 不存在: $prebuiltRoot" }
            srcNative.copyRecursively(outNative, overwrite = true)
            val missing = cbTermNativeRequired.filter { sub ->
                outNative.resolve(sub).listFiles().isNullOrEmpty()
            }
            check(missing.isEmpty()) { "prebuilt cb_term native 缺 required 平台: $missing (dir=$srcNative)" }
            println("cb_term native: copied prebuilt ${outNative.walkTopDown().filter { it.isFile }.map { it.relativeTo(outNative).path }.toList()}")
            return@doLast
        }

        val cppDir = cbTermCppDir.asFile
        val javaHome = File(System.getProperty("java.home"))
        val jniH = File(javaHome, "include/jni.h")
        check(jniH.isFile) { "JDK jni.h 不存在: $jniH" }
        val workRoot = layout.buildDirectory.dir("cbTermNative").get().asFile
        val cSources = listOf(
            "encoding", "keyboard", "mouse", "parser", "pen",
            "screen", "state", "unicode", "vterm"
        ).map { File(cppDir, "libvterm/src/$it.c") }
        val cxxSources = listOf("Terminal.cpp", "mutf8.cpp").map { File(cppDir, it) }
        val failures = mutableListOf<String>()

        fun runCmd(cmd: List<String>, label: String): Boolean {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                output.lines().takeLast(25).forEach {
                    println("::error::cb_term native $label: " + it.take(300))
                }
            }
            return exitCode == 0
        }

        for ((subDir, libFile, zigTarget, jniMdOs) in cbTermJvmTargets) {
            val required = subDir in cbTermNativeRequired
            if (!required && cbTermNativeCross != "zigbuild") continue

            // compiler 分工：windows 一律 mingw；cross 模式其餘 zig；
            // 非 cross 的 host target 用 host compiler（本機開發）。
            val isWindows = subDir.startsWith("windows")
            val useZig = !isWindows && (cbTermNativeCross == "zigbuild" || subDir != cbTermHostSubDir)
            val cc: List<String>
            val cxx: List<String>
            when {
                isWindows -> {
                    cc = listOf("x86_64-w64-mingw32-gcc")
                    cxx = listOf("x86_64-w64-mingw32-g++")
                }
                useZig -> {
                    cc = listOf("zig", "cc", "-target", zigTarget)
                    cxx = listOf("zig", "c++", "-target", zigTarget)
                }
                else -> {
                    cc = listOf(System.getenv("CC") ?: "cc")
                    cxx = listOf(System.getenv("CXX") ?: "c++")
                }
            }

            try {
                val workDir = File(workRoot, subDir)
                workDir.deleteRecursively()
                workDir.mkdirs()
                // jni.h + 目標平台 jni_md.h 並排（quoted include 同目錄優先）
                val jniDir = File(workDir, "jni")
                jniDir.mkdirs()
                jniH.copyTo(File(jniDir, "jni.h"), overwrite = true)
                File(cppDir, "jni-md/$jniMdOs/jni_md.h")
                    .copyTo(File(jniDir, "jni_md.h"), overwrite = true)

                val includeArgs = listOf(
                    "-I${jniDir.absolutePath}",
                    "-I${File(cppDir, "libvterm/include").absolutePath}"
                )
                val objects = mutableListOf<File>()
                var ok = true
                for (src in cSources) {
                    val obj = File(workDir, src.nameWithoutExtension + ".o")
                    if (!runCmd(
                            cc + listOf("-O2", "-fPIC") + includeArgs +
                                listOf("-c", src.absolutePath, "-o", obj.absolutePath),
                            "$subDir ${src.name}"
                        )
                    ) { ok = false; break }
                    objects += obj
                }
                if (ok) {
                    for (src in cxxSources) {
                        val obj = File(workDir, src.nameWithoutExtension + ".o")
                        if (!runCmd(
                                cxx + listOf("-O2", "-fPIC", "-std=c++17") + includeArgs +
                                    listOf("-c", src.absolutePath, "-o", obj.absolutePath),
                                "$subDir ${src.name}"
                            )
                        ) { ok = false; break }
                        objects += obj
                    }
                }
                val dst = File(outNative, "$subDir/$libFile")
                if (ok) {
                    dst.parentFile.mkdirs()
                    val linkArgs = mutableListOf("-shared")
                    if (isWindows) {
                        // 靜態連 C++ runtime，避免 dll 帶 libc++/libstdc++ 相依
                        linkArgs += listOf("-static-libgcc", "-static-libstdc++")
                    }
                    ok = runCmd(
                        cxx + linkArgs + objects.map { it.absolutePath } +
                            listOf("-o", dst.absolutePath),
                        "$subDir link"
                    )
                }
                if (ok && dst.isFile) {
                    println("cb_term native: built $libFile for $subDir")
                } else {
                    failures += subDir
                    println("cb_term native: FAILED $subDir")
                }
            } catch (e: Exception) {
                failures += "$subDir (${e.message})"
                println("cb_term native: FAILED $subDir: ${e.message}")
            }
        }

        val missingRequired = cbTermNativeRequired.filter { sub ->
            outNative.resolve(sub).listFiles().isNullOrEmpty()
        }
        check(missingRequired.isEmpty()) {
            "cb_term native required 平台建置失敗: $missingRequired; failures=$failures"
        }
    }
}

kotlin {
    sourceSets {
        jvmMain.get().resources.srcDir(generatedCbTermNative)
    }
}

tasks.configureEach {
    if (name.contains("ProcessResources") || name == "jvmJar") {
        dependsOn(buildCbTermNativeJvm)
    }
}
