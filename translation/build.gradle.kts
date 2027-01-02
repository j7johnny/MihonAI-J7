import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.FileSystemOperations
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
}

// 版本直接寫在這裡，不動上游的 libs.versions.toml，合併時才不會衝突。
// 這一組（ONNX Runtime QNN 版 1.29.0＋GenieX 0.12.0）在 Snapdragon 8 Elite 上實測過，升級要一起在手機上驗證。
val onnxRuntimeVersion = "1.29.0"
val genieXVersion = "0.12.0"

// 不直接相依這些 AAR，而是自己拆開來，只拿需要的：
//  - ONNX Runtime 官方的 AAR 會在 App 啟動時載入，並把使用統計傳給 Microsoft。這裡不合併它的 manifest，
//    也把負責連網的類別剔除，翻譯功能才真的只在地端。
//  - GenieX 附了很多用不到的函式庫（其他世代的 NPU、除錯工具），全部打包會多好幾十 MB。
val onnxRuntimeQnn by configurations.creating { isTransitive = false }
val onnxRuntimeCpu by configurations.creating { isTransitive = false }
val genieX by configurations.creating { isTransitive = false }
val mlKitTransport by configurations.creating { isTransitive = false }

val nativeRuntimeClasses by tasks.registering(ExtractClassesTask::class) {
    archives.from(onnxRuntimeQnn, genieX, mlKitTransport)
    outputDirectory.set(layout.buildDirectory.dir("generated/native-runtime/classes"))
}
val nativeRuntimeLibraries by tasks.registering(ExtractLibrariesTask::class) {
    qnn.from(onnxRuntimeQnn)
    cpu.from(onnxRuntimeCpu)
    npu.from(genieX)
    outputDirectory.set(layout.buildDirectory.dir("generated/native-runtime/jniLibs"))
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
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    // 單元測試裡的 Log 等 Android 方法什麼都不做就好
    testOptions.unitTests.isReturnDefaultValues = true
    // 實驗讀的是上萬像素高的條漫，預設的記憶體不夠
    if (System.getenv("MIHONAI_LAB_OCR") != null) testOptions.unitTests.all { it.maxHeapSize = "3g" }
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            nativeRuntimeLibraries,
            ExtractLibrariesTask::outputDirectory,
        )
    }
}

dependencies {
    onnxRuntimeQnn("com.microsoft.onnxruntime:onnxruntime-android-qnn:$onnxRuntimeVersion@aar")
    onnxRuntimeCpu("com.microsoft.onnxruntime:onnxruntime-android:$onnxRuntimeVersion@aar")
    genieX("com.qualcomm.qti:geniex-android:$genieXVersion@aar")
    implementation(files(nativeRuntimeClasses.map { it.outputDirectory.file("onnxruntime.jar") }))
    implementation(files(nativeRuntimeClasses.map { it.outputDirectory.file("geniex.jar") }))

    // 模型包在裡面，不用下載、也不需要 Google Play 服務。
    // 它把使用統計傳給 Google 的程式全在 transport-backend-cct 裡：換成只剩兩個設定用類別的版本，沒有連網的能力
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1") {
        exclude(group = "com.google.android.datatransport", module = "transport-backend-cct")
    }
    mlKitTransport("com.google.android.datatransport:transport-backend-cct:2.3.3@aar")
    implementation(files(nativeRuntimeClasses.map { it.outputDirectory.file("transport.jar") }))

    implementation(libs.androidx.core)
    implementation(libs.bundles.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)
    // OcrLabTest 要在電腦上執行辨識模型（App 裡的是 Android 版）。平常的測試用不到，不下載
    if (System.getenv("MIHONAI_LAB_OCR") != null) {
        testRuntimeOnly("com.microsoft.onnxruntime:onnxruntime:$onnxRuntimeVersion")
    }
}

/** 從 AAR 取出 classes.jar，去掉連網回傳使用統計的類別。 */
abstract class ExtractClassesTask : DefaultTask() {
    private companion object {
        /** ML Kit 的程式只提到這兩個（傳送目的地的名稱和設定）。 */
        val TRANSPORT_CLASSES = listOf("CCTDestination", "StringMerger")
            .map { "com/google/android/datatransport/cct/$it.class" }
    }

    @get:InputFiles
    abstract val archives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        for (archive in archives) {
            val name = when {
                archive.name.startsWith("geniex") -> "geniex.jar"
                archive.name.startsWith("transport") -> "transport.jar"
                else -> "onnxruntime.jar"
            }
            val output = outputDirectory.file(name).get().asFile
            ZipFile(archive).use { aar ->
                val classes = ZipInputStream(aar.getInputStream(aar.getEntry("classes.jar")))
                ZipOutputStream(output.outputStream().buffered()).use { jar ->
                    generateSequence { classes.nextEntry }
                        .filterNot { it.isDirectory || it.name.startsWith("ai/onnxruntime/telemetry/") }
                        .filterNot { it.name.startsWith("ai/onnxruntime/TelemetryInitializer") }
                        .filter { name != "transport.jar" || it.name in TRANSPORT_CLASSES }
                        .forEach { entry ->
                            // 時間固定，輸出才會每次相同
                            jar.putNextEntry(ZipEntry(entry.name).apply { time = 0 })
                            classes.copyTo(jar)
                            jar.closeEntry()
                        }
                }
            }
        }
    }
}

/** 從 AAR 取出要打包的原生函式庫。 */
abstract class ExtractLibrariesTask @Inject constructor(
    private val files: FileSystemOperations,
    private val zips: ArchiveOperations,
) : DefaultTask() {
    @get:InputFiles
    abstract val qnn: ConfigurableFileCollection

    @get:InputFiles
    abstract val cpu: ConfigurableFileCollection

    @get:InputFiles
    abstract val npu: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        files.sync {
            into(outputDirectory)
            includeEmptyDirs = false
            from(qnn.map(zips::zipTree)) { include("jni/arm64-v8a/*.so") }
            // QNN 版只有 arm64；x86_64（模擬器）用同一版的一般版本
            from(cpu.map(zips::zipTree)) { include("jni/x86_64/*.so") }
            from(npu.map(zips::zipTree)) {
                include("jni/arm64-v8a/*.so")
                // QNN 只留 V79（Snapdragon 8 Elite）和在手機上編譯模型用的 HtpPrepare。
                // libgeniex_plugin_qairt.so 用不到但不能刪：少了它 GenieX 會整個初始化失敗
                exclude(
                    "**/libQnnHtpV81*.so",
                    "**/libQnnNetRunDirectV81*.so",
                    "**/libQnnHta*.so",
                    "**/libQnn*ProfilingReader.so",
                    "**/libQnnSaver.so",
                    "**/libQnnHtpV79CalculatorStub.so",
                    "**/libhta_hexagon_runtime_*.so",
                    "**/libPlatformValidatorShared.so",
                    "**/libCalculator_skel.so",
                    "**/libcalculator.so",
                )
            }
            eachFile { path = path.removePrefix("jni/") }
        }
    }
}
