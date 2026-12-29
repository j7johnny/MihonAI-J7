plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "mihonai.translation"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            // 4B 模型需要 64 位元位址空間；32 位元裝置仍可正常使用 Mihon，只是沒有翻譯功能
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DCMAKE_BUILD_TYPE=Release")
                targets += listOf("mihonai-llm")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
}

dependencies {
    // 版本直接寫在這裡，不動上游的 libs.versions.toml，合併時才不會衝突
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    implementation(libs.androidx.core)
    implementation(libs.bundles.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
