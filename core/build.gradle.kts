plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.naoacrtoc.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // 注意：core 刻意**不依赖** sherpa-onnx（见 02-module-grading.md）。
    // 第三方类型只允许出现在 app 模块的实现层。

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}