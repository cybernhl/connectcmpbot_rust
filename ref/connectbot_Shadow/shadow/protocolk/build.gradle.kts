import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

val kaitaiVersion = "0.11"
val kaitaiCompiler by configurations.creating
val kaitaiInputDir = file("src/commonMain/resources/kaitai")
val kaitaiOutputDir = file("build/generated/kaitai")

abstract class KaitaiTask : JavaExec() {
    @get:InputFiles abstract val ksyFiles: ConfigurableFileCollection
    @get:Input abstract val outputDirPath: Property<String>
    @TaskAction override fun exec() {
        File(outputDirPath.get()).mkdirs()
        args = listOf("--read-write", "--target", "java", "--outdir", outputDirPath.get(), "--java-package", "org.connectbot.sshlib.protocol.java") + ksyFiles.files.map { it.absolutePath }
        super.exec()
    }
}

val kaitaiTask = tasks.register<KaitaiTask>("kaitai") {
    ksyFiles.from(fileTree(kaitaiInputDir) { include("*.ksy") })
    classpath = kaitaiCompiler
    mainClass.set("io.kaitai.struct.JavaMain")
    outputDirPath.set(kaitaiOutputDir.absolutePath)
}

kotlin {
    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilations.all { compilerOptions.configure { jvmTarget.set(JvmTarget.JVM_11) } }
    }
    sourceSets {
        commonMain {
            dependencies { implementation(libs.kotlin.stdlib) }
        }
        val androidMain by getting {
            kotlin.srcDir(kaitaiOutputDir)
            dependencies { api("io.kaitai:kaitai-struct-runtime:$kaitaiVersion") }
        }
        val jvmMain by getting {
            kotlin.srcDir(kaitaiOutputDir)
            dependencies { api("io.kaitai:kaitai-struct-runtime:$kaitaiVersion") }
        }
    }
}

android {
    namespace = "org.connectbot.sshlib.protocolk"
    compileSdk = 36
    defaultConfig { minSdk = 21 }
    sourceSets { getByName("main") { java.srcDir(kaitaiOutputDir) } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies { kaitaiCompiler("io.kaitai:kaitai-struct-compiler_2.13:$kaitaiVersion") }

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { dependsOn(kaitaiTask) }
