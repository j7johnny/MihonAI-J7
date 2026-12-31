package mihonai.translation.llm

/** llama.cpp 的 JNI 介面（實作在 src/main/cpp/llm_jni.cpp）。 */
internal object LlamaNative {

    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("mihonai-llm")
            nativeInit()
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun nativeInit(): Boolean

    /** 讓 NPU 的執行環境（GenieX）等待時睡著，不要空轉。 */
    external fun nativeNpuSleepWait()

    /** 失敗時回傳 0。 */
    external fun nativeLoad(path: String, contextSize: Int, threads: Int): Long

    external fun nativeFree(handle: Long)

    /** 可以從別的執行緒呼叫；true 會讓進行中的 [nativeGenerate] 盡快回傳 null。 */
    external fun nativeCancel(handle: Long, cancel: Boolean)

    external fun nativeLastStats(handle: Long): LongArray

    external fun nativeGenerate(
        handle: Long,
        prompt: ByteArray,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        repeatPenalty: Float,
    ): ByteArray?
}
