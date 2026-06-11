package com.tools.mangaUpdate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.type.CollectionType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * 進入點。
 *
 * <pre>
 * 使用方式：
 *   java -jar manga-update-checker.jar [選項]
 *
 * 選項：
 *   --list=&lt;路徑&gt;     指定漫畫清單檔案（預設 manga-list.json，若不存在則改用 manga-list.txt）
 *   --days=&lt;天數&gt;     最近幾天內視為「有更新」（預設 3）
 *   --headless        以無頭模式啟動 Chromium（預設關閉，方便手動解 Cloudflare）
 *   --report=&lt;路徑&gt;   報告輸出檔（預設 reports/update-report-yyyyMMdd-HHmmss.txt）
 *   --no-mail         不要寄 Gmail（預設每次跑完都會嘗試寄信，需已設定帳密才會真的寄出）
 *   --mail            明確要寄信（預設已開；與 --no-mail 同列時以最後出現的參數為準）
 *   --download        改為下載漫畫圖片（讀 manga-download.json，不檢查更新）
 *   --download-config=&lt;路徑&gt;  下載設定檔（預設 manga-download.json）
 *
 * 漫畫清單檔格式：
 *   manga-list.json — JSON 陣列：[{"name": "顯示名", "url": "https://m.happymh.com/manga/xxx"}, ...]
 *   manga-list.txt  — 每行一個 URL，空白行與 # 開頭視為註解
 * </pre>
 */
public class Main {

	private static final Logger log = LoggerFactory.getLogger(Main.class);
	private static final DateTimeFormatter REPORT_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	public static void main(String[] args) {
		Path listPath = null;
		Path downloadConfigPath = null;
		Path mergeDirOnly = null;
		String mergeDirArg = null;
		boolean mergeOnlyMode = false;
		boolean downloadMode = false;
		int days = 3;
		boolean headless = false;
		boolean keepOpen = false;
		int interPageDelay = 0;
		Path reportPath = null;
		boolean sendMail = true;

		for (String arg : args) {
			if (arg.equals("--download")) {
				downloadMode = true;
			} else if (arg.startsWith("--download-config=")) {
				downloadConfigPath = Paths.get(arg.substring("--download-config=".length()));
				downloadMode = true;
			} else if (arg.startsWith("--merge-dir=")) {
				mergeDirArg = arg.substring("--merge-dir=".length());
				downloadMode = true;
			} else if (arg.equals("--merge-only")) {
				mergeOnlyMode = true;
				downloadMode = true;
			} else if (arg.startsWith("--list=")) {
				listPath = Paths.get(arg.substring("--list=".length()));
			} else if (arg.startsWith("--days=")) {
				days = Integer.parseInt(arg.substring("--days=".length()));
			} else if (arg.equals("--headless")) {
				headless = true;
			} else if (arg.equals("--keep-open")) {
				keepOpen = true;
			} else if (arg.equals("--no-mail")) {
				sendMail = false;
			} else if (arg.equals("--mail")) {
				sendMail = true;
			} else if (arg.startsWith("--delay=")) {
				interPageDelay = Integer.parseInt(arg.substring("--delay=".length()));
			} else if (arg.startsWith("--report=")) {
				reportPath = Paths.get(arg.substring("--report=".length()));
			} else if (arg.equals("-h") || arg.equals("--help")) {
				printHelp();
				return;
			} else {
				log.warn("未知參數：{}", arg);
			}
		}

		int exitCode = 0;
		try {
			if (downloadMode) {
				if (mergeDirArg != null) {
					mergeDirOnly = MangaMergeRunner.resolveMergeDirArg(mergeDirArg);
				}
				exitCode = runDownload(downloadConfigPath, mergeDirOnly, mergeOnlyMode, headless, keepOpen,
						interPageDelay);
				return;
			}

			List<MangaInfo> list = loadList(listPath);
			if (list.isEmpty()) {
				log.error("漫畫清單為空，請編輯 manga-list.json 或 manga-list.txt");
				exitCode = 2;
				return;
			}
			log.info("讀入 {} 筆漫畫，將檢查最近 {} 天內的更新", list.size(), days);

			List<UpdateResult> results = new ArrayList<>();
			try (HappyMhScraper scraper = new HappyMhScraper(headless, Paths.get("browser-data"))) {
				scraper.setKeepPagesOpen(keepOpen);
				scraper.setInterPageDelayMs(interPageDelay);
				for (int i = 0; i < list.size(); i++) {
					MangaInfo m = list.get(i);
					log.info("[{} / {}] {}", i + 1, list.size(), m.displayName());
					results.add(scraper.check(m, days));
				}

				String report = buildReport(results, days);
				System.out.println();
				System.out.println(report);

				Path out = (reportPath != null) ? reportPath
						: Paths.get("reports", "update-report-" + REPORT_TS.format(LocalDateTime.now()) + ".txt");
				Files.createDirectories(out.toAbsolutePath().getParent());
				// UTF-8 BOM：讓 Windows 記事本預設能正確辨識中文，避免顯示成亂碼
				Files.writeString(out, "\uFEFF" + report, StandardCharsets.UTF_8);
				log.info("報告已寫入：{}", out.toAbsolutePath());

				ReportMailer.MailSendOutcome mailOutcome = ReportMailer.sendIfEnabled(sendMail, report, out);
				if (mailOutcome == ReportMailer.MailSendOutcome.SKIPPED_NO_CREDENTIALS) {
					System.out.println();
					System.out.println("========== 未寄出郵件 ==========");
					System.out.println("預設會嘗試寄 Gmail，但尚未設定帳密。請擇一完成：");
					System.out.println("  1) 將 mail.properties.example 複製成 mail.properties，放在與 check.bat 同一資料夾，填入 mail.user、mail.appPassword");
					System.out.println("  2) 或設定環境變數 MANGA_MAIL_USER、MANGA_MAIL_APP_PASSWORD（Google「應用程式密碼」）");
					System.out.println("（若本次不要寄信，請執行 check.bat --no-mail）");
					System.out.println("================================");
				} else if (mailOutcome == ReportMailer.MailSendOutcome.FAILED) {
					System.out.println();
					System.out.println("========== 郵件寄送失敗 ==========");
					System.out.println("請查看上方 log 錯誤訊息；報告檔仍已寫入磁碟。");
					System.out.println("==================================");
				} else if (mailOutcome == ReportMailer.MailSendOutcome.SENT) {
					System.out.println();
					System.out.println("【已寄信】報告已寄到您設定的 Gmail 收件匣。");
				}

				if (keepOpen && !headless) {
					System.out.println();
					System.out.println(">>> --keep-open 模式：瀏覽器與分頁保持開啟，按 Enter 鍵後關閉並結束 <<<");
					try {
						System.in.read();
					} catch (Exception ignore) {
						// no-op
					}
				}
			}
		} catch (Exception e) {
			log.error("執行失敗", e);
			exitCode = 1;
		}
		if (exitCode != 0) {
			System.exit(exitCode);
		}
	}

	private static void printHelp() {
		System.out.println("""
				MangaUpdateChecker
				------------------
				java -jar manga-update-checker.jar [選項]

				【檢查更新】
				  --list=PATH      漫畫清單 (預設先找 manga-list.json，沒有再用 manga-list.txt)
				  --days=N         最近 N 天內視為有更新 (預設 3)
				  --headless       無頭模式 (初次解 Cloudflare 建議勿加)
				  --keep-open      跑完不要自動關閉瀏覽器，按 Enter 才結束 (除錯用)
				  --delay=MS       每頁之間額外停留多少毫秒，方便人眼確認頁面 (預設 0)
				  --report=PATH    報告輸出檔
				  --no-mail        不要寄 Gmail（預設會嘗試寄信，需 mail.properties 或環境變數）
				  --mail           明確開啟寄信（預設已開啟，與 --no-mail 同時出現時以最後一個為準）

				【下載圖片】
				  --download       依 manga-download.json 下載（與更新檢查分開設定）
				  --download-config=PATH  下載設定檔路徑（預設 manga-download.json）
				  --merge-only           依 manga-download.json 合併已下載章節（推薦，免 CLI 中文路徑）
				  --merge-dir=PATH       僅合併指定章節資料夾；PATH 可用 @merge-target.txt（UTF-8 一行路徑）
				""");
	}

	private static int runDownload(
			Path configPath,
			Path mergeDirOnly,
			boolean mergeOnlyMode,
			boolean headless,
			boolean keepOpen,
			int interPageDelay) throws Exception {
		MangaDownloadConfig cfg = MangaDownloadConfigLoader.load(configPath);

		if (mergeOnlyMode) {
			if (cfg.getItems().isEmpty()) {
				log.error("下載清單為空，請編輯 manga-download.json");
				return 2;
			}
			try (HappyMhScraper scraper = new HappyMhScraper(headless, Paths.get("browser-data"))) {
				scraper.setKeepPagesOpen(keepOpen);
				log.info("僅合併模式（依設定檔尋找 {} 下已下載章節）", cfg.getOutputDir());
				MangaMergeRunner.runFromConfig(scraper, cfg);
			}
			System.out.println("合併流程結束，請至 " + Paths.get(cfg.getOutputDir()).toAbsolutePath() + " 查看 merged.jpg");
			return 0;
		}

		if (mergeDirOnly != null) {
			if (!cfg.isMergeVertical()) {
				log.warn("manga-download.json 的 mergeVertical 為 false，仍將嘗試合併");
			}
			try (HappyMhScraper scraper = new HappyMhScraper(headless, Paths.get("browser-data"))) {
				scraper.setKeepPagesOpen(keepOpen);
				var merge = new VerticalChapterMerger.MergeSettings(
						true,
						cfg.isDeletePartsAfterMerge(),
						cfg.getMergedFileName(),
						cfg.getMergeStripMaxHeight(),
						(float) cfg.getMergeJpegQuality());
				log.info("僅合併模式：{}", mergeDirOnly.toAbsolutePath());
				scraper.mergeChapterDirectory(mergeDirOnly, merge);
			}
			System.out.println("合併完成：" + mergeDirOnly.toAbsolutePath());
			return 0;
		}

		if (cfg.getItems().isEmpty()) {
			log.error("下載清單為空，請編輯 manga-download.json");
			return 2;
		}
		log.info("下載模式：{} 部漫畫 → {}", cfg.getItems().size(), cfg.getOutputDir());

		int totalImages;
		try (HappyMhScraper scraper = new HappyMhScraper(headless, Paths.get("browser-data"))) {
			scraper.setKeepPagesOpen(keepOpen);
			scraper.setInterPageDelayMs(interPageDelay);
			MangaImageDownloader downloader = new MangaImageDownloader(scraper, cfg);
			totalImages = downloader.runAll();

			if (keepOpen && !headless) {
				System.out.println();
				System.out.println(">>> --keep-open 模式：瀏覽器保持開啟，按 Enter 鍵後關閉 <<<");
				try {
					System.in.read();
				} catch (Exception ignore) {
					// no-op
				}
			}
		}

		System.out.println();
		System.out.println("===== 下載完成 =====");
		System.out.println("共儲存 " + totalImages + " 張圖片至：" + Paths.get(cfg.getOutputDir()).toAbsolutePath());
		return totalImages > 0 ? 0 : 1;
	}

	/* ====================================================================== *
	 * 讀入漫畫清單
	 * ====================================================================== */

	static List<MangaInfo> loadList(Path explicit) throws IOException {
		if (explicit != null) {
			return loadFrom(explicit);
		}
		Path json = Paths.get("manga-list.json");
		if (Files.exists(json)) {
			return loadFrom(json);
		}
		Path txt = Paths.get("manga-list.txt");
		if (Files.exists(txt)) {
			return loadFrom(txt);
		}
		throw new IOException("找不到 manga-list.json 或 manga-list.txt，請先建立清單檔。");
	}

	private static List<MangaInfo> loadFrom(Path p) throws IOException {
		String fname = p.getFileName().toString().toLowerCase();
		if (fname.endsWith(".json")) {
			return loadJson(p);
		}
		return loadTxt(p);
	}

	private static List<MangaInfo> loadJson(Path p) throws IOException {
		ObjectMapper om = new ObjectMapper()
				.registerModule(new JavaTimeModule())
				.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
		CollectionType type = om.getTypeFactory().constructCollectionType(List.class, MangaInfo.class);
		List<MangaInfo> list = om.readValue(p.toFile(), type);
		List<MangaInfo> valid = new ArrayList<>();
		for (MangaInfo m : list) {
			if (m != null && m.getUrl() != null && !m.getUrl().isBlank()) {
				valid.add(m);
			}
		}
		return valid;
	}

	private static List<MangaInfo> loadTxt(Path p) throws IOException {
		List<MangaInfo> list = new ArrayList<>();
		for (String raw : Files.readAllLines(p, StandardCharsets.UTF_8)) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			// 支援 "顯示名 | URL" 或 "顯示名,URL" 或直接 URL
			String name = null;
			String url = line;
			for (String sep : new String[] { "|", ",", "\t" }) {
				int idx = line.indexOf(sep);
				if (idx > 0) {
					name = line.substring(0, idx).trim();
					url = line.substring(idx + 1).trim();
					break;
				}
			}
			if (!url.startsWith("http")) {
				log.warn("略過無效行（不是 URL）：{}", line);
				continue;
			}
			list.add(new MangaInfo(name, url));
		}
		return list;
	}

	/* ====================================================================== *
	 * 報告
	 * ====================================================================== */

	private static String buildReport(List<UpdateResult> results, int days) {
		LocalDate today = LocalDate.now();
		StringBuilder sb = new StringBuilder();
		sb.append("===== Manga Update Report =====\n");
		sb.append("檢查時間：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
				.append('\n');
		sb.append("篩選條件：最近 ").append(days).append(" 天內有更新\n\n");

		List<UpdateResult> updated = new ArrayList<>();
		List<UpdateResult> notRecent = new ArrayList<>();
		List<UpdateResult> unknown = new ArrayList<>();
		List<UpdateResult> errors = new ArrayList<>();
		for (UpdateResult r : results) {
			switch (r.getStatus()) {
				case UPDATED_RECENTLY -> updated.add(r);
				case NO_RECENT_UPDATE -> notRecent.add(r);
				case DATE_UNPARSEABLE -> unknown.add(r);
				default -> errors.add(r);
			}
		}

		Comparator<UpdateResult> newestFirst = Comparator.comparing(
				UpdateResult::getLatestChapterDate,
				Comparator.nullsLast(Comparator.reverseOrder()));
		updated.sort(newestFirst);
		notRecent.sort(newestFirst);
		Comparator<UpdateResult> byTitle = Comparator.comparing(
				UpdateResult::displayTitle,
				String.CASE_INSENSITIVE_ORDER);
		Comparator<UpdateResult> unknownOrder = Comparator
				.comparing(
						(UpdateResult r) -> HappyMhScraper.parseDate(r.getRawDateText()),
						Comparator.nullsLast(Comparator.reverseOrder()))
				.thenComparing(byTitle);
		unknown.sort(unknownOrder);
		errors.sort(byTitle);

		sb.append("✅ 最近 ").append(days).append(" 天內有更新 (").append(updated.size()).append(")\n");
		sb.append("-----------------------------\n");
		if (updated.isEmpty()) {
			sb.append("(無)\n");
		}
		for (UpdateResult r : updated) {
			appendResultLine(sb, r, today);
		}

		sb.append("\n⏳ 已超過 ").append(days).append(" 天未更新 (").append(notRecent.size()).append(")\n");
		sb.append("-----------------------------\n");
		if (notRecent.isEmpty()) {
			sb.append("(無)\n");
		}
		for (UpdateResult r : notRecent) {
			appendResultLine(sb, r, today);
		}

		if (!unknown.isEmpty()) {
			sb.append("\n❓ 抓到頁面但無法解析日期 (").append(unknown.size()).append(")\n");
			sb.append("-----------------------------\n");
			for (UpdateResult r : unknown) {
				sb.append(" - ").append(r.displayTitle()).append('\n');
				sb.append("     最新章節：").append(nz(r.getLatestChapter())).append('\n');
				sb.append("     原始日期文字：").append(nz(r.getRawDateText())).append('\n');
				sb.append("     詳情頁：").append(r.getManga().getUrl()).append('\n');
			}
		}

		if (!errors.isEmpty()) {
			sb.append("\n💥 發生錯誤 (").append(errors.size()).append(")\n");
			sb.append("-----------------------------\n");
			for (UpdateResult r : errors) {
				sb.append(" - ").append(r.displayTitle()).append('\n');
				sb.append("     錯誤：").append(nz(r.getErrorMessage())).append('\n');
				sb.append("     詳情頁：").append(r.getManga().getUrl()).append('\n');
			}
		}

		return sb.toString();
	}

	private static void appendResultLine(StringBuilder sb, UpdateResult r, LocalDate today) {
		String dateStr;
		if (r.getLatestChapterDate() != null) {
			long diff = today.toEpochDay() - r.getLatestChapterDate().toEpochDay();
			dateStr = r.getLatestChapterDate().toString()
					+ (diff == 0 ? "（今天）"
							: diff == 1 ? "（昨天）"
									: "（" + diff + " 天前）");
		} else {
			dateStr = nz(r.getRawDateText());
		}
		sb.append(" - ").append(r.displayTitle()).append('\n');
		sb.append("     最新章節：").append(nz(r.getLatestChapter())).append('\n');
		sb.append("     更新時間：").append(dateStr).append('\n');
		sb.append("     網址：").append(ReaderPageUrl.forReport(r)).append('\n');
	}

	private static String nz(String s) {
		return (s == null || s.isBlank()) ? "(未知)" : s;
	}
}
