"""檢查建出來的 APK：該有的原生函式庫都在，而且沒有會連網回傳統計的程式。用法：check_apk.py <apk>...

函式庫多半是執行時才載入的，漏掉了照樣編得過、裝得起來，只是默默退回 CPU 或整個不能翻譯，所以在這裡檢查。
"""
import struct
import sys
import zipfile

REQUIRED = {
    "arm64-v8a": """libmihonai-llm.so libpllama.so libpggml-base.so libpggml-cpu-android_armv8.6_1.so
        libonnxruntime.so libonnxruntime4j_jni.so
        libnpu_jni.so libgeniex.so libgeniex_plugin_llama_cpp.so libgeniex_plugin_qairt.so libggml-hexagon.so
        libggml-htp-v79.so libQnnHtp.so libQnnHtpPrepare.so libQnnHtpV79Stub.so libQnnHtpV79Skel.so
        libQnnSystem.so libQnnHtpNetRunExtensions.so libmlkit_google_ocr_pipeline.so""".split(),
    "x86_64": """libmihonai-llm.so libpllama.so libpggml-base.so libpggml-cpu-haswell.so
        libonnxruntime.so libonnxruntime4j_jni.so libmlkit_google_ocr_pipeline.so""".split(),
}
# Android 系統提供的
SYSTEM = """libandroid.so libc.so libdl.so libm.so liblog.so libz.so libEGL.so libGLESv2.so libGLESv3.so
    libjnigraphics.so libOpenSLES.so libaaudio.so libmediandk.so libvulkan.so libnativewindow.so
    libOpenCL.so libcdsprpc.so libadsprpc.so""".split()
HEXAGON = 164  # 在 NPU 上跑的程式，相依的是 NPU 那邊的函式庫
FORBIDDEN = [
    b"ai/onnxruntime/telemetry",
    b"ai.onnxruntime.TelemetryInitializer",
    b"onnxruntime/TelemetryInitializer",
    # ML Kit 回傳使用統計的程式和元件
    b"datatransport/cct/CctBackendFactory",
    b"datatransport.cct.CctBackendFactory",
    b"datatransport/cct/CctTransportBackend",
]
# 只有寫在 manifest 裡才會被啟動
FORBIDDEN_COMPONENTS = [
    b"TransportBackendDiscovery",
    b"JobInfoSchedulerService",
    b"AlarmManagerSchedulerBroadcastReceiver",
    b"MlKitInitProvider",
]
ASSETS = ["assets/vision/ascon-bubble-tiny-int8.onnx", "assets/vision/migan_fp16.onnx"]


def needed(b):
    """ELF 連結的函式庫；32 位元和 NPU 的程式不檢查。"""
    if b[4] != 2 or struct.unpack_from("<H", b, 18)[0] == HEXAGON:
        return []
    offset, = struct.unpack_from("<Q", b, 32)
    size, count = struct.unpack_from("<HH", b, 54)
    segments, dynamic = [], None
    for i in range(count):
        kind, _, off, address, _, length = struct.unpack_from("<IIQQQQ", b, offset + i * size)
        if kind == 1:
            segments.append((address, off, length))
        elif kind == 2:
            dynamic = (off, length)
    if not dynamic:
        return []
    tags = [struct.unpack_from("<qQ", b, dynamic[0] + i) for i in range(0, dynamic[1], 16)]
    strings = next(v for t, v in tags if t == 5)
    base = next(off + strings - a for a, off, n in segments if a <= strings < a + n)
    return [b[base + v:b.index(0, base + v)].decode() for t, v in tags if t == 1]


errors = []
for path in sys.argv[1:]:
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        for name in names:
            if name.endswith(".dex") or name == "AndroidManifest.xml":
                data = apk.read(name)
                components = FORBIDDEN_COMPONENTS if name == "AndroidManifest.xml" else []
                for word in FORBIDDEN + components:
                    if word in data or word.decode().encode("utf-16-le") in data:
                        errors.append(f"{path}: {name} 裡有 {word.decode()}")
        errors += [f"{path}: 少了 {n}" for n in ASSETS if n not in names]
        for abi, required in REQUIRED.items():
            libs = {n.rsplit("/", 1)[1]: n for n in names if n.startswith(f"lib/{abi}/")}
            if not libs:
                continue
            errors += [f"{path}: {abi} 少了 {n}" for n in required if n not in libs]
            for lib, name in libs.items():
                errors += [
                    f"{path}: {abi}/{lib} 需要 {n}，APK 裡沒有"
                    for n in needed(apk.read(name)) if n not in libs and n not in SYSTEM
                ]
            print(f"{path}: {abi} {len(libs)} 個函式庫")
print("\n".join(errors) or "檢查通過")
sys.exit(bool(errors))
