# MihonAI

[Mihon](https://github.com/mihonapp/mihon) 加上**完全在手機上執行**的漫畫翻譯。其他功能和 Mihon 相同，擴充套件（extension）可以直接使用。

目前的基底：Mihon v0.21.3

## 使用方式

1. 更多 → 設定 → 閱讀 → **AI 翻譯**，下載「文字辨識」和一個「翻譯模型」。
2. 閱讀時點一下畫面叫出選單，按右上角的「翻譯」開關；長按可以直接打開設定。
3. 會先顯示原圖，翻好後自動換成譯文，並預先翻好後面幾頁。翻過的頁會記住，下次直接顯示。

**先翻好整話**：在同一個設定頁打開「翻譯已下載的章節」，選漫畫或章節就會在背景翻好；也可以打開「下載完自動翻譯」。
中途關掉 App 會從沒翻完的那一頁接著做，手機過熱時會自己暫停。

App 的套件名稱是 `app.mihon.ai`，可以和 Mihon 並存。要搬資料，用 Mihon 的「建立備份」再到這裡還原。

## 模型

需要 64 位元處理器。清單來自 [jp-translator](https://github.com/j7johnny/jp-translator)，建議用前兩項預設值。

| 文字辨識 | 大小 | 授權 |
|---|---|---|
| **PP-OCRv6 Manga**（預設） | 23 MB | Apache-2.0 |
| PP-OCRv6 small | 31 MB | Apache-2.0 |

| 翻譯模型 | 大小 | 記憶體 | 授權 | NPU |
|---|---|---|---|---|
| **GalTransl v4 4B**（預設，只會日翻中） | 2.8 GB | 6 GB | CC BY-NC-SA 4.0，**限非商業用途** | 可以 |
| Hy-MT3 1.8B | 1.3 GB | 4 GB | Apache-2.0 | 可以 |
| PLaMo 3 Translate 0.8B | 0.6 GB | 3 GB | PLaMo Community License | 可以 |
| PLaMo 3 Translate 2B | 1.7 GB | 4 GB | PLaMo Community License | 可以 |
| Index-Translate 2B | 1.3 GB | 4 GB | Apache-2.0 | 可以 |
| TranslateGemma 4B | 2.5 GB | 6 GB | Gemma | 可以 |
| Qwen3.5 4B | 2.7 GB | 6 GB | Apache-2.0 | 可以 |
| Gemma 4 E4B | 5.2 GB | 12 GB | Apache-2.0 | 分區 |
| Hy-MT3 7B | 5.1 GB | 12 GB | Apache-2.0 | 分區 |
| Index-Translate 9B | 5.8 GB | 12 GB | Apache-2.0 | 分區 |
| GalTransl 7B v3.7（只會日翻中） | 4.3 GB | 8 GB | CC BY-NC-SA 4.0，**限非商業用途** | 不行 |
| Sakura 14B v2.0 beta1（只會日翻中） | 8.2 GB | 16 GB | CC BY-NC-SA 4.0，**限非商業用途** | 不行 |
| Sakura 14B v2.0 beta1 NPU（只會日翻中） | 9.0 GB | 16 GB | CC BY-NC-SA 4.0，**限非商業用途** | 分區 |

沒有放進來的：語音辨識（用不到）、雲端服務、Google ML Kit 文字辨識（它的 SDK 會把使用統計傳給 Google）。

改了提示格式或換模型檔之後，到 GitHub 的 Actions 手動執行「MihonAI models」，會用真正的模型檔各翻一頁確認。

## NPU

Snapdragon 手機預設用 NPU，其他手機自動用 CPU；設定頁會顯示目前用的是哪個，也可以關掉。

- 翻譯：Qualcomm GenieX 內附的 llama.cpp（Hexagon 後端），模型檔和 CPU 用的是同一個。
- 文字辨識：ONNX Runtime 的 QNN 版。只打包 Hexagon V79（Snapdragon 8 Elite）的函式庫，其他世代會用 CPU。
  第一次遇到新的頁面大小時要在手機上編譯，編好存起來。
- NPU 出錯或沒有回應時改用 CPU，重新開啟 App 後再試。App 在 NPU 執行中被系統關掉的話，下一次開啟只用 CPU。
- 超過 3 GB 的模型要分成幾個工作區，這時文字辨識改用 CPU，避免兩邊搶 NPU。

ONNX Runtime 1.29.0 和 GenieX 0.12.0 這一組在 jp-translator 上實機驗證過；要升級版本，請在手機上重新測試。

## 只在地端

- 文字辨識（ONNX Runtime）和翻譯（llama.cpp）都在手機上執行，圖片和文字不會傳出去。
- 翻譯模組唯一會連網的是下載模型檔，而且只在按下「下載」時發生。也可以自己把檔案放進手機，用「從檔案匯入模型」。
- 官方的 ONNX Runtime AAR 會在 App 啟動時載入，並把使用統計傳給 Microsoft。這裡不直接使用那個 AAR：
  `translation/build.gradle.kts` 只取出需要的部分，剔除負責連網的類別，另外再設定 `ORT_DISABLE_TELEMETRY`。
- `LocalOnlyTest` 檢查翻譯模組自己的原始碼，`.github/mihonai/check_apk.py` 檢查建好的 APK；出現其他連網程式就讓建置失敗。
- 建置時不加 `-Pdist`，不包含上游的 Firebase 統計和更新檢查。

## 程式放在哪裡

| 位置 | 內容 |
|---|---|
| `translation/` | 獨立模組：辨識、翻譯、NPU、抹字與排版、模型管理。不依賴 Mihon 的程式 |
| `app/src/main/java/mihonai/` | 和 Mihon 的接合：閱讀器的翻譯流程、按鈕、設定頁、已下載章節的預先翻譯 |
| `.github/workflows/mihonai.yml` | 測試與建置 APK |

上游檔案只改了這些，更新時只需要留意它們：

| 檔案 | 修改 |
|---|---|
| `ui/reader/model/ReaderPage.kt` | `stream` 的 getter 經過 `ReaderTranslation.wrap`。所有檢視器都從這裡拿圖，所以不必改檢視器 |
| `ui/reader/ReaderActivity.kt` | `AppBars()` 開頭加一行 `ReaderTranslationOverlay(…)` |
| `SettingsReaderScreen.kt` | 加一個進入設定頁的項目 |
| `App.kt` | 啟動時加一行 `ChapterTranslation.start(…)` |
| `AndroidManifest.xml` | 登錄兩個設定頁 |
| `app/build.gradle.kts`、`settings.gradle.kts` | 套件名稱、加入 `:translation`、安裝時解壓原生函式庫（NPU 需要） |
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

**簽章**：Android 只允許相同簽章的 APK 覆蓋更新。金鑰存在 repo 的 Settings → Secrets and variables → Actions
（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`），建置時自動使用。
Secrets 存進去就讀不出來，請另外保管金鑰檔和密碼：弄丟的話，之後的版本只能移除重裝。

## 來源

辨識、排版與用語轉換的程式改寫自 [jp-translator](https://github.com/j7johnny/jp-translator)。使用
[llama.cpp](https://github.com/ggml-org/llama.cpp)（MIT）、[ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）、
[GenieX](https://github.com/qualcomm/GenieX)（BSD-3-Clause，內含的 QNN 函式庫另受 Qualcomm 條款約束）、
[OpenCC](https://github.com/BYVoid/OpenCC) 字典（Apache-2.0）。Mihon 本身是 Apache-2.0。
