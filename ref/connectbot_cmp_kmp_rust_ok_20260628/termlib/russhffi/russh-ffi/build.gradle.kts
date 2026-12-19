import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

group = "idv.neo.russh.ffi"
version = "1.0-SNAPSHOT"

configurations.all {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

val rustSrcDir = layout.projectDirectory
val jniResourcesDir = layout.buildDirectory.dir("jni-resources")
val buildType = if (project.hasProperty("debug")) "debug" else "release"

// --- Rust Build Tasks ---

val cargoBuildHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Build russh-jni for the host"
    inputs.file(rustSrcDir.file("Cargo.toml"))
    inputs.file(rustSrcDir.file("lib.rs"))
    outputs.dir(rustSrcDir.dir("target/$buildType"))
    workingDir(rustSrcDir)
    val args = mutableListOf("cargo", "build")
    if (buildType == "release") args.add("--release")
    commandLine(args)
}

val cargoBuildAndroidAarch64 by tasks.registering(Exec::class) {
    group = "build"
    description = "Build russh-jni for Android aarch64"
    inputs.file(rustSrcDir.file("Cargo.toml"))
    inputs.file(rustSrcDir.file("lib.rs"))
    outputs.dir(rustSrcDir.dir("target/aarch64-linux-android/$buildType"))
    workingDir(rustSrcDir)
    val ndkPath = System.getenv("ANDROID_NDK_HOME") ?: "E:/SDK/ndk/26.1.10909125"
    environment("ANDROID_NDK_HOME", ndkPath)
    val args = mutableListOf("cargo", "ndk", "-t", "arm64-v8a", "build")
    if (buildType == "release") args.add("--release")
    commandLine(args)
}

// iOS Native Tasks (Static Libs)
fun registerCargoBuildIos(target: String, arch: String) =
    tasks.register<Exec>("cargoBuildIos$target") {
        group = "build"
        description = "Build russh-jni for iOS $target"
        inputs.file(rustSrcDir.file("Cargo.toml"))
        inputs.file(rustSrcDir.file("lib.rs"))
        outputs.file(rustSrcDir.file("target/$arch/$buildType/librussh_jni.a"))
        workingDir(rustSrcDir)
        val args = mutableListOf("cargo", "build", "--target", arch)
        if (buildType == "release") args.add("--release")
        commandLine(args)
    }

val cargoBuildIosArm64 = registerCargoBuildIos("Arm64", "aarch64-apple-ios")
val cargoBuildIosSim = registerCargoBuildIos("Sim", "aarch64-apple-ios-sim")

// --- Copy Tasks ---

val copyRustJniToResources by tasks.registering(Copy::class) {
    dependsOn(cargoBuildHost)
    from(rustSrcDir.dir("target/$buildType")) {
        include("*.dll", "*.so", "*.dylib", "lib*.so", "lib*.dylib")
    }
    into(jniResourcesDir)
    eachFile { if (name.startsWith("lib") && name.endsWith(".dll")) path = name.substring(3) }
}

val copyRustJniToAndroidJniLibs by tasks.registering(Copy::class) {
    dependsOn(cargoBuildAndroidAarch64)
    from(rustSrcDir.dir("target/aarch64-linux-android/$buildType")) { include("librussh_jni.so") }
    into(layout.projectDirectory.dir("src/androidMain/jniLibs/arm64-v8a"))
}

// --- Kotlin Configuration ---

kotlin {
    jvmToolchain(11)
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }
    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }

    val xcfName = "russh_ffi"

/*
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = xcfName
            isStatic = true
        }
        target.compilations.getByName("main") {
            cinterops.create("russh_ffi") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/russh_ffi.def"))
            }

            val arch =
                if (target.name == "iosArm64") "aarch64-apple-ios" else "aarch64-apple-ios-sim"
            @OptIn(ExperimentalKotlinGradlePluginApi::class)
            compilerOptions.configure {
                freeCompilerArgs.add("-include-binary")
                freeCompilerArgs.add(
                    rustSrcDir.file("target/$arch/$buildType/librussh_jni.a").toString()
                )
            }
        }
    }
*/

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }
        val jvmMain by getting { resources.srcDir(copyRustJniToResources) }
//        val iosMain by getting {
//            // iosMain common logic
//        }
    }
}

android {
    namespace = "idv.neo.russh.ffi"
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
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    packaging {
        resources {
            excludes += "META-INF/*"
        }
    }
}

project.afterEvaluate {
    tasks.findByName("jvmProcessResources")?.dependsOn(copyRustJniToResources)
    tasks.findByName("preBuild")?.dependsOn(copyRustJniToAndroidJniLibs)
}
