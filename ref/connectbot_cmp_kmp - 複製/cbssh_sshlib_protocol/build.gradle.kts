/*
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

val kaitaiInputDir = file("src/commonMain/resources/kaitai")
val kaitaiOutputDir = file("build/generated/kaitai")
val kaitaiCompiler by configurations.creating

abstract class KaitaiTask : JavaExec() {
    @get:InputFiles
    abstract val ksyFiles: ConfigurableFileCollection

    @get:Input
    abstract val outputDirPath: Property<String>

    @get:Input
    abstract val javaPackage: Property<String>

    @TaskAction
    override fun exec() {
        File(outputDirPath.get()).mkdirs()
        args = listOf(
            "--read-write",
            "--target",
            "java",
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

    outputs.dir(kaitaiOutputDir)
}

val compileKaitaiJava = tasks.register<JavaCompile>("compileKaitaiJava") {
    source(kaitaiTask)
    classpath = configurations.detachedConfiguration(dependencies.create(libs.kaitai.runtime.get()))
    destinationDirectory.set(file("build/classes/kaitai/java/main"))
    options.release.set(8)
}

val kaitaiJar = tasks.register<Jar>("kaitaiJar") {
    from(compileKaitaiJava)
    archiveClassifier.set("kaitai")
}

kotlin {
    jvmToolchain(17)
    jvm()
    androidLibrary {
        namespace = "org.connectbot.sshlib.protocol"
        compileSdk = 37
        minSdk = 24
        withHostTest { }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(libs.kaitai.runtime)
                api(files(kaitaiJar))
                implementation(kotlin("stdlib"))
            }
        }

        val jvmMain by getting {
        }

        val androidMain by getting {
        }

        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        val jvmAndroidTest by creating {
            dependsOn(commonTest)
        }

        val jvmTest by getting {
            dependsOn(jvmAndroidTest)
        }

        val androidHostTest by getting {
            dependsOn(jvmAndroidTest)
        }
    }
}

// Ensure Java compilation also sees these sources if needed, 
// though KGP should handle it if withJava() was used, but we don't have withJava() for androidLibrary.
// For android target in KMP, we can use the android block.

project.extensions.findByType(com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget::class.java)?.apply {
    // This plugin is experimental and its DSL is limited.
}

// Fallback to manual source set addition if Kotlin DSL doesn't pick it up for Java
// We are using kaitaiJar now.

dependencies {
    kaitaiCompiler(libs.kaitai.compiler)
}
