# MihonAI

[Mihon](https://github.com/mihonapp/mihon) 加上**完全在手機上執行**的漫畫翻譯：日文、韓文、英文翻成台灣的繁體中文。
其他功能和 Mihon 相同，擴充套件（extension）可以直接使用。

目前的基底：Mihon v0.21.3

## 使用方式

1. 更多 → 設定 → 閱讀 → **AI 翻譯**，下載「文字辨識」和一個「翻譯模型」。
2. 閱讀時點一下畫面叫出選單，按右上角的「翻譯」開關；長按可以直接打開設定。
3. 會先顯示原圖，翻好後自動換成譯文，並預先翻好後面幾頁（快看完時包括下一話的開頭）。翻過的頁會記住，下次直接顯示。

**先翻好整話**：在同一個設定頁打開「翻譯已下載的章節」，選漫畫或章節就會在背景翻好；也可以打開「下載完自動翻譯」。
中途關掉 App 會從沒翻完的那一頁接著做，手機過熱時會自己暫停。

**看原文**：顯示譯文時，點右下角的「原」暫時換回原圖，再點一下或翻頁就回到譯文，不用重翻。不想要這顆按鈕可以在設定關掉，選單裡仍然有。

**原文的語言**：預設是自動，照漫畫來源（擴充套件）標示的語言：`ko` 是韓文、`en` 是英文，其他都當作日文
（包括標示成多國語言的來源和本機的檔案）。不對的話，在設定頁的「原文的語言」自己選；這個選擇對所有漫畫都有效。
每個語言各選各的文字辨識和翻譯模型：在設定頁先點語言，再下載下面列出的模型。還沒替韓文、英文選過時，
跟著日文選的那一組（它也會那個語言的話），所以本來就用 Hy-MT3 這類模型看英文漫畫的人不用重新設定；
只是那些漫畫的快取鑰匙換了，以前翻過的頁會重翻一次。那個語言的模型還沒下載時，那部漫畫不會翻，
閱讀器的翻譯按鈕會寫「還沒下載○文的模型」，長按它就打開設定頁裡那個語言的模型清單；另外每個語言只會提醒一次。
**韓文、英文還沒在手機上測過**，見下面的「韓文、英文」。

**人名對照表**：每部漫畫一份，在閱讀器的選單按「人名」，或從設定頁進去，可以新增、修改、刪除。翻譯時看到「○○さん」「○○くん」
這類稱呼會列成建議，點一下就能加入（只有日文會建議；韓文、英文要自己新增，原文照頁面上的寫法，大小寫要一樣；
英文的名字要是完整的一個字才算，ED 不會把 WANTED 也換掉）。
修改後，只有出現那些名字的頁會重新翻譯。
最下面的「清空重建」把譯名、建議和忽略過的字全部刪掉。翻好的頁不會再翻一次，所以清空之後再看到它們時，
會把上面的名字重新算進建議（`TranslationEngine.relearn`，用快取檔的時間記住哪些頁算過了）；下載好的章節會自動重跑一遍。

App 的套件名稱是 `app.mihon.ai`，可以和 Mihon 並存。要搬資料，用 Mihon 的「建立備份」再到這裡還原。

## 模型

需要 64 位元處理器。清單來自 [jp-translator](https://github.com/j7johnny/jp-translator)，建議用前兩項預設值。

| 文字辨識 | 語言 | 大小 | 授權 |
|---|---|---|---|
| **PP-OCRv6 Manga**（預設） | 日文、英文 | 23 MB | Apache-2.0 |
| PP-OCRv6 small | 日文、英文 | 31 MB | Apache-2.0 |
| PP-OCRv5 Korean（韓文的預設，**還沒實測**） | 韓文 | 18 MB | Apache-2.0 |
| Google ML Kit（橫排準，直排較弱） | 日文 | 內建，不用下載 | ML Kit Terms |

2026-12-31 在 GitHub 的模擬器上比較過（24 頁，人工整理正確文字，標點不計）：

| 錯字率 | PP-OCRv6 Manga | ML Kit，直排再讀一次 | ML Kit，只讀一次 |
|---|---|---|---|
| 直排（103 句） | 1.1% | 3.0% | 12.7% |
| 橫排（68 句） | 0.4% | 1.3% | 1.3% |
| 狀聲詞、手寫字（53 個，讀對幾個） | 34 | 1 | 1 |

**ML Kit 的「直排的字再讀一次」**（`VerticalRereader`）：ML Kit 讀橫排很準、直排常認錯字，所以整頁讀過之後，把直排的字一個一個切開、
排成橫的再讀一次。直排的頁面讀字時間在模擬器上約 1.8 倍；要靠「用 AI 找出對話框」知道字在哪裡。
試過把對話框裁下來放大再讀，反而更不準。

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

標示「只會日翻中」的四個不能選來翻韓文、英文，其他的都可以。日文選的是這四個之一時，韓文、英文的預設是 Hy-MT3 1.8B。

沒有放進來的：語音辨識（用不到）、雲端服務。

另外有兩個小模型包在 App 裡，可以在設定頁各自關掉：

| 用途 | 模型 | 大小 | 授權 | 關掉時 |
|---|---|---|---|---|
| 找出對話框 | [ascon-bubble](https://huggingface.co/drmzero/ascon-bubble)（YOLOX-tiny） | 6 MB | Apache-2.0 | 照字的距離分段 |
| 修補字後面的圖畫 | [MI-GAN](https://github.com/Picsart-AI-Research/MI-GAN) | 14 MB | MIT | 把四周的顏色往內擴散 |

對話框的形狀是從原文的位置往外找相連的底色得到的（`BubbleShape`），直排的字再照形狀排（`BubbleText`）。
這部分是自己寫的，只參考了「先找對話框、再照輪廓排字」這個概念。

改了提示格式或換模型檔之後，到 GitHub 的 Actions 手動執行「MihonAI models」，會用真正的模型檔各翻一頁確認。

## 韓文、英文

2026-12-31 加入。**都還沒在手機上測過**：下面是程式怎麼做的，不是量出來的結果。

- **語言從哪裡來**：Mihon 的來源有標示語言，`ReaderTranslation.language` 查出來交給翻譯模組（`SourceLanguage`）；
  翻譯模組本身仍然不依賴 Mihon 的程式。
- **日文完全照舊**：模型的選擇、提示、快取的鑰匙都和以前一樣（測試裡有比對），升級後翻過的頁不用重翻。
  其他語言的模型選擇另外存，快取的鑰匙多了語言代碼，同一組模型翻不同語言不會混在一起。
- **韓文的文字辨識**是 PaddleOCR 的 `korean_PP-OCRv5_mobile_rec`（字表有 11,172 個韓文音節、英文字母和數字，沒有日文和漢字），
  找字用 PaddleOCR 拿來配它的 `PP-OCRv5_mobile_det`。只確認過字表的格式和 PP-OCRv6 small 相同；兩個模型檔都沒有下載來跑過，
  **讀出來的字對不對要在手機上確認**。對不上的話先看 `Ctc.decode`（第 0 格是空白符號、最後多一格是空格）。
- **整頁沒有那個語言的字就不翻**（韓文字、英文字母），例如本來就是中文的頁。
- **換行**（`SourceLanguage.join`）：韓文、英文每一行之間補空格。英文行尾是連字號時不補空格、連字號留著
  （WON- / DERFUL → WON-DERFUL）：分不出是斷字還是話被打斷（NO WAY- / HE'S ALIVE），拿掉的話兩個字會黏在一起。
- **一次翻幾個字**：英文一句話的字母數是日文的好幾倍，上限是日文的三倍（1200），不然一頁要拆成好幾次翻、彼此看不到前後文。
  留給譯文的長度則比日文少（`SourceLanguage.maxTokens`）：英文大約四個字母一個 token，照日文的算法會把提示能用的長度擠掉。
- **NPU**（`NpuPlan.ocrOwnsNpu`）：日文的翻譯模型不能上 NPU、NPU 給了日文的文字辨識時，韓文、英文的翻譯用 CPU，不去搶；
  其他時候任何語言的翻譯都可以用 NPU。韓文、英文的文字辨識一律用 CPU。只看日文的話和以前完全一樣。
- **整話翻譯和閱讀器用不同的翻譯模型時**，整話翻譯先等閱讀器看完（`ReaderTranslation.awaitSameModel`），
  不然兩邊輪流，每翻一頁都要重新載入模型。
- **提示**：PLaMo 和 TranslateGemma 的提示裡要寫原文是什麼語言；其他模型的提示沒有寫，不用改。
- **還沒做的**：英文漫畫常見的全大寫沒有轉成一般的大小寫（專有名詞會跟著變小寫，對照表也對不上，要先用真的模型比較過再決定）；
  人名的建議只有日文；ML Kit 只包了日文的辨識器，韓文、英文不能選；Actions 的「MihonAI models」只用日文的台詞試翻。

## NPU

Snapdragon 手機預設用 NPU，其他手機自動用 CPU；設定頁會顯示目前用的是哪個，也可以關掉。

- 翻譯：Qualcomm GenieX 內附的 llama.cpp（Hexagon 後端），模型檔和 CPU 用的是同一個。
- **翻譯和文字辨識不能同時放上 NPU**：兩邊在 NPU 上共用一個 32 位元的工作區，卻不知道對方佔了多少。
  實機上先載入文字辨識、再載入 GalTransl 4B，會等不到回應（jp-translator 也發生過）。所以翻譯優先，文字辨識用 CPU
  （2026-12-30 在手機上確認這樣改之後正常，不要改回兩個一起用）；
  只有選了不能上 NPU 的翻譯模型時，文字辨識才用 NPU（ONNX Runtime 的 QNN 版，只打包 Snapdragon 8 Elite 的 Hexagon V79）。
- NPU 出錯或沒有回應時改用 CPU，重新開啟 App 後再試。App 在 NPU 執行中被系統關掉的話，下一次開啟只用 CPU。
- 超過 3 GB 的模型要分成幾個工作區。
- 出問題時，在設定頁點一下「使用 NPU」就能複製診斷資訊。

ONNX Runtime 1.29.0 和 GenieX 0.12.0 這一組在 jp-translator 上實機驗證過；要升級版本，請在手機上重新測試。

## 速度

一頁要做三件事：讀字、翻譯、補字後面的圖畫。做法和原因：

- **三件事同時進行**：翻譯在 NPU 上時處理器有空，所以同時讀下一頁的字、補上一頁的背景（`TranslationEngine` 的三把鎖、`ReaderTranslation.work`）。
  翻譯用處理器時不這樣做，互搶只會更慢。
- **譯文先顯示，背景補好再換上**。翻過的漫畫，第一頁還在讀字時就先載入翻譯模型。
- **每個核心各讀一行字**：比幾個核心合算一批快，短句也不用補白到和長句一樣寬（`PaddleOcr.read`）。
- 讀字模型直接輸出選中的字，不把一萬九千個字的分數都搬出來（`BestOnly`）；等待時睡著，不空轉。
- 用處理器翻譯時：固定一組執行緒、不用太慢的省電核心，並用 Android 的效能提示避免太早降頻
  （jp-translator 在 Snapdragon 8 Elite 上量過，平均快 18%）。
- 想再快一點、省電一點：設定頁可以打開「不翻畫在圖上的字」，或關掉「用 AI 修補背景」。

2026-12-30 量到的（同一批漫畫頁，每頁平均）：

| 項目 | 之前 | 現在 | 在哪裡量的 |
|---|---|---|---|
| 讀字 | 594 ms | 405 ms | GitHub 的 ARM 主機（Neoverse N2，4 核） |
| 找對話框 | 98 ms | 52 ms | 同上 |
| 整話翻譯 9 頁 | 53.7 秒 | 46.2 秒；模擬「翻譯在 NPU 上」42.5 秒 | 同一台 x86 模擬器（4 核、PLaMo 0.8B）輪流各跑三次 |
| 打開後第一頁翻好 | 23.1 秒 | 18.9 秒 | 同上 |

手機上還沒量。模擬時翻譯和讀字仍然搶同一顆處理器，手機的 NPU 不用搶，省下的時間應該會更明顯。
比較時新舊版一定要在同一台主機上輪流跑：GitHub 每台主機快慢可以差到 1.5 倍。

**行數對不上時對半切再翻**（`LocalLlm.translateBatch`）：GalTransl 4B 一次翻 12 句，大約每 16 頁會有一次把兩句合併。
以前改成一句一句翻，但單獨一句又帶著前文時，約一成（159 句裡 15 句）會把前文也翻一次，貼進對話框裡；對半切就沒有這個問題。

### 在手機上量速度

在 AI 翻譯設定點「清除速度紀錄」，然後直接在線上閱讀 20 頁，挑還沒下載、沒翻過的章節。讀完回設定點「速度紀錄」，就能把報告貼出來。
等待時間從這一頁在眼前、原圖已載入時算起，到譯圖交給閱讀器為止。提前翻好或已有快取算 0 毫秒；等到一半就翻走會另外記下。
要量冷啟動，先重開 App，讓第一頁的等待也算進載入模型的時間。
整話翻譯碰到早就翻好的頁什麼都沒做，不會記下來。
條漫的接縫多讀、多翻的那一次（見下一節）不算進哪一頁：報告第三行的 `seamReads`、`seamTranslations` 是次數和總共花的時間。
做接縫時翻譯模型被佔著，後面的頁會多等，那一段會出現在它們的 `llmWaitMs` 和等待時間裡。
只有接縫上有字、自己沒有別的字的頁，和沒有字的頁一樣不算進等待時間的統計。

## 條漫：被切成兩張圖的字

條漫的來源把一長條切成很多張圖，切的位置不看內容，所以一個對話框、甚至一行字，常常上半在這一張、下半在下一張。
每張圖是各自翻譯的，只看得到半句時會讀錯、翻錯。做法：

- **每張圖照舊翻**，被切到的半句也一樣，只是多記下「這幾塊字被圖片的上緣或下緣切到」（`CutText`）：
  筆畫碰到最邊緣那一列，或字緊貼著邊緣、而它的對話框到邊緣都沒有封口。畫在圖畫上的字分不出來，不記。
  所以一張圖自己的結果和以前一樣，沒有下面這一步時，看到的也和以前一樣。
- **接得上就換掉**（`Seam`、`TranslationEngine.join`）：上下兩張圖都翻好之後，中間有被切到的字、兩張一樣寬，
  而且接縫上下兩列的筆畫和框線對得起來（是同一條切出來的），就把上一張的最下面和下一張的最上面接成一帶，
  重新讀字、翻一次，畫好後從接縫切開，取代兩張圖各自翻的那半句。所以兩張圖會先顯示各翻各的，接好後再換一次。
  先看到下面那一張、再往回捲也可以；整話翻譯也一樣。
- 一般漫畫相鄰的兩頁對不起來，不會被接在一起，也不用多讀一次字。
- 接縫的結果另外存（由上下兩張圖一起決定），清除翻譯快取時一起清掉，人名對照表改了也會重翻。

接不起來時就維持各翻各的（和以前一樣）：

- 兩張圖寬度不同、另一張還沒載入或沒翻好、一話的最後一張和下一話的第一張之間。
- 一句話跨三張以上很矮的圖，或被切到的那一段比圖片寬度的 1.5 倍還長。
- 接起來讀到的句子蓋不住兩張圖各自翻的每一行（例如同一個接縫切到兩個對話框、只讀到一個）：整個接縫都不換，免得漏掉字。
- 其中一張圖是加入這個功能之前翻的（沒有記下被切到的字）：要清除翻譯快取、重翻之後才接得起來。
- 切在兩行字中間（字本身完整）的情況，要打開「用 AI 找出對話框」才認得出來。

其他限制：接縫上的字後面是圖畫時，只用簡單的補法，不會用 AI 修補背景；每接一句要多呼叫一次翻譯模型。
目前只用合成的圖測過（`CutTextTest`、`SeamTest`），還沒有在手機上用真的條漫確認效果，
「對得起來」的門檻也還沒用真的圖片調整過。
接縫用這部漫畫的原文語言讀字和翻譯；條漫多半是韓文，而韓文、英文的接縫也還沒實測過。
接起來的那一帶如果沒有這個語言的字（例如韓文漫畫裡被切開的一句英文），不會換，兩張圖維持各翻各的。

## 只在地端

- 文字辨識（ONNX Runtime）和翻譯（llama.cpp）都在手機上執行，圖片和文字不會傳出去。
- 翻譯模組唯一會連網的是下載模型檔，而且只在按下「下載」時發生。也可以自己把檔案放進手機，用「從檔案匯入模型」。
- 官方的 ONNX Runtime AAR 會在 App 啟動時載入，並把使用統計傳給 Microsoft。這裡不直接使用那個 AAR：
  `translation/build.gradle.kts` 只取出需要的部分，剔除負責連網的類別，另外再設定 `ORT_DISABLE_TELEMETRY`。
- ML Kit 原本會把使用統計傳給 Google。負責連網的程式庫沒有打包進來（`translation/build.gradle.kts`），
  相關元件也從 manifest 拿掉，所以統計不會儲存也不會傳送；辨識本身不需要網路，也不需要 Google Play 服務。
- `LocalOnlyTest` 檢查翻譯模組自己的原始碼，`.github/mihonai/check_apk.py` 檢查建好的 APK；出現其他連網程式就讓建置失敗。
- 建置時不加 `-Pdist`，不包含上游的 Firebase 統計和更新檢查。

## 程式放在哪裡

| 位置 | 內容 |
|---|---|
| `translation/` | 獨立模組：辨識、翻譯、NPU、抹字與排版、模型管理。不依賴 Mihon 的程式 |
| `app/src/main/java/mihonai/` | 和 Mihon 的接合：閱讀器的翻譯流程、按鈕、設定頁、已下載章節的預先翻譯 |
| `.github/workflows/mihonai.yml`、`mihonai-release.yml` | 測試與建置 APK；需要時手動打包到 Releases |

上游檔案只改了這些，更新時只需要留意它們：

| 檔案 | 修改 |
|---|---|
| `ui/reader/model/ReaderPage.kt` | `stream` 的 getter 經過 `ReaderTranslation.wrap`。所有檢視器都從這裡拿圖，所以不必改檢視器 |
| `ui/reader/ReaderActivity.kt` | `AppBars()` 開頭加一行 `ReaderTranslationOverlay(state)` |
| `SettingsReaderScreen.kt` | 加一個進入設定頁的項目 |
| `App.kt` | 啟動時加一行 `ChapterTranslation.start(…)` |
| `AndroidManifest.xml` | 登錄三個設定頁 |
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

**要安裝檔時**：GitHub 的 Actions → 左邊「MihonAI 打包」→ Run workflow。約 20 分鐘後，簽好章的 APK 會出現在 Releases，
手機登入 GitHub 就能直接下載安裝。沒勾「公開發佈」的是草稿，只有自己看得到。

推送到 `mihon-ai` 開頭的分支也會自動測試和建置，APK 在該次執行頁面最下方的 Artifacts（要解壓縮）。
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
