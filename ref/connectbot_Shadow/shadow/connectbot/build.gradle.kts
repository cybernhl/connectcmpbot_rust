import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
}

android {
    namespace = "org.connectbot"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
        compose = true
    }

    defaultConfig {
        applicationId = "org.connectbot"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        vectorDrawables.useSupportLibrary = true
        testInstrumentationRunner = "org.connectbot.HiltTestRunner"

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
            }
        }

        ndk {
            abiFilters.addAll(listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a"))
        }
    }

    sourceSets {
        getByName("main") {
            val base = "../../connectbot/app/src/main"
            manifest.srcFile("$base/AndroidManifest.xml")
            java.srcDirs("$base/java")
            res.srcDirs("$base/res")
            assets.srcDirs("$base/assets")
        }
        create("oss") {
            java.srcDirs("../../connectbot/app/src/oss/java")
        }
        create("google") {
            java.srcDirs("../../connectbot/app/src/google/java")
        }
        getByName("test") {
            java.srcDirs("../../connectbot/app/src/test/java", "../../connectbot/app/src/sharedTest/kotlin")
        }
        getByName("androidTest") {
            java.srcDirs("../../connectbot/app/src/androidTest/java", "../../connectbot/app/src/sharedTest/kotlin")
        }
    }

    flavorDimensions.add("license")
    productFlavors {
        create("oss") {
            dimension = "license"
            versionNameSuffix = "-oss"
            buildConfigField("Boolean", "HAS_DOWNLOADABLE_FONTS", "false")
        }
        create("google") {
            dimension = "license"
            versionNameSuffix = ""
            buildConfigField("Boolean", "HAS_DOWNLOADABLE_FONTS", "true")
        }
    }

    buildTypes {
        release {
            manifestPlaceholders["memtagMode"] = "async"
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "../../connectbot/app/proguard.cfg")
        }
        debug {
            manifestPlaceholders["memtagMode"] = "sync"
            applicationIdSuffix = ".debug"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../connectbot/app/CMakeLists.txt")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xannotation-default-target=param-property")
            freeCompilerArgs.add("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api")
            freeCompilerArgs.add("-opt-in=androidx.media3.common.util.UnstableApi")
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/*"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/io.netty.versions.properties"
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"
            excludes += "LICENSE.txt"
            excludes += "**/*.gwt.xml"
        }
    }
}

ksp {
    arg("room.schemaLocation", file("../../connectbot/app/schemas").absolutePath)
}

dependencies {
    implementation(libs.sshlib)
    implementation(libs.termlib)
    implementation(libs.androidx.media3.common.ktx)
    implementation(libs.androidx.navigation.testing)
    implementation(libs.androidx.ui)

    "googleImplementation"(libs.play.services.basement)
    "ossImplementation"(libs.conscrypt.android)

    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.appcompat.resources)
    implementation(libs.androidx.preference)
    implementation(libs.material)
    implementation(libs.timber)

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.hilt.android)
    implementation(libs.androidx.hilt.navigation.compose)
    ksp(libs.hilt.android.compiler)

    implementation(libs.androidx.biometric)
    implementation(libs.androidx.core)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
