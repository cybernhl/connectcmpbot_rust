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
// kotlin-terminal-all branch 版號加 -kt 後綴（0.A.E-kt），與 master
// 主線版號不混淆；tag 同名。
// JitPack 以 git tag 為版本，座標 com.github.cybernhl.connectcmpbot_rust:shared:<tag>。
group = "com.github.cybernhl.connectcmpbot_rust"
version = "0.A.E-kt"

val isMacHost: Boolean =
    System.getProperty("os.name").lowercase().contains("mac")

kotlin {
    jvmToolchain(17)
    jvm()

    androidLibrary {
       namespace = "org.connectbot"
       // API 37 起 platform 帶 minor 版號（android-37.1）；須明示
       // minorApiLevel，否則 AGP 以 hash android-37 查找、JitPack SDK
       // 只有 android-37.0 目錄而失敗（主線 termlib 時代的設定，本
       // branch 已不用 termlib，保留避免 SDK 解析行為變動）。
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
       // Android emulator instrumented test（CI KVM job，純 Kotlin emulator 檢查）。
       withDeviceTest {
           instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
       }
    }

    // iOS target：russh cinterop 在 shared-communication；本 branch
    // 終端機為純 Kotlin（commonMain），無 cb_term cinterop。
    // framework "Shared" 給 AppDemo iosApp 殼。Kotlin/Native iOS
    // target 只能在 macOS host 建置，Linux/JitPack 上不開（publish
    // 不含 iOS variant；iOS klib 由 macOS CI 產出驗證）。
    if (isMacHost) {
        listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
            iosTarget.binaries.framework {
                baseName = "Shared"
                isStatic = true
            }
        }
    }

    sourceSets {
        // 純 Kotlin 終端機在 commonMain（VtTerminalEmulator +
        // KotlinTerminal），三平台共用；平台差異只剩 TermLock actual。
        if (isMacHost) {
            // iosMain 明示建立並手動接線（主線 libvtermMain 時代的
            // 手動 hierarchy，本 branch 改接 commonMain）：iosMain ->
            // commonMain、target main -> iosMain，iosTest -> commonTest、
            // target test -> iosTest。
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
                }
                if (name == "iosArm64Test" || name == "iosSimulatorArm64Test") {
                    dependsOn(iosTest)
                }
            }
        }

        commonMain.dependencies {

            implementation(libs.kotlin.stdlib)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
            // 通訊層在 shared-communication（介面 + FakeTransport）。
            // 終端機：純 Kotlin emulator + Canvas 渲染在 commonMain
            // org.connectbot.terminal.ui，三平台共用，無 native。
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
            // 本 branch 不接真 termlib AAR（純 Kotlin emulator）。
            implementation(libs.androidx.room.sqlite.wrapper)
//            implementation(libs.compose.uiToolingPreview)
        }
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    // Room KMP: compiler per-target 掛載，actual 屬各 platform
    // compilation；不要用 kspCommonMainMetadata（actual 進 commonMain
    // 會與 expect 同 module 衝突，CI run 124 實證）。publish 的
    // compileCommonMainKotlinMetadata 需要 expect object 明示
    // initialize() 宣告（run 122 實證）。
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspJvm", libs.androidx.room.compiler)
    if (isMacHost) {
        add("kspIosArm64", libs.androidx.room.compiler)
        add("kspIosSimulatorArm64", libs.androidx.room.compiler)
    }
}

ksp {
    arg("room.generateKotlin", "true")
}


compose.resources {
    publicResClass = true
    packageOfResClass = "org.connectbot"
    generateResClass = always
}

// Room KSP per-target（見上方 dependencies 說明）。

// 測試輸出全開：Desktop 純 Kotlin 終端機測試證據（DESKTOP-KOTLIN-TERMINAL-OK）
// 與失敗訊息直接進 CI log，CI 以 marker grep 確認測試真的有執行。
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// 本 branch（kotlin-terminal-all）終端機為純 Kotlin（commonMain），
// 主線的 Desktop libvterm JNI native 建置（buildCbTermNativeJvm）與
// iOS libvterm staticlib/cinterop 建置已移除；cpp/ 原始碼保留在 repo
// 但不參與建置，切回 master 即恢復。
