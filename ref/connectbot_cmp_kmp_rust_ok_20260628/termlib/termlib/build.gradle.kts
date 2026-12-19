import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
//    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.compose)
}

group = "org.connectbot.terminal"
version = "1.0-SNAPSHOT"

configurations.all {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

val hostJniDir = layout.buildDirectory.dir("host-jni")
val cppSourceDir = layout.projectDirectory.dir("src/androidMain/cpp")

val cmakeConfigureHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Configure the CMake host build of jni_cb_term"
    
    // Use providers to avoid configuration cache issues with script objects
    val cppSourceDirPath = cppSourceDir.asFile.absolutePath
    val hostJniDirPath = hostJniDir.get().asFile.absolutePath
    val javaHome = System.getProperty("java.home").replace("\\", "/")

    doFirst {
        val dir = File(hostJniDirPath)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        dir.mkdirs()
    }

    inputs.dir(cppSourceDir)
    outputs.dir(hostJniDir)

    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    
    workingDir(hostJniDir) // Run from the build dir
    
    val args = mutableListOf(
        "cmake",
        "-S", cppSourceDirPath,
        "-B", hostJniDirPath,
        "-DCMAKE_BUILD_TYPE=Debug",
        "-DJAVA_HOME=$javaHome"
    )

    if (isWindows) {
        args.add("-G")
        args.add("MinGW Makefiles")
    }

    commandLine(args)
    environment("JAVA_HOME", javaHome)
}

val cmakeBuildHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Build libjni_cb_term for the host JVM"
    dependsOn(cmakeConfigureHost)
    inputs.dir(hostJniDir)
    commandLine(
        "cmake",
        "--build",
        hostJniDir.get().asFile.absolutePath,
        "--config", "Debug",
        "--target",
        "jni_cb_term",
    )
    outputs.dir(hostJniDir)
}

val jniResourcesDir = layout.buildDirectory.dir("jni-resources")

val copyJniToResources by tasks.registering(Copy::class) {
    dependsOn(cmakeBuildHost)
    from(hostJniDir) {
        include("**/*.dll", "**/*.so", "**/*.dylib")
    }
    into(jniResourcesDir)
    eachFile {
        // Flatten the directory structure
        // On Windows with MinGW, libraries are often named libjni_cb_term.dll
        // but System.loadLibrary("jni_cb_term") expects jni_cb_term.dll.
        if (name.startsWith("lib") && name.endsWith(".dll")) {
            path = name.substring(3)
        } else {
            path = name
        }
    }
    includeEmptyDirs = false
}

kotlin {
    jvmToolchain(17)
    jvm(){
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilations.all {
            compilerOptions.configure {
                jvmTarget.set(JvmTarget.JVM_17)
            }
        }
    }

    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

//    androidLibrary {
//        namespace = "org.connectbot.terminal"
//        compileSdk = 37
//        minSdk = 24
//
//        compilerOptions {
//            jvmTarget = JvmTarget.JVM_17
//        }
//        androidResources {
//            enable = true
//        }
//        withHostTest {
//            isIncludeAndroidResources = true
//        }
//    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":russh-ffi"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(compose.components.resources)
                implementation(libs.kotlinx.coroutines.core)
            }
        }

        val commonTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }

        val jvmAndroidMain by creating {
            dependsOn(commonMain)
        }

        val jvmMain by getting {
            dependsOn(jvmAndroidMain)
            resources.srcDir(copyJniToResources)
            dependencies {
                implementation(libs.kotlinx.coroutines.swing)
            }
        }

        val androidMain by getting {
            dependsOn(jvmAndroidMain)
        }
    }
}

android {
    namespace = "org.connectbot.terminal"
    compileSdk = 37
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/androidMain/jniLibs")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "META-INF/*"
        }
    }
}

// Try to configure the Android part of the KMP library if the standard block doesn't work
// Note: android-kotlin-multiplatform-library might require this specific way to access NDK
project.extensions.findByType(com.android.build.api.dsl.LibraryExtension::class.java)?.apply {
    externalNativeBuild {
        cmake {
            path = file("src/androidMain/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    defaultConfig {
        ndk {
//            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            abiFilters += listOf( "arm64-v8a")
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "org.connectbot.terminal"
    generateResClass = always
}
