import org.jetbrains.compose.compose
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
//    alias(libs.plugins.kotlin.multiplatform)
//    kotlin("multiplatform")
    kotlin("jvm")
    id("org.jetbrains.compose")
//    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.jetbrains.compose.hot.reload)
//    alias(libs.plugins.vlcSetup)
    alias(libs.plugins.buildConfig)
}

group = "com.live.lang.anchor"
version = "1.0-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

//java {
//    toolchain {
//        languageVersion.set(JavaLanguageVersion.of(17))
//    }
//}

//val appResourcesPath = project.path / "src" / "asset"
val vlcDirectoryName = "vlc"

//vlcSetup {
//    vlcVersion = libs.versions.vlc.get()
////    shouldCompressVlcFiles = System.getenv("vlcCompression").toBooleanOrNull() ?: true
////    shouldIncludeAllVlcFiles = System.getenv("vlcAllPlugins").toBooleanOrNull() ?: false
////    pathToCopyVlcLinuxFilesTo = (appResourcesPath / "linux" / vlcDirectoryName).toFile()
////    pathToCopyVlcMacosFilesTo = (appResourcesPath / "macos" / vlcDirectoryName).toFile()
////    pathToCopyVlcWindowsFilesTo = (appResourcesPath / "windows" / vlcDirectoryName).toFile()
//}

kotlin {
    //// use multiplatform plugin
//    jvm {
//        compilations.all {
//            kotlinOptions.jvmTarget = "17"
//        }
//        withJava()
//    }
    jvmToolchain(17)
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
    sourceSets {
        //// use multiplatform plugin
        // val jvmMain by getting {
        val main by getting {
            dependencies {
                implementation(project(":utils"))
                implementation(project(":shared"))
                implementation(project(":common"))
//                implementation(compose.desktop.currentOs)// multiplatform is ok jvm must api at library
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.koin.core)
                implementation(libs.chaintech.media.player)
            }
        }
        //// use multiplatform plugin
        //val jvmTest by getting
    }
}

buildConfig {
    packageName = "com.live.lang"
    buildConfigField("API_URL", "https://api.lang.live/")
}

//https://medium.com/@makeevrserg/compose-desktop-shadowjar-1cba3aba9a58
compose.desktop {
    application {
        mainClass = "com.live.lang.anchor.MainKt"
        jvmArgs += listOf("--add-opens", "java.base/java.lang=ALL-UNNAMED")
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "com.live.lang.anchor"
//            description = ""
            packageVersion = "1.0.0"
            println("JMODS Folder: ${compose.desktop.application.javaHome}/jmods/java.base.jmod")
            includeAllModules = false
        }
    }
}
