enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
pluginManagement {
    repositories {
        gradlePluginPortal()
        maven(url = "https://plugins.gradle.org/m2/")
        mavenCentral()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven {
            url = uri("https://oss.sonatype.org/content/repositories/snapshots")
            name = "SonatypeSnapshots"
            mavenContent {
                snapshotsOnly()
            }
        }
        maven(url = "https://maven.aliyun.com/repository/gradle-plugin/")
        maven(url = "https://maven.aliyun.com/repository/spring-plugin/")
        maven(url = "https://jitpack.io")
        maven(url = "https://s3.amazonaws.com/repo.commonsware.com")
        maven(url = "https://maven.pkg.jetbrains.space/public/p/compose/dev")
        maven(url = "https://api.xposed.info/")
        maven(url = "https://jogamp.org/deployment/maven")
        maven(url = "https://developer.huawei.com/repo/")
        maven(url = "https://raw.githubusercontent.com/cybernhl/maven-repository/master/")
        maven(url = "https://maven.aliyun.com/repository/jcenter")
        maven(url = "https://maven.aliyun.com/repository/public/")
        maven(url = "https://maven.aliyun.com/repository/spring/")
        maven(url = "https://maven.aliyun.com/repository/google/")
        maven(url = "https://maven.aliyun.com/repository/grails-core/")
        maven(url = "https://maven.aliyun.com/repository/apache-snapshots/'")
    }
    plugins {

    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

val fullVersion = System.getProperty("java.version", "8.0.0")
val versionComponents = fullVersion
    .split(".")
    .take(2)
    .filter { it.isNotBlank() }
    .map { Integer.parseInt(it) }

val currentJdk = if (versionComponents[0] == 1) versionComponents[1] else versionComponents[0]

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        maven {
            url = uri("https://oss.sonatype.org/content/repositories/snapshots")
            name = "SonatypeSnapshots"
            mavenContent {
                snapshotsOnly()
            }
        }
        maven(url = "https://jitpack.io")
        maven(url = "https://s3.amazonaws.com/repo.commonsware.com")
        maven(url = "https://maven.pkg.jetbrains.space/public/p/compose/dev")
        maven(url = "https://api.xposed.info/")
        maven(url = "https://jogamp.org/deployment/maven")
        maven(url = "https://raw.githubusercontent.com/cybernhl/maven-repository/master/")
        maven(url = "https://maven.aliyun.com/repository/jcenter")
        maven(url = "https://maven.aliyun.com/repository/public/")
        maven(url = "https://maven.aliyun.com/repository/spring/")
        maven(url = "https://maven.aliyun.com/repository/google/")
    }
}

rootProject.name = "connectbot"
//connectbot
//include(":connectbot_app")
//project(":connectbot_app").projectDir = file("./connectbot/app")

//Shadow Area
//first do shadow "connectbot"  (now 2026/5/24 pass ) --> to  export UI -->to  CMP(jetbrains compose)+KMP
//include(":androidApp_shadow_pass")
//include(":androidApp")
include(":connectbot_app")//for gradle 8.13 use 9ecb6c9060ea500c16ddef82a2f5844336b07a31
project(":connectbot_app").projectDir = file("./shadow/connectbot")
include(":demo_termlib")//for gradle 8.13 use 168a4ee9ba488168d136606168907f53582d6577
project(":demo_termlib").projectDir = file("./shadow/demo_termlib")
include(":termlib")//for gradle 8.13 use 168a4ee9ba488168d136606168907f53582d6577
project(":termlib").projectDir = file("./shadow/termlib")


//include(":protocol")//
//project(":protocol").projectDir = file("./shadow/protocol")
include(":protocolk")//
project(":protocolk").projectDir = file("./shadow/protocolk")
include(":cbsshk")//
project(":cbsshk").projectDir = file("./shadow/cbsshk")
include(":cbssh")//
project(":cbssh").projectDir = file("./shadow/cbssh")

include(":demo_cbssh")//
project(":demo_cbssh").projectDir = file("./shadow/demo_cbssh")
//for CMP(jetbrains compose)+KMP

//include(":shared")
//include(":desktop")
//project(":desktop").projectDir = file("./desktop")


//include(":shared")
//include(":sharedUI")

//// termlib modules
//include(":termlib:lib")
//project(":termlib:lib").projectDir = file("termlib/lib")
