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

val kaitaiInputDir = file("src/commonMain/resources/kaitai")
val kaitaiOutputDir = file("build/generated/kaitai")
val kaitaiVersion = "0.11"
val kaitaiCompiler by configurations.creating

abstract class KaitaiTask : JavaExec() {
    @get:InputFiles
    abstract val ksyFiles: ConfigurableFileCollection

    @get:Input
    abstract val outputDirPath: Property<String>

    @get:Input
    abstract val javaPackage: Property<String>

    @get:Input
    abstract val targetLanguage: Property<String>

    @TaskAction
    override fun exec() {
        File(outputDirPath.get()).mkdirs()
        args = listOf(
            "--read-write",
            "--target",
            targetLanguage.get(),
            "--outdir",
            outputDirPath.get(),
            "--java-package",
            javaPackage.get(),
        ) + ksyFiles.files.map { it.absolutePath }
        super.exec()
    }
}

val kaitaiTask = tasks.register<KaitaiTask>("kaitai") {
    ksyFiles.from(fileTree(kaitaiInputDir) { include("*.ksy") })
    classpath = kaitaiCompiler
    mainClass.set("io.kaitai.struct.JavaMain")
    outputDirPath.set(kaitaiOutputDir.absolutePath)
    javaPackage.set("org.connectbot.sshlib.protocol")
    targetLanguage.set("java")

    outputs.dir(kaitaiOutputDir)
}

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
                implementation(libs.kotlin.stdlib)
            }
        }
        val androidMain by getting {
            dependencies {
                api("io.kaitai:kaitai-struct-runtime:$kaitaiVersion")
            }
        }
        val jvmMain by getting {
            dependencies {
                api("io.kaitai:kaitai-struct-runtime:$kaitaiVersion")
            }
            kotlin.srcDir(kaitaiOutputDir)
        }
    }
}

android {
    namespace = "org.connectbot.sshlib.protocol"
    compileSdk = 36
    defaultConfig {
        minSdk = 21
    }
    sourceSets {
        getByName("main") {
            java.srcDir(kaitaiOutputDir)
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    kaitaiCompiler("io.kaitai:kaitai-struct-compiler_2.13:$kaitaiVersion")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(kaitaiTask)
}
// For Java compilation
tasks.withType<JavaCompile>().configureEach {
    dependsOn(kaitaiTask)
}
