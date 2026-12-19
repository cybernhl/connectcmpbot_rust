import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    `maven-publish`
}

// JitPack 發布：版號字母遞增（0.0.A 起步），正式版號由專案主人自己改。
// JitPack 以 git tag 為版本，座標 com.github.cybernhl.connectcmpbot_rust:shared-communication:<tag>。
group = "com.github.cybernhl.connectcmpbot_rust"
version = "0.0.G"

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

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
