import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

group = "org.connectbot.ssh"
version = "1.0-SNAPSHOT"

val rustSrcDir = layout.projectDirectory.dir("rust")
val jniResourcesDir = layout.buildDirectory.dir("jni-resources")

val isWindows = System.getProperty("os.name").lowercase().contains("win")

// Task for host build (Desktop JVM)
val cargoBuildHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Build russh-jni for the host"
    inputs.dir(rustSrcDir)
    outputs.dir(rustSrcDir.dir("target"))

    workingDir(rustSrcDir)
    
    val args = mutableListOf("cargo", "build")
    if (!project.hasProperty("debug")) {
        args.add("--release")
    }
    commandLine(args)
}

// Task for Android build
val cargoBuildAndroidAarch64 by tasks.registering(Exec::class) {
    group = "build"
    description = "Build russh-jni for Android aarch64"
    inputs.dir(rustSrcDir)
    outputs.dir(rustSrcDir.dir("target"))

    workingDir(rustSrcDir)
    
    val ndkPath = "E:/SDK/ndk/26.1.10909125"
    environment("ANDROID_NDK_HOME", ndkPath)

    val args = mutableListOf("cargo", "ndk", "-t", "arm64-v8a", "build")
    if (!project.hasProperty("debug")) {
        args.add("--release")
    }
    commandLine(args)
}

val copyRustJniToResources by tasks.registering(Copy::class) {
    dependsOn(cargoBuildHost)
    val buildType = if (project.hasProperty("debug")) "debug" else "release"
    
    from(rustSrcDir.dir("target/$buildType")) {
        include("*.dll", "*.so", "*.dylib", "lib*.so", "lib*.dylib")
    }
    into(jniResourcesDir)
    
    eachFile {
        if (name.startsWith("lib") && name.endsWith(".dll")) {
            path = name.substring(3)
        }
    }
}

val copyRustJniToAndroidJniLibs by tasks.registering(Copy::class) {
    dependsOn(cargoBuildAndroidAarch64)
    val buildType = if (project.hasProperty("debug")) "debug" else "release"
    
    // aarch64 -> arm64-v8a
    from(rustSrcDir.dir("target/aarch64-linux-android/$buildType")) {
        include("librussh_jni.so")
    }
    into(layout.projectDirectory.dir("src/androidMain/jniLibs/arm64-v8a"))
}

kotlin {
    jvmToolchain(17)
    jvm() {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilations.all {
            compilerOptions.configure {
                jvmTarget.set(JvmTarget.JVM_17)
            }
        }
    }

    androidLibrary {
        namespace = "org.connectbot.ssh.ffi"
        compileSdk = 37
        minSdk = 24
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
            }
        }

        val jvmMain by getting {
            resources.srcDir(copyRustJniToResources)
        }
        
        val androidMain by getting {
            // In a real NDK project, we might want to copy to src/main/jniLibs
            // For now, let's just make sure it builds
            dependsOn(commonMain)
        }
    }
}

// Ensure the host app can find the JNI library
project.afterEvaluate {
    tasks.findByName("jvmProcessResources")?.dependsOn(copyRustJniToResources)
}
