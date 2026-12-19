import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
//    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.de.ktorfit )
//    id("de.jensklingenberg.ktorfit")
    alias(libs.plugins.room)
//    alias(libs.plugins.android.lint)
}

kotlin {
    jvm() {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilations.all {
            compilerOptions.configure {
                jvmTarget.set(JvmTarget.JVM_11)
            }
        }
    }

    androidTarget {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_11)
                }
            }
        }
    }
//    androidLibrary {
//        namespace = "com.live.lang.shared"
//        lint {
//            warningsAsErrors = true
//            abortOnError = true
//            disable.addAll(
//                listOf(
//                    "MissingTranslation",
//                    "ExtraTranslation",
//                    "TypographyEllipsis",
//                    "UnspecifiedImmutableFlag",
//                    "UnusedResources",
//                    "TypographyDashes"
//                )
//            )
//
//            // disable("MissingTranslation",
//            //         "ExtraTranslation",
//            //         "TypographyEllipsis",
//            //         "UnspecifiedImmutableFlag",
//            //         "UnusedResources",
//            //         "TypographyDashes")
//        }
//        compileSdk = 36
//        minSdk = 21
//        compilations.all {
//            compileTaskProvider.configure {
//                compilerOptions {
////                    jvmTarget.set(JvmTarget.JVM_1_8)//FIXME no jvmTarget
//                }
//            }
//        }
//        withHostTestBuilder {
//        }
//
//        withDeviceTestBuilder {
//            sourceSetTreeName = "test"
//        }.configure {
//            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
//        }
//        packaging {
//            resources {
//                excludes += "META-INF/*"
//                excludes += "META-INF/INDEX.LIST"
//                excludes += "META-INF/*.kotlin_module"
//                excludes += "META-INF/LICENSE"
//                excludes += "META-INF/LICENSE.txt"
//                excludes += "META-INF/NOTICE"
//                excludes += "META-INF/io.netty.versions.properties"
//                excludes += "META-INF/AL2.0"
//                excludes += "META-INF/LGPL2.1"
//
//            }
//        }
//    }

    val xcfName = "sharedKit"
    listOf(
//        iosX64(),
        iosArm64(),
        iosSimulatorArm64()
    ).forEach {
        it.binaries.framework {
            baseName = xcfName
            isStatic = true
            linkerOpts.add("-lsqlite3")
        }
    }

    sourceSets {
        all {
            languageSettings {
                optIn("androidx.compose.material3.ExperimentalMaterial3Api")
                optIn("org.jetbrains.compose.resources.ExperimentalResourceApi")
            }
        }
        commonMain {
            dependencies {
//                implementation(projects.utils)
                implementation(project(":utils"))
                //stand
                implementation(libs.kotlin.stdlib)
                implementation(libs.kotlinx.serialization.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)

//                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.json)
                implementation(libs.ktor.client.logging)
                implementation(libs.ktor.client.serialization)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.json)
                implementation(libs.de.ktorfit)
                implementation(libs.de.ktorfit.converters.call)
                implementation(libs.de.ktorfit.converters.flow)

                implementation(libs.koin.core)
                //DB : ROOM
                implementation(libs.androidx.room.runtime)
                implementation(libs.androidx.paging.common)
                implementation(libs.sqlite.bundled)
                //TODO ksp can not add here
                implementation(libs.kotlinx.atomicfu)
                implementation(libs.napier)
            }
        }

        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }

        val jvmMain by getting {
            dependencies {
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.ktor.client.cio)
            }
        }

        androidMain {
            dependencies {
                implementation(libs.kotlinx.coroutines.android)
                implementation(libs.ktor.client.cio)
            }
        }

//        getByName("androidDeviceTest") {
//            dependencies {
//                implementation(libs.androidx.test.runner)
//                implementation(libs.androidx.test.core)
//                implementation(libs.androidx.junit)
//            }
//        }

        iosMain {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
    }
}

dependencies {
    ksp(libs.androidx.room.compiler)
}

room {
    schemaDirectory("$projectDir/schemas")
    generateKotlin = true
}

ksp {
    arg("KOIN_DEFAULT_MODULE", "true")
    arg("room.schemaLocation", "$projectDir/schemas")
}

android {
    namespace = "com.live.lang.shared"
    compileSdk = 37

    lint {
        warningsAsErrors = true
        abortOnError = true
        disable.addAll(
            listOf(
                "MissingTranslation",
                "ExtraTranslation",
                "TypographyEllipsis",
                "UnspecifiedImmutableFlag",
                "UnusedResources",
                "TypographyDashes"
            )
        )

        // disable("MissingTranslation",
        //         "ExtraTranslation",
        //         "TypographyEllipsis",
        //         "UnspecifiedImmutableFlag",
        //         "UnusedResources",
        //         "TypographyDashes")
    }
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        minSdk = 21
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
//    packagingOptions
    packaging {
        resources {
            excludes += "META-INF/*"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/io.netty.versions.properties"
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"

        }
    }
}

