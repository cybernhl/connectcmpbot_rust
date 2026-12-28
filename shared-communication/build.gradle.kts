import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    `maven-publish`
}

// JitPack 發布：版號字母遞增（0.0.A 起步），正式版號由專案主人自己改。
// JitPack 以 git tag 為版本，座標 com.github.cybernhl.connectcmpbot_rust:shared-communication:<tag>。
group = "com.github.cybernhl.connectcmpbot_rust"
version = "0.A.E"

val isMacHost: Boolean =
    System.getProperty("os.name").lowercase().contains("mac")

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
        // Android emulator instrumented test（CI KVM job，connectedAndroidDeviceTest）。
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }

    // iOS target（0.0.V）：russh 經 Kotlin/Native cinterop 接 Rust
    // staticlib C ABI（cb_russh_*），cbssh 明確不支援（空 capabilities
    // + UnsupportedSshFeature）。Kotlin/Native iOS target 只能在 macOS
    // host 建置，Linux/JitPack 上不開 target（publish 產物不含 iOS
    // variant，見 docs/PLAN.md iOS 發布說明；macOS CI 驗證 iOS klib）。
    if (isMacHost) {
        listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
            iosTarget.compilations.getByName("main") {
                cinterops {
                    val cbRussh by creating {
                        defFile(
                            layout.buildDirectory.file(
                                "generated/cinterop/cb_russh/${iosTarget.name}.def"
                            )
                        )
                        packageName = "idv.neo.communication.russh.cinterop"
                    }
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }

        // JVM 與 Android 共用的 JNI 層（RusshTransport）與 cbssh 層
        // （CbsshTransport）。iOS 之後走 cinterop，不進這個 source set。
        val jvmAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmAndroidMain)
        androidMain.get().dependsOn(jvmAndroidMain)

        // iOS source set 明示建立：手動 jvmAndroidMain dependsOn 使
        // default hierarchy template 未自動套用，iosMain 不會自己
        // 出現（macOS CI run 107：expect 無 actual）。手動接線
        // iosMain -> commonMain、target main -> iosMain，test 同理。
        if (isMacHost) {
            val commonTestSourceSet = getByName("commonTest")
            val iosMain by creating {
                dependsOn(commonMain.get())
            }
            val iosTest by creating {
                dependsOn(commonTestSourceSet)
            }
            configureEach {
                if (name == "iosArm64Main" || name == "iosSimulatorArm64Main") {
                    dependsOn(iosMain)
                    // cinterop 型別只存在於 target compilation，
                    // iosMain intermediate metadata 編譯看不到
                    // （compileIosMainKotlinMetadata 失敗實證）；
                    // 用 cinterop 的檔案放 iosTargetMain，兩 target
                    // source set 共用同一目錄。
                    kotlin.srcDir("src/iosTargetMain/kotlin")
                }
                if (name == "iosArm64Test" || name == "iosSimulatorArm64Test") {
                    dependsOn(iosTest)
                }
            }
        }

        // cbssh：org.connectbot.sshlib:sshlib 是純 JVM jar（standard-jvm），
        // Android 與 Desktop 共用同一座標。掛在 jvmMain/androidMain 兩邊，
        // 確保發布 metadata 的兩個 variant 都帶 transitive 依賴。
        jvmMain.dependencies {
            implementation(libs.cbssh.sshlib)
        }
        androidMain.dependencies {
            implementation(libs.cbssh.sshlib)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.test.runner)
            implementation(libs.junit)
        }
    }
}

// ---------------------------------------------------------------------------
// russh-ffi native 建置（Rust cdylib 經 JNI）
//
// - JVM：三平台 native 進 jar 資源 /native/<os>-<arch>/（linux .so、
//   windows .dll、macos .dylib，x86_64+aarch64），RusshNative 依 OS/arch
//   解出載入。Linux/JitPack 以 cargo-zigbuild cross 產齊五個 target。
// - Android：arm64-v8a + x86_64 .so 進 AAR jniLibs，System.loadLibrary 載入。
// - 停用：-PrusshNative=false（只編 Kotlin 介面；RusshTransport 載入會失敗
//   並明確報錯，不假裝可用）。
// 需要 cargo（rustup）與 Android NDK（ANDROID_NDK_HOME 或 SDK 內 ndk/）。
// ---------------------------------------------------------------------------

val russhNativeEnabled: Boolean =
    providers.gradleProperty("russhNative").map { it.toBoolean() }.getOrElse(true)
// russh-ffi 已抽獨立 repo（cybernhl/russh-ffi，2026-12-28）：
// - CI 以 actions/checkout 釘版到 russh-ffi/（原路徑）
// - 本機可用 -PrusshFfiDir=<path> 指 checkout
// - 皆無時（JitPack）下載釘版 tag source tarball 到 build/ 解開
val russhFfiVersion: String =
    providers.gradleProperty("russhFfiVersion").getOrElse("0.0.B")
val russhFfiFile: java.io.File = run {
    val override = providers.gradleProperty("russhFfiDir").orNull
    val local = rootProject.layout.projectDirectory.dir("russh-ffi").asFile
    when {
        override != null -> layout.projectDirectory.dir(override).asFile
        local.resolve("Cargo.toml").exists() -> local
        else -> {
            val dest = layout.buildDirectory.dir("russh-ffi-src").get().asFile
            val extracted = dest.resolve("russh-ffi-$russhFfiVersion")
            if (!extracted.resolve("Cargo.toml").exists()) {
                dest.mkdirs()
                val tarball = dest.resolve("russh-ffi-$russhFfiVersion.tar.gz")
                val dl = ProcessBuilder(
                    "curl", "-sL",
                    "https://codeload.github.com/cybernhl/russh-ffi/tar.gz/refs/tags/$russhFfiVersion",
                    "-o", tarball.absolutePath,
                ).redirectErrorStream(true).start()
                check(dl.waitFor() == 0 && tarball.length() > 0) {
                    "russh-ffi $russhFfiVersion tarball 下載失敗"
                }
                val proc = ProcessBuilder("tar", "-xzf", tarball.absolutePath, "-C", dest.absolutePath)
                    .redirectErrorStream(true).start()
                check(proc.waitFor() == 0) { "russh-ffi $russhFfiVersion tarball 解開失敗" }
            }
            extracted
        }
    }
}
val russhFfiDir = objects.directoryProperty().apply { set(russhFfiFile) }
val russhTargetDir = layout.buildDirectory.dir("russh-ffi-target")
val generatedJvmNative = layout.buildDirectory.dir("generated/russhNative/jvmResources")
// AGP KMP library 慣例：src/androidMain/jniLibs 會進 AAR；cargo 產物寫這裡（gitignore）。
val generatedAndroidJniLibs = layout.projectDirectory.dir("src/androidMain/jniLibs")

// JVM native 目標清單：(rust target, lib 檔名, jar 內子目錄)。
// -PrusshNativeCross=zigbuild 時 Windows 改 gnu target 以 zig cross compile
// （Linux/JitPack 環境產 dll/dylib 的路線）；預設 host 建置用 msvc/darwin。
// -PrusshNativeRequired=windows-x86_64,macos-aarch64,... 指定必須成功的子目錄，
// 缺任一就讓 build 失敗（不靜默吞掉）；未指定時只要求 host 平台。
// -PrusshNativePrebuiltDir=<dir>：直接複製 <dir>/native/** 進 jar 資源、不跑 cargo
// （CI 用 Linux cross 產物在 Windows/macOS runner 上驗證載入）。
val russhNativeCross: String? = providers.gradleProperty("russhNativeCross").orNull
val russhNativePrebuiltDir: String? = providers.gradleProperty("russhNativePrebuiltDir").orNull
val russhJvmTargets = listOf(
    Triple(
        if (russhNativeCross == "zigbuild") "x86_64-pc-windows-gnu" else "x86_64-pc-windows-msvc",
        "russh_ffi.dll", "windows-x86_64"
    ),
    Triple("x86_64-unknown-linux-gnu", "librussh_ffi.so", "linux-x86_64"),
    Triple("aarch64-unknown-linux-gnu", "librussh_ffi.so", "linux-aarch64"),
    Triple("x86_64-apple-darwin", "librussh_ffi.dylib", "macos-x86_64"),
    Triple("aarch64-apple-darwin", "librussh_ffi.dylib", "macos-aarch64")
)
val russhHostSubDir: String = run {
    val osName = System.getProperty("os.name").lowercase()
    val osArch = System.getProperty("os.arch").lowercase()
    val arch = if (osArch == "aarch64" || osArch == "arm64") "aarch64" else "x86_64"
    when {
        osName.contains("windows") -> "windows-$arch"
        osName.contains("mac") -> "macos-$arch"
        else -> "linux-$arch"
    }
}
val russhNativeRequired: Set<String> =
    providers.gradleProperty("russhNativeRequired").orNull
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        ?: setOf(russhHostSubDir)

val buildRusshNativeJvm by tasks.registering {
    notCompatibleWithConfigurationCache("cargo native build captures script paths")
    onlyIf { russhNativeEnabled }
    inputs.dir(russhFfiDir.dir("src"))
    inputs.file(russhFfiDir.file("Cargo.toml"))
    if (russhNativePrebuiltDir != null) inputs.dir(russhNativePrebuiltDir)
    outputs.dir(generatedJvmNative)

    doLast {
        val outNative = generatedJvmNative.get().dir("native").asFile
        outNative.deleteRecursively()

        if (russhNativePrebuiltDir != null) {
            val prebuiltRoot = File(russhNativePrebuiltDir)
            val srcNative = File(prebuiltRoot, "native").takeIf { it.isDirectory } ?: prebuiltRoot
            check(srcNative.isDirectory) { "russhNativePrebuiltDir 不存在: $prebuiltRoot" }
            srcNative.copyRecursively(outNative, overwrite = true)
            val missing = russhNativeRequired.filter { sub ->
                outNative.resolve(sub).listFiles().isNullOrEmpty()
            }
            check(missing.isEmpty()) { "prebuilt native 缺 required 平台: $missing (dir=$srcNative)" }
            println("russh native: copied prebuilt ${outNative.walkTopDown().filter { it.isFile }.map { it.relativeTo(outNative).path }.toList()}")
            return@doLast
        }

        val targetDir = russhTargetDir.get().asFile.absolutePath
        val manifestPath = russhFfiDir.file("Cargo.toml").get().asFile.absolutePath
        val failures = mutableListOf<String>()

        for ((target, libFile, subDir) in russhJvmTargets) {
            val required = subDir in russhNativeRequired
            // 非 required 且非 host 的 target 在本機環境多半 cross 不了，
            // 只在 zigbuild cross 模式或 required 時才嘗試，避免本機 build 變慢。
            if (!required && russhNativeCross != "zigbuild") continue
            try {
                ProcessBuilder("rustup", "target", "add", target).inheritIO().start().waitFor()
                // Windows dll 不走 zigbuild：zig cc cross 的 dll 不 export
                // #[no_mangle] JNI symbol（已知問題，載入成功但 UnsatisfiedLinkError）。
                // 改 mingw-w64 gcc linker（apt gcc-mingw-w64-x86-64）產 windows-gnu dll。
                val useMingw = russhNativeCross == "zigbuild" && subDir.startsWith("windows")
                val cmd = if (russhNativeCross == "zigbuild" && !useMingw) {
                    listOf("cargo", "zigbuild", "--release", "--target", target, "--manifest-path", manifestPath)
                } else {
                    listOf("cargo", "build", "--release", "--target", target, "--manifest-path", manifestPath)
                }
                val pb = ProcessBuilder(cmd)
                pb.redirectErrorStream(true)
                pb.environment()["CARGO_TARGET_DIR"] = targetDir
                if (useMingw) {
                    pb.environment()["CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER"] = "x86_64-w64-mingw32-gcc"
                    pb.environment()["CC_x86_64_pc_windows_gnu"] = "x86_64-w64-mingw32-gcc"
                    pb.environment()["AR_x86_64_pc_windows_gnu"] = "x86_64-w64-mingw32-ar"
                    // llvm-mingw 的 unwind runtime 需明示連結（_Unwind_* symbol）
                    pb.environment()["CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS"] = "-C link-arg=-Wl,-Bstatic -C link-arg=-lunwind -C link-arg=-Wl,-Bdynamic"
                }
                val proc = pb.start()
                val output = proc.inputStream.bufferedReader().readText()
                val exitCode = proc.waitFor()
                if (exitCode != 0) {
                    val errLines = output.lines().filter { l ->
                        val t = l.lowercase()
                        "error" in t || "undefined" in t || "cannot" in t || "failed" in t
                    }.takeLast(25)
                    errLines.forEach { println("::error::russh native $subDir: " + it.replace(Regex("\u001B\\[[0-9;]*m"), "").take(300)) }
                }
                val src = File(targetDir, "$target/release/$libFile")
                if (exitCode == 0 && src.exists()) {
                    val dst = File(outNative, "$subDir/$libFile")
                    dst.parentFile.mkdirs()
                    src.copyTo(dst, overwrite = true)
                    println("russh native: built $libFile for $subDir")
                } else {
                    failures += "$subDir ($target exit=$exitCode exists=${src.exists()})"
                    println("russh native: FAILED $subDir target=$target exit=$exitCode")
                }
            } catch (e: Exception) {
                failures += "$subDir ($target ${e.message})"
                println("russh native: FAILED $subDir target=$target: ${e.message}")
            }
        }

        val missingRequired = russhNativeRequired.filter { sub ->
            outNative.resolve(sub).listFiles().isNullOrEmpty()
        }
        check(missingRequired.isEmpty()) {
            "russh native required 平台建置失敗: $missingRequired; failures=$failures"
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
                --manifest-path "${russhFfiDir.file("Cargo.toml").get().asFile.absolutePath}"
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

// ---------------------------------------------------------------------------
// iOS russh staticlib + cinterop def 生成（0.0.V，macOS host only）
//
// cargo build --no-default-features（關 jni feature）產 librussh_ffi.a，
// cinterop def 以絕對路徑指向 header 與 staticlib（per-target 生成，
// 兩 target 的 .a 架構不同不能共用 def）。linkerOpts：ring/getrandom
// 需要 Security framework。deployment target 與 shared/AppDemo 一致 15.0。
// ---------------------------------------------------------------------------

if (isMacHost) {
    val iosRusshTargets = listOf(
        "iosArm64" to "aarch64-apple-ios",
        "iosSimulatorArm64" to "aarch64-apple-ios-sim",
    )
    for ((targetName, rustTarget) in iosRusshTargets) {
        val nativeOutDir = layout.buildDirectory.dir("native/ios/$targetName")
        val defFile = layout.buildDirectory.file("generated/cinterop/cb_russh/$targetName.def")
        val buildTask = tasks.register<Exec>(
            "buildRusshStaticlib${targetName.replaceFirstChar { it.uppercase() }}"
        ) {
            notCompatibleWithConfigurationCache("cargo iOS staticlib build captures script paths")
            inputs.dir(russhFfiDir.dir("src"))
            inputs.dir(russhFfiDir.dir("include"))
            inputs.file(russhFfiDir.file("Cargo.toml"))
            outputs.dir(nativeOutDir)
            outputs.file(defFile)
            environment(
                "CARGO_TARGET_DIR",
                layout.buildDirectory.dir("russh-ios-target").get().asFile.absolutePath,
            )
            environment("IPHONEOS_DEPLOYMENT_TARGET", "15.0")
            val manifest = russhFfiDir.file("Cargo.toml").get().asFile.absolutePath
            val includeDir = russhFfiDir.dir("include").get().asFile.absolutePath
            val outDir = nativeOutDir.get().asFile
            val def = defFile.get().asFile
            val targetDir = layout.buildDirectory.dir("russh-ios-target").get().asFile.absolutePath
            commandLine(
                "bash", "-euo", "pipefail", "-c", """
                rustup target add $rustTarget
                cargo build --release --target $rustTarget --no-default-features \
                    --manifest-path "$manifest"
                mkdir -p "${outDir.absolutePath}" "${def.parentFile.absolutePath}"
                cp "$targetDir/$rustTarget/release/librussh_ffi.a" "${outDir.absolutePath}/librussh_ffi.a"
                cat > "${def.absolutePath}" <<DEF
                headers = cb_russh.h
                headerFilter = cb_russh.h
                compilerOpts = -I$includeDir
                staticLibraries = librussh_ffi.a
                libraryPaths = ${outDir.absolutePath}
                linkerOpts = -framework Security -framework CoreFoundation
                DEF
                ls -la "${outDir.absolutePath}"
                cat "${def.absolutePath}"
                """.trimIndent(),
            )
        }
        tasks.matching {
            it.name.startsWith("cinteropCbRussh") &&
                it.name.contains(targetName.replaceFirstChar { c -> c.uppercase() })
        }.configureEach { dependsOn(buildTask) }
    }
}
