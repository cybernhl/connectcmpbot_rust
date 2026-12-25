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
version = "0.0.R"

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
            // termlib：common 抽象在 org.connectbot.terminal，Android actual
            // 接真 termlib（見 androidMain），JVM 暫純文字 fallback。
            // russh 實作下一批進 shared-communication。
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
