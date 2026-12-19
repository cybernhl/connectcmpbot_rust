import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.compose)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
}

compose.desktop {
    application {
        mainClass = "org.connectbot.MainKt"
        
        jvmArgs += "-Djava.library.path=${project(":russh-ffi").layout.buildDirectory.get().asFile.absolutePath}/jni-resources;${project(":termlib").layout.buildDirectory.get().asFile.absolutePath}/jni-resources"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "org.connectbot"
            packageVersion = "1.0.0"
        }
    }
}