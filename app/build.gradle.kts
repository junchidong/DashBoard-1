@file:Suppress("UnstableApiUsage")

import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val upstreamCommitCount = System.getenv("UPSTREAM_COMMIT_COUNT")?.trim()?.toIntOrNull()
val upstreamHash = System.getenv("UPSTREAM_HASH")?.trim()?.takeIf { it.isNotEmpty() }

val hasGitRepo = rootProject.file(".git").exists()

val gitCommitCountProvider: Provider<Int> by extra(
    when {
        upstreamCommitCount != null -> providers.provider { upstreamCommitCount }
        hasGitRepo -> providers.exec {
            commandLine("git", "rev-list", "HEAD", "--count")
        }.standardOutput.asText.map { it.trim().toIntOrNull() ?: 222 }
        // 源码包脱离 Git 仓库直接构建时，默认保持原始版本计数 222
        else -> providers.provider { 222 }
    }
)

val gitHashProvider: Provider<String> by extra(
    when {
        upstreamHash != null -> providers.provider { upstreamHash }
        hasGitRepo -> providers.exec {
            commandLine("git", "rev-parse", "--verify", "--short", "HEAD")
        }.standardOutput.asText.map { it.trim() }
        // 源码包脱离 Git 仓库直接构建时，默认保持原始提交哈希 f1f6491
        else -> providers.provider { "f1f6491" }
    }
)

android {
    namespace = "com.dashboard.kotlin"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dashboard.kotlin"
        minSdk = 29
        //noinspection OldTargetApi
        targetSdk = 34
        versionCode = gitCommitCountProvider.get()
        versionName = "5.5"
        versionNameSuffix = ".r${gitCommitCountProvider.get()}.${gitHashProvider.get()}"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    applicationVariants.all {
        outputs.all {
            (this as BaseVariantOutputImpl).outputFileName =
                "${rootProject.name}-v${versionName}-${buildType.name}.apk"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfig ?: signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin.compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    // mmkv
    implementation(libs.mmkv.static)

    implementation(libs.okhttp)
    implementation(libs.gson)

    implementation(libs.bundles.libsu)
}
