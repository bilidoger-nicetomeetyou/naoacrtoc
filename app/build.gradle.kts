plugins {
    alias(libs.plugins.android.application)
    // AGP 9 内置 Kotlin，但 Compose 编译器插件需显式声明
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.naoacrtoc.app"
    compileSdk = 36

    // 与 llamacpp 模块一致：AGP 用该 NDK 里的 llvm-strip 剥离原生库调试符号。
    // 不声明时 AGP 找不到 strip 工具，会把带 debug_info 的 .so 原样打进 APK。
    ndkVersion = (project.findProperty("ndkVersion") as String?) ?: "29.0.14206865"

    defaultConfig {
        applicationId = "com.naoacrtoc.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "1.0.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "modelSet"

    productFlavors {
        create("full") {
            dimension = "modelSet"
            buildConfigField("String", "MODEL_SET", "\"full\"")
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        create("lite") {
            dimension = "modelSet"
            buildConfigField("String", "MODEL_SET", "\"lite\"")
            // Lite 只发 arm64-v8a，控制包体积。
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    // 模型随 APK 分发（ADR-013）
    //
    // 背景：模型原先只存在于 getExternalFilesDir()，那是**应用外部私有目录**，
    // 「清除缓存 / 清除数据」会连同模型一起删除 → 应用必然启动失败，
    // 且 ADR-006 (F-02) 要求的「在应用内获取模型」从未实现。
    //
    // 方案：模型打进 assets/install/ ，首次启动解压到 filesDir/models/ 。
    // filesDir 不会被系统清理，解压后与原目录同名结构，引擎层零改动。
    androidResources {
        noCompress += listOf("gguf", "onnx", "bin", "fst", "far", "dict")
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
            // llama.cpp 的 common 工具库未被 JNI 链接；关闭构建后仍兜底
            // 排除，避免后续 CMake 改动把 ~67 MB 的未使用库带回 APK。
            excludes += "**/libllama-common.so"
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
    // 本地 JVM 单测使用真实 org.json（Android 运行时仍用系统实现）
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}