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

group = "org.connectbot.sshlib"
version = "1.0-SNAPSHOT"

kotlin {
    jvmToolchain(17)
    jvm()
    androidLibrary {
        namespace = "org.connectbot.sshlib"
        compileSdk = 37
        minSdk = 24
        withHostTest { }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(project(":cbssh_sshlib_protocol"))
                api(libs.kotlinx.coroutines.core)
            }
        }

        // Shared source set for JVM and Android
        val jvmAndroidMain by creating {
            dependsOn(commonMain)
            dependencies {
                implementation(libs.kstatemachine)
                implementation(libs.ktor.network)
                implementation(libs.slf4j.api)
                implementation(libs.tink)
                implementation(libs.kyber)
                implementation(libs.jbcrypt)
            }
        }

        val jvmMain by getting {
            dependsOn(jvmAndroidMain)
        }

        val androidMain by getting {
            dependsOn(jvmAndroidMain)
        }

        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        val jvmAndroidTest by creating {
            dependsOn(commonTest)
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.mockk)
                implementation(libs.equalsverifier)
                implementation(libs.logback.classic)
                implementation(libs.junit.jupiter.api)
                implementation(libs.junit.jupiter.params)
                implementation(libs.testcontainers)
                implementation(libs.testcontainers.junit.jupiter)
            }
        }

        val jvmTest by getting {
            dependsOn(jvmAndroidTest)
        }

        val androidHostTest by getting {
            dependsOn(jvmAndroidTest)
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
