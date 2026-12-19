import java.util.Properties

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
    alias(libs.plugins.buildConfig)
}

group = "com.live.lang.anchor"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
    }
}

application {
    mainClass.set("com.live.lang.anchor.ApplicationKt")
    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment")
}

tasks.withType<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar> {
    archiveBaseName.set("hotanchors") // 設置生成的 JAR 文件基礎名稱
    archiveClassifier.set("") // 移除默認的 "-all" 分類器，使 JAR 文件名更簡潔
    archiveVersion.set(project.version.toString()) // 包含版本號
    manifest {
        attributes(
            mapOf(
                "Main-Class" to application.mainClass.get() // 確保 Manifest 中有 Main-Class
            )
        )
    }
    // mergeServiceFiles() // 如果您的依賴使用 ServiceLoader (例如 Ktor 插件)，這很重要
    // 它會合併 META-INF/services/ 下的同名文件
    // 对于 Ktor Client CIO 等可能需要
}

buildConfig {
    packageName = "com.live.lang"
    buildConfigField("API_URL", "https://api.lang.live/")
}

dependencies {
    implementation(projects.shared)
    implementation (libs.kotlinx.coroutines.swing)
    implementation (libs.kotlinx.serialization.core)
    implementation (libs.kotlinx.serialization.json)
    implementation(libs.koin.core)
    implementation (libs.napier)
    testImplementation(libs.kotlin.testJunit)
}
