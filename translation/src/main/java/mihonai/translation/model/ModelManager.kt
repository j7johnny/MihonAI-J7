package mihonai.translation.model

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val bytes: Long, val total: Long) : ModelState
    data object Verifying : ModelState
    data object Installed : ModelState
    data class Failed(val reason: String) : ModelState
}

/**
 * 模型檔的下載、匯入與刪除。
 *
 * 這是整個翻譯模組唯一會用到網路的地方：只在使用者按下「下載」時，交給系統的 DownloadManager 抓 [ModelCatalog]
 * 裡的固定網址。漫畫的圖片和文字不會經過這裡。完全不想連網時，可以改用 [import] 從檔案匯入；
 * 沒有下載位置的模型（[ModelSpec.importOnly]）只能這樣裝。
 */
class ModelManager(private val context: Context, private val scope: CoroutineScope) {

    private val directory: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, DIRECTORY).apply { mkdirs() }

    private val downloads = context.getSystemService<DownloadManager>()!!
    private val mutex = Mutex()

    private val _states = MutableStateFlow(ModelCatalog.all.associate { it.id to stateOnDisk(it) })
    val states: StateFlow<Map<String, ModelState>> = _states.asStateFlow()

    init {
        // 上次離開 App 時還在下載的（系統會繼續抓），接著追蹤
        scope.launch(Dispatchers.IO) {
            ModelCatalog.all.filter { !isInstalled(it) && activeDownloads(it).isNotEmpty() }.forEach(::track)
        }
    }

    fun file(file: ModelFile): File = File(directory, file.name)

    fun isInstalled(spec: ModelSpec): Boolean = spec.files.all { file(it).length() == it.size }

    fun download(spec: ModelSpec) {
        // 沒有下載位置的模型只能匯入：什麼都不做，也不交給系統一個空的網址
        if (spec.importOnly) return
        val missing = spec.files.filter { file(it).length() != it.size }
        if (directory.usableSpace < missing.sumOf { it.size } + SPARE_BYTES) {
            setState(spec, ModelState.Failed(REASON_SPACE))
            return
        }
        val active = activeDownloads(spec).map { it.file }.toSet()
        for (item in missing - active) {
            partial(item).delete()
            val request = DownloadManager.Request(Uri.parse(item.url))
                .setTitle(item.name)
                .setDestinationInExternalFilesDir(context, null, "$DIRECTORY/${partial(item).name}")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            downloads.enqueue(request)
        }
        track(spec)
    }

    fun delete(spec: ModelSpec) {
        activeDownloads(spec).forEach { downloads.remove(it.id) }
        spec.files.forEach {
            file(it).delete()
            partial(it).delete()
        }
        setState(spec, ModelState.Missing)
    }

    /**
     * 從使用者選的檔案匯入。依內容（SHA-256）認出是哪個模型，檔名叫什麼都可以；認不出來回傳 null。
     * 一次只匯入一個（暫存檔只有一個，幾 GB 的檔案要複製很久，使用者等不及再點一次時不能互相蓋掉）；
     * 開始之後不跟著畫面取消：旋轉螢幕或離開設定頁，檔案還是會匯入完，狀態照樣更新。
     */
    suspend fun import(uri: Uri): ModelSpec? = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            val temporary = File(directory, "import.tmp")
            try {
                val hash = context.contentResolver.openInputStream(uri)?.use { input ->
                    temporary.outputStream().use { copy(input, it) }
                } ?: throw IOException("Cannot open $uri")
                val spec = ModelCatalog.owner(hash) ?: return@withContext null
                val item = spec.files.first { it.sha256 == hash }
                if (!temporary.renameTo(file(item))) throw IOException("Cannot save ${item.name}")
                setState(spec, stateOnDisk(spec))
                spec
            } finally {
                temporary.delete()
            }
        }
    }

    private fun track(spec: ModelSpec) {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val active = activeDownloads(spec)
                val failed = active.firstOrNull { it.status == DownloadManager.STATUS_FAILED }
                if (failed != null) {
                    active.forEach { downloads.remove(it.id) }
                    setState(spec, ModelState.Failed("${failed.file.name} (${failed.reason})"))
                    return@launch
                }
                if (active.all { it.status == DownloadManager.STATUS_SUCCESSFUL }) {
                    install(spec, active)
                    return@launch
                }
                val installed = spec.files.filter { file(it).length() == it.size }.sumOf { it.size }
                setState(spec, ModelState.Downloading(installed + active.sumOf { it.bytes }, spec.totalSize))
                delay(500)
            }
        }
    }

    private suspend fun install(spec: ModelSpec, finished: List<Download>) = mutex.withLock {
        if (finished.isNotEmpty()) setState(spec, ModelState.Verifying)
        for (download in finished) {
            val source = partial(download.file)
            val valid = source.exists() && source.inputStream().use { copy(it, null) } == download.file.sha256
            // 先改名再 remove：remove 會連同它自己的檔案一起刪掉
            val saved = valid && source.renameTo(file(download.file))
            downloads.remove(download.id)
            if (!saved) {
                source.delete()
                setState(spec, ModelState.Failed("${download.file.name} (SHA-256)"))
                return@withLock
            }
        }
        setState(spec, stateOnDisk(spec))
    }

    private class Download(val id: Long, val file: ModelFile, val status: Int, val bytes: Long, val reason: Int)

    private fun activeDownloads(spec: ModelSpec): List<Download> {
        // 沒有下載位置的不會有下載中的檔案；空的網址也不能拿去對系統的下載清單
        if (spec.importOnly) return emptyList()
        val byUrl = spec.files.associateBy { it.url }
        return buildList {
            downloads.query(DownloadManager.Query())?.use { cursor ->
                while (cursor.moveToNext()) {
                    fun long(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
                    val url = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI))
                    val file = byUrl[url] ?: continue
                    add(
                        Download(
                            id = long(DownloadManager.COLUMN_ID),
                            file = file,
                            status = long(DownloadManager.COLUMN_STATUS).toInt(),
                            bytes = long(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                            reason = long(DownloadManager.COLUMN_REASON).toInt(),
                        ),
                    )
                }
            }
        }
    }

    /** 複製到 [output]（null 只算雜湊），回傳內容的 SHA-256。 */
    private suspend fun copy(input: InputStream, output: OutputStream?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun partial(file: ModelFile) = File(directory, "${file.name}.part")

    private fun stateOnDisk(spec: ModelSpec) = if (isInstalled(spec)) ModelState.Installed else ModelState.Missing

    private fun setState(spec: ModelSpec, state: ModelState) {
        synchronized(_states) { _states.value += spec.id to state }
    }

    companion object {
        const val REASON_SPACE = "storage"
        private const val DIRECTORY = "ai-models"
        private const val SPARE_BYTES = 200L * 1024 * 1024
    }
}
