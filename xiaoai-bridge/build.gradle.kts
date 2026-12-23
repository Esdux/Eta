plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.mangi.eta.xiaoai"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 34
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Hook 侧只在 LSPosed 注入的宿主进程里运行，框架 API 由宿主提供，不打包进 APK。
    compileOnly(libs.libxposed.api)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
