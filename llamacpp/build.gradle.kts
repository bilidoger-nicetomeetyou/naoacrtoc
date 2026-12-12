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
                    // JNI 只使用 llama.h / ggml-cpu.h；common 库未链接，关闭后
                    // 不再产出约 67 MB 的 libllama-common.so。
                    "-DLLAMA_BUILD_COMMON=OFF",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_SERVER=OFF",
                    "-DLLAMA_OPENSSL=OFF",
                    "-DLLAMA_CURL=OFF",
                    "-DGGML_NATIVE=OFF",      // 强制：禁止按构建机指令集生成代码（ADR-003）
                    "-DGGML_LLAMAFILE=OFF",
                    "-DGGML_BACKEND_DL=OFF",  // App 内不做运行时动态加载后端
                    "-DFETCHCONTENT_SOURCE_DIR_KLEIDIAI=$kleidiAI",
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

    // ⚠ 关键：AGP 9 下必须为每个变体显式声明 externalNativeBuild，
    // 否则 debug 变体不编译 C++（mergeDebugNativeLibs = NO-SOURCE），
    // 导致 **所有 native 代码改动在 debug APK 里完全失效** ——
    // 表现为「改了 C++ 却毫无变化」，且很容易被误判成修复逻辑写错了。
    // 实测：KV 前缀缓存的 3 处 native 修复因此一次都没生效，
    // 崩溃现场与修复前完全一致。
    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            externalNativeBuild {
                cmake {
                    // 关键：**必须用 Release 优化级别**，不能真的用 Debug。
                    //
                    // 实测：Debug（-O0）下 ggml 的 FP16 SIMD 内联不充分，
                    // ggml_vec_dot_f16 累加溢出 →
                    //   assertion "!isnan(sumf) && !isinf(sumf)" failed
                    //   assertion "scale > 0.0f" failed (rms_norm)
                    // → SIGABRT。Release 的优化恰好掩盖了这个问题，
                    // 所以之前一直没暴露，直到给 debug 变体补上 native 构建。
                    arguments += listOf(
                        "-DCMAKE_BUILD_TYPE=Release",
                        "-DCMAKE_CXX_FLAGS_RELEASE=-O3",
                    )
                }
            }
        }
        getByName("release") {
            isMinifyEnabled = false
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DCMAKE_BUILD_TYPE=Release")
                }
            }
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