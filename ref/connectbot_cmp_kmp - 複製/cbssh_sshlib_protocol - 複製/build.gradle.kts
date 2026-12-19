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

// Separate configuration for compiling Kaitai Java code
val kaitaiJavaCompileClasspath by configurations.creating

val compileKaitaiJava = tasks.register<JavaCompile>("compileKaitaiJava") {
    dependsOn(kaitaiTask)
    source(kaitaiOutputDir)
    classpath = kaitaiJavaCompileClasspath
    destinationDirectory.set(layout.buildDirectory.dir("classes/kaitai-java"))
    sourceCompatibility = "17"
    targetCompatibility = "17"
}

val kaitaiJar = tasks.register<Jar>("kaitaiJar") {
    from(compileKaitaiJava.flatMap { it.destinationDirectory })
    archiveClassifier.set("kaitai")
}

kotlin {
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
                implementation(kotlin("stdlib"))
                implementation(files(kaitaiJar))
            }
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

dependencies {
    kaitaiCompiler(libs.kaitai.compiler)
    kaitaiJavaCompileClasspath(libs.kaitai.runtime)
}
