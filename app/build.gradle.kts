plugins {
    alias(libs.plugins.android.application)
    // AGP 9 内置 Kotlin，但 Compose 编译器插件需显式声明
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.naoacrtoc.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.naoacrtoc.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // sherpa-onnx AAR 自带 libonnxruntime.so，必须去重（门禁 G-00-004）
        jniLibs {
            pickFirsts += "**/libonnxruntime.so"
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":llamacpp"))

    // sherpa-onnx 官方预编译 AAR（ADR-004 / F-06）。
    // 由 tools/fetch-models.sh runtime 下载到 third_party/sherpa/，
    // 再复制到 app/libs/ 供打包（AGP 不允许 library 模块直接依赖本地 .aar）。
    implementation(files("libs/sherpa-onnx.aar"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.bundles.compose)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}