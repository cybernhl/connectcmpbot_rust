import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Versions from cbssh/gradle/libs.versions.toml
val kstatemachineVersion = "0.36.0"
val ktorVersion = "3.5.0"
val slf4jVersion = "2.0.18"
val tinkVersion = "1.21.0"
val kyberVersion = "2.0.1"
val jbcryptVersion = "1.0.2"

kotlin {
    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilations.all {
            compilerOptions.configure {
                jvmTarget.set(JvmTarget.JVM_17)
            }
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
//                implementation(project(":protocol"))
                implementation("io.ktor:ktor-network:$ktorVersion")
            }
        }
        val androidMain by getting {
            dependencies {
                implementation("io.github.nsk90:kstatemachine-jvm:$kstatemachineVersion")
                implementation("org.slf4j:slf4j-api:$slf4jVersion")
                implementation("com.google.crypto.tink:tink:$tinkVersion")
                implementation("asia.hombre:kyber:$kyberVersion")
                implementation("org.connectbot:jbcrypt:$jbcryptVersion")
            }
        }
        val jvmMain by getting {
            dependencies {
                implementation("io.github.nsk90:kstatemachine-jvm:$kstatemachineVersion")
                implementation("org.slf4j:slf4j-api:$slf4jVersion")
                implementation("com.google.crypto.tink:tink:$tinkVersion")
                implementation("asia.hombre:kyber:$kyberVersion")
                implementation("org.connectbot:jbcrypt:$jbcryptVersion")
            }
        }
    }
}

android {
    namespace = "org.connectbot.sshlib"
    compileSdk = 36
    defaultConfig {
        minSdk = 24
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
