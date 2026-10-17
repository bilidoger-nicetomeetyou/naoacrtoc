plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.naoacrtoc.llamacpp"
    compileSdk = 36

    // NDK 29：KleidiAI 需要（见 ADR-003）。可用 -PndkVersion=27.3.x 临时降级做配置验证。
    ndkVersion = (project.findProperty("ndkVersion") as String?) ?: "29.0.14206865"

    // KleidiAI 预置：ggml 默认从 github.com 下载，本机不可达（F-05）。
    // 用 FETCHCONTENT_SOURCE_DIR_* 指向 vendored 副本，MD5 已校验一致。
    val kleidiAI = rootProject.file("third_party/kleidiai").absolutePath

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DBUILD_SHARED_LIBS=ON",
                    "-DLLAMA_BUILD_APP=OFF",
                    "-DLLAMA_BUILD_COMMON=ON",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_SERVER=OFF",
                    "-DLLAMA_OPENSSL=OFF",
                    "-DLLAMA_CURL=OFF",
                    "-DGGML_NATIVE=OFF",      // 强制：禁止按构建机指令集生成代码（ADR-003）
                    "-DGGML_LLAMAFILE=OFF",
                    "-DGGML_BACKEND_DL=OFF",  // App 内不做运行时动态加载后端
                    "-DFETCHCONTENT_SOURCE_DIR_KLEIDIAI_DOWNLOAD=$kleidiAI",
                )
            }
        }

        aarMetadata {
            minCompileSdk = 35
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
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
    }

    publishing {
        singleVariant("release") {
            withJavadocJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
}