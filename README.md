# MangaUpdateChecker

一個用 **Java + Playwright** 寫的小工具，會：

1. 從 `manga-list.json`（或 `manga-list.txt`）讀取你想追蹤的漫畫網址。
2. 用 Playwright 啟動 Chromium、**模擬 iPhone 手機瀏覽** 訪問 `m.happymh.com`
   （手機模式下章節數量比較完整，並可繞過大部分 Cloudflare JS Challenge）。
3. 抓出每部漫畫的「最新章節」與「更新時間」。
4. 列出最近 N 天（預設 **3 天**）內有更新的漫畫，並輸出一份報告檔。

> 因為 `m.happymh.com` 有 Cloudflare 人機驗證，本工具預設使用 **可見視窗** 啟動 Chromium。
> 第一次跑的時候如果跳出 CAPTCHA，請手動點一下完成驗證；驗證完成後的 cookie 會被存在 `./browser-data`，
> 之後通常可以直接通過、不需要再手動操作。

---

## 一、環境需求

| 項目 | 版本 |
| ---- | ---- |
| JDK  | 17 或以上（你目前環境是 JDK 26，OK） |
| Maven | 不需要安裝，內附 `mvnw.cmd`（Maven Wrapper） |
| 網路 | 第一次需下載 Chromium（約 150 MB） |

---

## 二、第一次設定

在專案根目錄打開命令提示字元（或 PowerShell），執行：

```bat
setup.bat
```

這個腳本會：

1. 用 `mvnw.cmd` 下載所有 Maven 依賴並打包成 `target\manga-update-checker.jar`
2. 透過 Playwright CLI 下載 Chromium 瀏覽器到本機 cache（`~/.cache/ms-playwright`）

完成後就可以開始用了。

---

## 三、設定你要追蹤的漫畫

### 方式 A：`manga-list.json`（建議）

```json
[
  {
    "name": "一拳超人",
    "url":  "https://m.happymh.com/manga/yiquanchaoren"
  },
  {
    "name": "海賊王",
    "url":  "https://m.happymh.com/manga/haizeiwang"
  }
]
```

* `name` 可以省略，省略時會用網站抓到的標題。
* `url` 請填 **漫畫詳情頁** 的網址（不是章節頁）。

### 方式 B：`manga-list.txt`

每行一筆，格式有三種寫法（任選）：

```
https://m.happymh.com/manga/yiquanchaoren
一拳超人 | https://m.happymh.com/manga/yiquanchaoren
海賊王,https://m.happymh.com/manga/haizeiwang
```

`#` 開頭的行會被當成註解。

> 如果同時存在 `manga-list.json` 和 `manga-list.txt`，會優先讀 JSON。

---

## 四、執行

```bat
check.bat
```

預設會檢查最近 **3 天** 內的更新。如果要改成例如 7 天：

```bat
check.bat --days=7
```

完整參數：

| 參數 | 說明 | 預設 |
| ---- | ---- | ---- |
| `--list=<路徑>` | 漫畫清單檔 | 自動找 `manga-list.json` → `manga-list.txt` |
| `--days=<N>` | 最近 N 天內視為「有更新」 | `3` |
| `--headless` | 無頭模式啟動 Chromium | 關閉（顯示視窗） |
| `--keep-open` | 跑完保留瀏覽器，按 Enter 才關 | 關閉 |
| `--delay=<毫秒>` | 每頁之間額外停留 | `0` |
| `--mail` | 明確開啟寄信（預設已開） | 開啟 |
| `--no-mail` | 本次不要寄信 | 關閉 |
| `--report=<路徑>` | 報告輸出檔 | `reports\update-report-yyyyMMdd-HHmmss.txt` |
| `-h`, `--help` | 顯示說明 | - |

### Gmail 寄信（預設開啟）

程式**每次跑完都會嘗試寄信**；若已設定 `mail.properties` 或環境變數中的帳密，就會透過 Gmail 寄出與報告檔相同的內容。**不想寄信**時請加參數 **`--no-mail`**（例如 `check.bat --no-mail`）。

1. Google 帳號開啟 **兩步驟驗證**，到 **應用程式密碼** 建立一組 16 碼密碼（類型可選「郵件」）。
2. 擇一設定帳密（**不要**把密碼寫進程式或提交 Git）：
   - **環境變數**（建議）：`MANGA_MAIL_USER`、`MANGA_MAIL_APP_PASSWORD`；選填 `MANGA_MAIL_TO`（省略則寄給自己，與 `USER` 相同）。
   - **檔案**：複製 `mail.properties.example` 為 `mail.properties` 並填入（此檔已列入 `.gitignore`）。  
     若同時設環境變數，**環境變數會覆寫**檔案中的對應鍵。
3. 雙擊 **`check.bat`** 即可：程式**每次都會嘗試寄信**；**必須**先完成第 2 步（`mail.properties` 或環境變數），否則不會真的寄出，執行結束時主控台會顯示「未寄出郵件」說明。

郵件主旨會帶時間與報告檔名；**內文與存檔的 `.txt` 相同**（含網址列）。寄信失敗只會記錄 log，不影響報告已寫入磁碟。

### 範例

```bat
REM 檢查 7 天內更新，並把報告寫到 today.txt
check.bat --days=7 --report=today.txt

REM Cloudflare 已經解過、想完全背景跑：
check.bat --headless

REM 本次不要寄信：
check.bat --no-mail
```

---

## 五、輸出範例

```
===== Manga Update Report =====
檢查時間：2026-05-14 22:13:01
篩選條件：最近 3 天內有更新

✅ 最近 3 天內有更新 (1)
-----------------------------
 - 一拳超人
     最新章節：第 198 話
     更新時間：2026-05-13（昨天）
     章節連結：https://m.happymh.com/reads/yiquanchaoren/xxxxx

⏳ 已超過 3 天未更新 (1)
-----------------------------
 - 海賊王
     最新章節：第 1118 話
     更新時間：2026-05-08（6 天前）
```

報告同步會寫到 `reports\update-report-*.txt`（**UTF-8 含 BOM**，用 Windows 記事本開啟時中文應可正常顯示）。

---

## 六、常見問題

**Q1. 一直卡在 Cloudflare 人機驗證？**
請不要加 `--headless`，先讓視窗顯示出來，手動完成一次 CAPTCHA。完成後 `./browser-data` 會記住 cookie，
之後再跑就會自動通過。如果還是卡住，可以刪掉 `./browser-data` 整個資料夾重來。

**Q2. 解出的「日期」是空白或「(未知)」？**
代表頁面 DOM 結構改變導致萃取邏輯找不到日期。程式會**優先讀詳情頁上的「更新时间／更新時間」**；若讀不到才退回從章節列表推斷。可在報告的「❓ 抓到頁面但無法解析日期」區塊看到原始內容，
之後再調整 `HappyMhScraper.java` 內的 `EXTRACTOR_JS` 即可。

**Q3. 我想加排程？**
可以用 Windows 工作排程器排定每天執行 `check.bat`，並把 `--report` 指到固定檔名覆寫即可。

**Q4. Gmail 寄不出去？**
確認兩步驟驗證已開、使用的是「應用程式密碼」不是登入密碼；密碼裡的空格可留可不留。若公司網路擋 SMTP 埠，可改在家用網路試。

**Q5. 雙擊 `check.bat` 時，黑色視窗裡的中文 log 變亂碼？**
1. `check.bat` 已設 `chcp 65001`（UTF-8）並以 `java -Dfile.encoding=UTF-8 -jar ...` 執行。請在該視窗標題列右鍵 → **內容** → **字型**，改選 **新細明體／微軟正黑體／Consolas** 等 TrueType 字型，**不要**選「點陣字型」，否則 UTF-8 中文常會顯示異常。  
2. 若仍亂碼，請改用 **Windows Terminal** 在該資料夾執行 `.\check.bat`，對 UTF-8 較友善。

---

## 七、專案結構

```
MangaUpdateChecker/
├── pom.xml
├── mvnw / mvnw.cmd            <- Maven Wrapper (不用裝 Maven)
├── mail.properties.example     <- 複製為 mail.properties 設定 Gmail（勿提交 mail.properties）
├── manga-list.txt             <- 另一種寫法
├── setup.bat                  <- 第一次設定
├── check.bat                  <- 執行檢查
└── src/main/java/com/tools/mangaUpdate/
    ├── Main.java              <- 進入點 / CLI / 報告產生
    ├── MangaInfo.java         <- 單筆漫畫
    ├── UpdateResult.java      <- 單筆檢查結果
    ├── ReportMailer.java      <- Gmail SMTP 寄報告（選用）
```

---

## 八、注意事項

* 本工具僅作個人追蹤更新使用，請適度控制執行頻率，避免造成網站負擔。
* 請遵守 `m.happymh.com` 的服務條款與 `robots.txt`。
