# MihonAI

[Mihon](https://github.com/mihonapp/mihon) 加上**完全在手機上執行**的漫畫翻譯。其他功能和 Mihon 相同，擴充套件（extension）可以直接使用。

目前的基底：Mihon v0.21.3

## 使用方式

1. 更多 → 設定 → 閱讀 → **AI 翻譯**，下載「文字辨識」和一個「翻譯模型」。
2. 閱讀時點一下畫面叫出選單，按右上角的「翻譯」開關；長按可以直接打開設定。
3. 會先顯示原圖，翻好後自動換成譯文，並預先翻好後面幾頁。翻過的頁會記住，下次直接顯示。

App 的套件名稱是 `app.mihon.ai`，可以和 Mihon 並存。要搬資料，用 Mihon 的「建立備份」再到這裡還原。

| 模型 | 用途 | 大小 | 授權 |
|---|---|---|---|
| PP-OCRv6 Manga | 文字辨識（必要） | 23 MB | Apache-2.0 |
| GalTransl v4 4B（預設） | 日文 → 中文，漫畫專用，台詞最自然 | 2.8 GB | CC BY-NC-SA 4.0，**限非商業用途** |
| Hy-MT3 1.8B | 較小較快，也能翻其他語言 | 1.3 GB | 騰訊混元授權 |

需要 64 位元處理器；GalTransl 建議 8 GB 以上記憶體。

## 只在地端

- 文字辨識（ONNX Runtime）和翻譯（llama.cpp）都在手機的 CPU 上執行，圖片和文字不會傳出去。
- 翻譯模組唯一會連網的是下載模型檔，而且只在按下「下載」時發生。也可以自己把檔案放進手機，用「從檔案匯入模型」。
- `LocalOnlyTest` 會檢查翻譯模組的原始碼，除了模型下載以外出現任何網路 API 就讓測試失敗。
- 建置時不加 `-Pdist`，不包含上游的 Firebase 統計和更新檢查。

## 程式放在哪裡

| 位置 | 內容 |
|---|---|
| `translation/` | 獨立模組：辨識、翻譯、抹字與排版、模型管理。不依賴 Mihon 的程式 |
| `app/src/main/java/mihonai/` | 和 Mihon 的接合：閱讀器的翻譯流程、按鈕、設定頁 |
| `.github/workflows/mihonai.yml` | 測試與建置 APK |

上游檔案只改了這些，更新時只需要留意它們：

| 檔案 | 修改 |
|---|---|
| `ui/reader/model/ReaderPage.kt` | `stream` 的 getter 經過 `ReaderTranslation.wrap`。所有檢視器都從這裡拿圖，所以不必改檢視器 |
| `ui/reader/ReaderActivity.kt` | `AppBars()` 開頭加一行 `ReaderTranslationOverlay(…)` |
| `SettingsReaderScreen.kt` | 加一個進入設定頁的項目 |
| `AndroidManifest.xml` | 登錄設定頁 |
| `app/build.gradle.kts`、`settings.gradle.kts` | 套件名稱、加入 `:translation` |
| `strings.xml`（base）、`ic_launcher_background.xml` | App 名稱、圖示底色 |

## 跟上 Mihon 的新版本

Mihon 的正式版從各自的發行分支發布，直接 merge 會遇到和這個專案無關的衝突。改用 rebase，只把 MihonAI 的提交搬到新版上。
以 v0.21.3 → v0.22.0 為例：

```bash
git fetch upstream --tags          # upstream = https://github.com/mihonapp/mihon
git config rerere.enabled true     # 記住衝突的解法，下次自動套用
git switch -c mihon-ai-0.22.0 mihon-ai
git rebase --onto v0.22.0 v0.21.3
git push -u origin mihon-ai-0.22.0
```

推送後 GitHub Actions 會跑測試並建出 APK。確認沒問題，再把新分支設為 GitHub 的預設分支，並更新上面的「目前的基底」。

如果 `ReaderPage.kt` 衝突：保留上游的建構子，把 `var stream` 改成一般參數 `stream`，再留下類別裡的 `var stream … get() = ReaderTranslation.wrap(this, field)`。

## 建置

推送到 `mihon-ai` 開頭的分支就會建置，APK 在該次執行頁面最下方的 Artifacts。
要在自己的電腦建置，需要 JDK 21 和 Android SDK（NDK 29.0.14206865、CMake 3.31.6）：`./gradlew assembleRelease`。
Windows 上如果路徑含中文，加上 `-Pandroid.overridePathCheck=true`，或把專案放到純英文路徑。

**簽章**：Android 只允許相同簽章的 APK 覆蓋更新。沒有設定金鑰時，每次建置都用不同的臨時金鑰，更新前必須先移除舊版
（模型和書庫會一起刪除）。在 repo 的 Settings → Secrets and variables → Actions 加入 `ANDROID_KEYSTORE_BASE64`、
`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 就會固定下來。

## 來源

辨識、排版與用語轉換的程式改寫自 [jp-translator](https://github.com/j7johnny/jp-translator)。使用
[llama.cpp](https://github.com/ggml-org/llama.cpp)（MIT）、[ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）、
[OpenCC](https://github.com/BYVoid/OpenCC) 字典（Apache-2.0）。Mihon 本身是 Apache-2.0。
