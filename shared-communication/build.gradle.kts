import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    `maven-publish`
}

// JitPack 發布：版號字母遞增（0.0.A 起步），正式版號由專案主人自己改。
// JitPack 以 git tag 為版本，座標 com.github.cybernhl.connectcmpbot_rust:shared-communication:<tag>。
group = "com.github.cybernhl.connectcmpbot_rust"
version = "0.0.L"

kotlin {
    jvmToolchain(17)
    jvm()

    androidLibrary {
        namespace = "idv.neo.communication"
        compileSdk = 36
        minSdk = 24

        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }

    // TODO(階段2): iOS target。russh 在 iOS 預定 Kotlin/Native cinterop 接
    // Rust staticlib 的 C ABI，屆時再開 iosArm64() / iosSimulatorArm64()。
    // listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
    //     iosTarget.binaries.framework {
    //         baseName = "shared-communication"
    //         isStatic = true
    //     }
    // }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }

        // JVM 與 Android 共用的 JNI 層（RusshTransport）。iOS 之後走 cinterop，
        // 不進這個 source set。
        val jvmAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmAndroidMain)
        androidMain.get().dependsOn(jvmAndroidMain)

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// ---------------------------------------------------------------------------
// russh-ffi native 建置（Rust cdylib 經 JNI）
//
// - JVM：linux-x86_64 .so 進 jar 資源 /native/linux-x86_64/，RusshNative
//   載入時解出到暫存檔。macOS/Windows 尚未建，載入時明確報不支援平台。
// - Android：arm64-v8a + x86_64 .so 進 AAR jniLibs，System.loadLibrary 載入。
// - 停用：-PrusshNative=false（只編 Kotlin 介面；RusshTransport 載入會失敗
//   並明確報錯，不假裝可用）。
// 需要 cargo（rustup）與 Android NDK（ANDROID_NDK_HOME 或 SDK 內 ndk/）。
// ---------------------------------------------------------------------------

val russhNativeEnabled: Boolean =
    providers.gradleProperty("russhNative").map { it.toBoolean() }.getOrElse(true)
val russhFfiDir = rootProject.layout.projectDirectory.dir("russh-ffi")
val russhTargetDir = layout.buildDirectory.dir("russh-ffi-target")
val generatedJvmNative = layout.buildDirectory.dir("generated/russhNative/jvmResources")
// AGP KMP library 慣例：src/androidMain/jniLibs 會進 AAR；cargo 產物寫這裡（gitignore）。
val generatedAndroidJniLibs = layout.projectDirectory.dir("src/androidMain/jniLibs")

val buildRusshNativeJvm by tasks.registering {
    notCompatibleWithConfigurationCache("cargo native build captures script paths")
    onlyIf { russhNativeEnabled }
    inputs.dir(russhFfiDir.dir("src"))
    inputs.file(russhFfiDir.file("Cargo.toml"))
    outputs.dir(generatedJvmNative)

    doLast {
        val targetDir = russhTargetDir.get().asFile.absolutePath
        val manifestPath = russhFfiDir.file("Cargo.toml").asFile.absolutePath

        val targets = listOf(
            Triple("x86_64-pc-windows-msvc", "russh_ffi.dll", "windows-x86_64"),
            Triple("x86_64-unknown-linux-gnu", "librussh_ffi.so", "linux-x86_64"),
            Triple("aarch64-unknown-linux-gnu", "librussh_ffi.so", "linux-aarch64"),
            Triple("x86_64-apple-darwin", "librussh_ffi.dylib", "macos-x86_64"),
            Triple("aarch64-apple-darwin", "librussh_ffi.dylib", "macos-aarch64")
        )

        for ((target, libFile, subDir) in targets) {
            try {
                ProcessBuilder("rustup", "target", "add", target)
                    .inheritIO()
                    .start()
                    .waitFor()

                val pb = ProcessBuilder("cargo", "build", "--release", "--target", target, "--manifest-path", manifestPath)
                pb.environment()["CARGO_TARGET_DIR"] = targetDir
                pb.inheritIO()
                val exitCode = pb.start().waitFor()

                if (exitCode == 0) {
                    val src = File(targetDir, "$target/release/$libFile")
                    val dst = generatedJvmNative.get().file("native/$subDir/$libFile").asFile
                    if (src.exists()) {
                        dst.parentFile.mkdirs()
                        src.copyTo(dst, overwrite = true)
                        println("Successfully built and packaged $libFile for $subDir")
                    }
                }
            } catch (e: Exception) {
                println("Could not build for target $target: ${e.message}")
            }
        }

        // Host fallback build
        try {
            val pb = ProcessBuilder("cargo", "build", "--release", "--manifest-path", manifestPath)
            pb.environment()["CARGO_TARGET_DIR"] = targetDir
            pb.inheritIO()
            if (pb.start().waitFor() == 0) {
                val osName = System.getProperty("os.name").lowercase()
                val osArch = System.getProperty("os.arch").lowercase()
                val arch = if (osArch == "aarch64" || osArch == "arm64") "aarch64" else "x86_64"
                val (libFileName, osFolder) = when {
                    osName.contains("windows") -> Pair("russh_ffi.dll", "windows-$arch")
                    osName.contains("mac") -> Pair("librussh_ffi.dylib", "macos-$arch")
                    else -> Pair("librussh_ffi.so", "linux-$arch")
                }
                val src = File(targetDir, "release/$libFileName")
                val dst = generatedJvmNative.get().file("native/$osFolder/$libFileName").asFile
                if (src.exists()) {
                    dst.parentFile.mkdirs()
                    src.copyTo(dst, overwrite = true)
                }
            }
        } catch (e: Exception) {
            println("Host cargo build failed: ${e.message}")
        }
    }
}

val buildRusshNativeAndroid by tasks.registering(Exec::class) {
    notCompatibleWithConfigurationCache("cargo native build captures script paths")
    onlyIf { russhNativeEnabled }
    inputs.dir(russhFfiDir.dir("src"))
    inputs.file(russhFfiDir.file("Cargo.toml"))
    outputs.dir(generatedAndroidJniLibs)
    environment("CARGO_TARGET_DIR", russhTargetDir.get().asFile.absolutePath)
    // 以 NDK clang 為 linker/CC 逐 target cross compile。
    commandLine(
        "bash", "-euo", "pipefail", "-c", """
        NDK="${'$'}{ANDROID_NDK_HOME:-${'$'}{ANDROID_NDK_ROOT:-}}"
        if [ -z "${'$'}NDK" ]; then
          SDK="${'$'}{ANDROID_HOME:-${'$'}{ANDROID_SDK_ROOT:-}}"
          NDK=$(ls -d "${'$'}SDK"/ndk/* 2>/dev/null | sort -V | tail -1 || true)
        fi
        if [ -z "${'$'}NDK" ] || [ ! -d "${'$'}NDK" ]; then
          echo "Android NDK not found (set ANDROID_NDK_HOME)" >&2; exit 1
        fi
        HOST_TAG=""
        case "${'$'}(uname -s)" in
          Linux*)     HOST_TAG="linux-x86_64";;
          Darwin*)    HOST_TAG="darwin-x86_64";;
          CYGWIN*|MINGW*|MSYS*) HOST_TAG="windows-x86_64";;
          *)          HOST_TAG="linux-x86_64";;
        esac
        if [ ! -d "${'$'}NDK/toolchains/llvm/prebuilt/${'$'}HOST_TAG" ]; then
          HOST_TAG=$(ls -1 "${'$'}NDK/toolchains/llvm/prebuilt" | head -1)
        fi
        TOOLCHAIN="${'$'}NDK/toolchains/llvm/prebuilt/${'$'}HOST_TAG/bin"
        EXE_EXT=""
        case "${'$'}(uname -s)" in
          CYGWIN*|MINGW*|MSYS*) EXE_EXT=".cmd";;
        esac
        for pair in "aarch64-linux-android arm64-v8a aarch64" "x86_64-linux-android x86_64 x86_64"; do
          set -- ${'$'}pair
          TARGET=${'$'}1; ABI=${'$'}2; CLANG_PREFIX=${'$'}3
          rustup target add "${'$'}TARGET"
          LINKER="${'$'}TOOLCHAIN/${'$'}{CLANG_PREFIX}-linux-android24-clang${'$'}EXE_EXT"
          env "CARGO_TARGET_$(echo "${'$'}TARGET" | tr 'a-z-' 'A-Z_')_LINKER=${'$'}LINKER" \
              "CC_${'$'}TARGET=${'$'}LINKER" \
              "AR_${'$'}TARGET=${'$'}TOOLCHAIN/llvm-ar${'$'}EXE_EXT" \
              "RANLIB_${'$'}TARGET=${'$'}TOOLCHAIN/llvm-ranlib${'$'}EXE_EXT" \
              "TARGET_CC=${'$'}LINKER" "TARGET_AR=${'$'}TOOLCHAIN/llvm-ar${'$'}EXE_EXT" \
              cargo build --release --target "${'$'}TARGET" \
                --manifest-path "${russhFfiDir.file("Cargo.toml").asFile.absolutePath}"
          mkdir -p "${generatedAndroidJniLibs.asFile.absolutePath}/${'$'}ABI"
          cp "${russhTargetDir.get().asFile.absolutePath}/${'$'}TARGET/release/librussh_ffi.so" \
             "${generatedAndroidJniLibs.asFile.absolutePath}/${'$'}ABI/librussh_ffi.so"
        done
        """.trimIndent()
    )
}

kotlin {
    sourceSets {
        jvmMain.get().resources.srcDir(generatedJvmNative)
    }
}

tasks.configureEach {
    if (name.contains("ProcessResources") || name == "jvmJar") {
        dependsOn(buildRusshNativeJvm)
    }
}

tasks.configureEach {
    if (name.contains("JniLib", ignoreCase = true) || name.startsWith("merge") && name.contains("Native")) {
        dependsOn(buildRusshNativeAndroid)
    }
}

// 測試輸出全開：smoke 真連線證據與失敗訊息直接進 CI log。
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
