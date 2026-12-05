package com.tools.mangaUpdate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.microsoft.playwright.APIRequestContext;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.RequestOptions;

/**
 * 透過 Playwright + Chromium 直接以瀏覽器訪問 m.happymh.com，
 * 自動帶過大部分 Cloudflare JS Challenge，
 * 若遇到必須點擊的人機驗證 (Turnstile)，會等待使用者手動完成。
 *
 * 此類別會用 launchPersistentContext 把 cookie 儲存在 {@code ./browser-data}，
 * 解過一次驗證後通常可維持一段時間。
 */
public class HappyMhScraper implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(HappyMhScraper.class);

	/**
	 * 手機 UA — iPhone Safari。
	 * m.happymh.com 在手機模式下提供的章節清單會比較完整，所以爬蟲統一用手機 UA。
	 */
	private static final String DEFAULT_UA =
			"Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) "
					+ "AppleWebKit/605.1.15 (KHTML, like Gecko) "
					+ "Version/17.5 Mobile/15E148 Safari/604.1";

	/** 手機視窗尺寸（iPhone 14 Pro 邏輯解析度）。 */
	private static final int VIEWPORT_W = 390;
	private static final int VIEWPORT_H = 844;
	private static final double DEVICE_SCALE = 3.0;

	/** 詳情頁等待 Cloudflare 最長秒數。 */
	private static final int CF_WAIT_SECONDS = 180;

	private final Playwright playwright;
	/** 非 persistent context 模式時持有的 Browser 物件；persistent context 模式為 null。 */
	private final Browser browser;
	private final BrowserContext context;
	private final boolean headless;
	/** 抓完一頁是否保留分頁不關閉（用來除錯）。 */
	private boolean keepPagesOpen = false;
	/** 每頁之間的延遲（毫秒），可見模式下方便人眼確認。 */
	private int interPageDelayMs = 0;

	public HappyMhScraper(boolean headless, Path userDataDir) {
		this.headless = headless;
		this.playwright = Playwright.create();
		this.browser = null;
		BrowserType.LaunchPersistentContextOptions opt = new BrowserType.LaunchPersistentContextOptions()
				.setHeadless(headless)
				.setUserAgent(DEFAULT_UA)
				.setViewportSize(VIEWPORT_W, VIEWPORT_H)
				.setDeviceScaleFactor(DEVICE_SCALE)
				.setIsMobile(true)
				.setHasTouch(true)
				.setLocale("zh-TW")
				.setTimezoneId("Asia/Taipei")
				.setIgnoreHTTPSErrors(true)
				.setArgs(List.of(
						"--disable-blink-features=AutomationControlled",
						"--no-sandbox"));
		this.context = playwright.chromium().launchPersistentContext(userDataDir, opt);
		log.info("Playwright 啟動完成（手機模式，headless={}，user-data={}）", headless, userDataDir);
	}

	private HappyMhScraper(Playwright playwright, Browser browser, BrowserContext context, boolean headless) {
		this.playwright = playwright;
		this.browser = browser;
		this.context = context;
		this.headless = headless;
	}

	/**
	 * 建立 worker 用的 scraper：使用獨立的 Browser + BrowserContext（非 persistent），
	 * 並從主 scraper 匯出的 storage state（含 Cloudflare cookies）注入，避免重複驗證。
	 *
	 * <p><b>必須在該 scraper 使用的 thread 上建立，不可跨 thread 傳遞。</b>
	 *
	 * @param headless     是否無頭模式
	 * @param storageState 由 {@link #exportStorageState()} 取得的 JSON 字串；為 null 時略過注入
	 */
	public static HappyMhScraper createWorker(boolean headless, String storageState) {
		Playwright pw = Playwright.create();
		Browser br = pw.chromium().launch(new BrowserType.LaunchOptions()
				.setHeadless(headless)
				.setArgs(List.of(
						"--disable-blink-features=AutomationControlled",
						"--no-sandbox")));
		Browser.NewContextOptions ctxOpts = new Browser.NewContextOptions()
				.setUserAgent(DEFAULT_UA)
				.setViewportSize(VIEWPORT_W, VIEWPORT_H)
				.setDeviceScaleFactor(DEVICE_SCALE)
				.setIsMobile(true)
				.setHasTouch(true)
				.setLocale("zh-TW")
				.setTimezoneId("Asia/Taipei")
				.setIgnoreHTTPSErrors(true);
		if (storageState != null && !storageState.isBlank()) {
			ctxOpts.setStorageState(storageState);
		}
		BrowserContext ctx = br.newContext(ctxOpts);
		log.info("Playwright Worker 啟動（手機模式，headless={}，已帶入 cookies）", headless);
		return new HappyMhScraper(pw, br, ctx, headless);
	}

	/**
	 * 將目前 context 的 cookies 與 localStorage 匯出成 JSON 字串，
	 * 供 {@link #createWorker} 注入新 context 使用。
	 */
	public String exportStorageState() {
		return context.storageState();
	}

	/** 預設值：可見模式，使用者資料夾在 ./browser-data。 */
	public HappyMhScraper() {
		this(false, Paths.get("browser-data"));
	}

	public HappyMhScraper setKeepPagesOpen(boolean keep) {
		this.keepPagesOpen = keep;
		return this;
	}

	public HappyMhScraper setInterPageDelayMs(int ms) {
		this.interPageDelayMs = Math.max(0, ms);
		return this;
	}

	public BrowserContext getContext() {
		return context;
	}

	@Override
	public void close() {
		try {
			context.close();
		} catch (Exception e) {
			log.warn("關閉 context 失敗：{}", e.getMessage());
		}
		if (browser != null) {
			try {
				browser.close();
			} catch (Exception e) {
				log.warn("關閉 browser 失敗：{}", e.getMessage());
			}
		}
		try {
			playwright.close();
		} catch (Exception e) {
			log.warn("關閉 playwright 失敗：{}", e.getMessage());
		}
	}

	/**
	 * 對一筆漫畫資料執行檢查。
	 *
	 * @param manga       要檢查的漫畫
	 * @param withinDays  「最近 N 天內」的閥值
	 * @return 結果
	 */
	public UpdateResult check(MangaInfo manga, int withinDays) {
		UpdateResult result = new UpdateResult(manga);
		Page page = null;
		try {
			page = context.newPage();
			page.setDefaultTimeout(60_000);
			page.setDefaultNavigationTimeout(60_000);
			log.info("→ 連線：{}", manga.getUrl());
			page.navigate(manga.getUrl());

			waitPastCloudflare(page);

			try {
				page.waitForLoadState(LoadState.DOMCONTENTLOADED);
			} catch (Exception ignore) {
				// no-op
			}
			try {
				page.waitForLoadState(LoadState.NETWORKIDLE,
						new Page.WaitForLoadStateOptions().setTimeout(15_000));
			} catch (Exception ignore) {
				// SPA 可能長連線，networkidle 逾時可忽略
			}
			waitForDetailContent(page);
			// 更新檢查維持「新話在前」，不點排序切換（下載仍用 ensureFullChapterListLoaded）
			ensureChapterListForUpdateCheck(page);
			page.waitForTimeout(800);

			log.info("   ✓ 載入完成：{}（title={}）",
					page.url(), safeTitle(page));

			Map<String, Object> data;
			try {
				@SuppressWarnings("unchecked")
				Map<String, Object> d = (Map<String, Object>) page.evaluate(EXTRACTOR_JS);
				data = d;
			} catch (Exception evalEx) {
				log.error("   ✗ 萃取失敗：{}", evalEx.getMessage());
				result.setStatus(UpdateResult.Status.ERROR);
				result.setErrorMessage("頁面萃取失敗：" + evalEx.getMessage());
				return result;
			}

			@SuppressWarnings("unchecked")
			Map<String, Object> debug = (Map<String, Object>) data.get("debug");
			if (debug != null) {
				log.info("   [debug] readsAnchors={} readLikeAnchors={} hasUpdateLabel={} bodyLen={}",
						debug.get("readsAnchors"),
						debug.get("readLikeAnchors"),
						debug.get("hasUpdateTimeInBody"),
						debug.get("bodyTextLen"));
			}

			result.setSiteTitle(stringOrNull(data.get("title")));

			// 頁面頂部「更新时间」區塊（與使用者截圖一致）— 優先作為漫畫整體更新日
			String officialRaw = stringOrNull(data.get("officialUpdateDateText"));
			LocalDate officialDate = parseDate(officialRaw);
			if (officialRaw != null) {
				log.info("   頁面「更新时间」原始字串：{} -> {}", officialRaw, officialDate);
			}
			if (officialDate == null) {
				String fromPw = tryOfficialUpdatePlaywright(page);
				if (fromPw != null) {
					officialRaw = fromPw;
					officialDate = parseDate(officialRaw);
					log.info("   Playwright 後備擷取「更新时间」：{} -> {}", officialRaw, officialDate);
				}
			}

			@SuppressWarnings("unchecked")
			List<Map<String, Object>> rawCandidates =
					(List<Map<String, Object>>) data.getOrDefault("candidates", List.of());

			// 把 JS 抓到的每一個 (章節, 日期文字) 候選都解析成 LocalDate，挑日期最新的
			List<Candidate> candidates = new ArrayList<>();
			for (Map<String, Object> c : rawCandidates) {
				Candidate cand = new Candidate(
						stringOrNull(c.get("chapterTitle")),
						stringOrNull(c.get("chapterUrl")),
						stringOrNull(c.get("dateText")));
				cand.parsedDate = parseDate(cand.dateText);
				candidates.add(cand);
			}

			log.info("   章節候選共 {} 筆：", candidates.size());
			int show = Math.min(candidates.size(), 8);
			for (int i = 0; i < show; i++) {
				Candidate c = candidates.get(i);
				log.info("     [{}] dateText={} -> {} | chapter={}",
						i, c.dateText, c.parsedDate, c.chapterTitle);
			}
			if (candidates.size() > show) {
				log.info("     ...（其他 {} 筆已省略）", candidates.size() - show);
			}

			Candidate best = candidates.stream()
					.filter(c -> c.parsedDate != null)
					.max(java.util.Comparator.comparing(c -> c.parsedDate))
					.orElse(null);

			Candidate newestChapter = pickNewestChapterCandidate(candidates);

			// 優先：官方「更新时间」；否則退回章節列附近推斷出的最大日期
			if (officialDate != null) {
				result.setLatestChapterDate(officialDate);
				result.setRawDateText(officialRaw);
				if (newestChapter != null) {
					result.setLatestChapter(newestChapter.chapterTitle);
					result.setLatestChapterUrl(newestChapter.chapterUrl);
				}
				log.info("   選定（依頁面「更新时间」）：chapter={} / date={} (raw={})",
						result.getLatestChapter(),
						result.getLatestChapterDate(),
						result.getRawDateText());
			} else if (best != null) {
				result.setLatestChapter(best.chapterTitle);
				result.setLatestChapterUrl(best.chapterUrl);
				result.setRawDateText(best.dateText);
				result.setLatestChapterDate(best.parsedDate);
				log.info("   選定（依章節旁日期，取最新）：chapter={} / date={} (raw={})",
						result.getLatestChapter(),
						result.getLatestChapterDate(),
						result.getRawDateText());
			} else if (newestChapter != null) {
				result.setLatestChapter(newestChapter.chapterTitle);
				result.setLatestChapterUrl(newestChapter.chapterUrl);
				result.setRawDateText(newestChapter.dateText);
				log.info("   選定（僅章節，日期未解析）：chapter={} / raw={}",
						result.getLatestChapter(),
						result.getRawDateText());
			} else {
				log.info("   選定：無章節連結與日期");
			}

			if (result.getLatestChapterDate() == null) {
				result.setStatus(UpdateResult.Status.DATE_UNPARSEABLE);
				StringBuilder hint = new StringBuilder();
				if (debug != null) {
					hint.append(" readsAnchors=").append(debug.get("readsAnchors"));
					hint.append(", readLikeAnchors=").append(debug.get("readLikeAnchors"));
					hint.append(", hasUpdateLabel=").append(debug.get("hasUpdateTimeInBody"));
					hint.append(", bodyLen=").append(debug.get("bodyTextLen"));
				}
				result.setErrorMessage("無法取得更新日期或章節連結。" + hint
						+ " 若 bodyLen 很小可能仍在人機驗證頁，請刪除 browser-data 後重跑並手動通過驗證。");
				log.warn("   ✗ 無法解析日期：{}{}", manga.getUrl(), hint);
			} else {
				LocalDate threshold = LocalDate.now().minusDays(withinDays);
				if (!result.getLatestChapterDate().isBefore(threshold)) {
					result.setStatus(UpdateResult.Status.UPDATED_RECENTLY);
					log.info("   ✓ 最近 {} 天內有更新（{}）", withinDays, result.getLatestChapterDate());
				} else {
					result.setStatus(UpdateResult.Status.NO_RECENT_UPDATE);
					log.info("   - 已超過 {} 天未更新（最後一次：{}）", withinDays, result.getLatestChapterDate());
				}
			}

			if (interPageDelayMs > 0 && !headless) {
				page.waitForTimeout(interPageDelayMs);
			}
		} catch (Exception e) {
			log.error("抓取失敗：{}", manga.getUrl(), e);
			result.setStatus(UpdateResult.Status.ERROR);
			result.setErrorMessage(e.getMessage());
		} finally {
			if (page != null && !keepPagesOpen) {
				try {
					page.close();
				} catch (Exception ignore) {
					// no-op
				}
			}
		}
		return result;
	}

	/* ====================================================================== *
	 * 漫畫下載
	 * ====================================================================== */

	/**
	 * 從漫畫詳情頁取得章節列表（新話在前，序號從 1 起算）。
	 */
	public List<ChapterRef> fetchChapterList(String mangaUrl) throws Exception {
		Page page = null;
		try {
			page = openAndNavigate(mangaUrl);
			ensureFullChapterListLoaded(page);
			List<ChapterRef> chapters = extractChapterRefs(page);
			logChapterListStats(chapters, "第一次");

			if (clickChapterSortToggle(page)) {
				page.waitForTimeout(1500);
				scrollFullChapterList(page);
				List<ChapterRef> pass2 = extractChapterRefs(page);
				logChapterListStats(pass2, "排序切換後");
				chapters = mergeChapterLists(chapters, pass2);
			}

			long untitled = chapters.stream()
					.filter(c -> c.title() == null || c.title().isBlank()).count();
			log.info("   章節列表（合併後）：{} 話（無標題 {} 筆）", chapters.size(), untitled);
			if (!chapters.isEmpty() && untitled > chapters.size() / 2) {
				log.warn("   多數章節未取得標題，以關鍵字篩選時可能找不到；請更新程式或回報頁面結構");
			}
			return chapters;
		} finally {
			closePageIfNeeded(page);
		}
	}

	@SuppressWarnings("unchecked")
	private List<ChapterRef> extractChapterRefs(Page page) {
		Map<String, Object> data = (Map<String, Object>) page.evaluate(EXTRACTOR_JS);
		Object debug = data.get("debug");
		if (debug instanceof Map<?, ?> dbg) {
			log.info("   章節萃取：mangaKeys={} chapterListRoot={} scopedMangaread={} documentMangaread={}",
					dbg.get("mangaKeys"), dbg.get("chapterListRoot"),
					dbg.get("scopedMangaread"), dbg.get("documentMangaread"));
		}
		List<Map<String, Object>> raw =
				(List<Map<String, Object>>) data.getOrDefault("candidates", List.of());
		List<ChapterRef> chapters = new ArrayList<>();
		int i = 1;
		for (Map<String, Object> c : raw) {
			String title = stringOrNull(c.get("chapterTitle"));
			String url = stringOrNull(c.get("chapterUrl"));
			if (url != null) {
				chapters.add(new ChapterRef(i++, title, url));
			}
		}
		if (chapters.isEmpty()) {
			logChapterLinkDiagnostics(page);
		}
		return chapters;
	}

	@SuppressWarnings("unchecked")
	private void logChapterLinkDiagnostics(Page page) {
		try {
			Map<String, Object> diag = (Map<String, Object>) page.evaluate("""
					() => {
					  const keys = new Set();
					  try {
					    if (typeof MIP !== 'undefined' && MIP.getData) {
					      const c = MIP.getData('serie_code');
					      if (c != null && String(c).length > 0) keys.add(String(c));
					    }
					  } catch (e) { /* ignore */ }
					  const m = location.pathname.match(/\\/manga\\/([^/?#]+)/);
					  if (m && m[1]) keys.add(m[1]);
					  function belongs(href) {
					    if (keys.size === 0) return true;
					    for (const k of keys) {
					      if (href.includes('/mangaread/' + k + '/')) return true;
					      if (href.includes('/mangaread/' + k + '?')) return true;
					    }
					    return false;
					  }
					  const samples = [];
					  let excluded = 0;
					  let belongsCount = 0;
					  for (const a of document.querySelectorAll('a[href*="mangaread"]')) {
					    const href = a.href || '';
					    if (!belongs(href)) continue;
					    belongsCount++;
					    let inRec = false;
					    try {
					      const rec = a.closest(
					          '[class*="recommend"], [class*="Recommend"], [class*="similar"], ' +
					          '[class*="guess"], [class*="Guess"], aside');
					      if (rec) {
					        const header = rec.querySelector(
					            'h2, h3, h4, [class*="SectionTitle"], [class*="sectionTitle"], [class*="title"]');
					        const label = ((header && (header.innerText || header.textContent)) || '')
					            .replace(/\\s+/g, ' ').trim().slice(0, 120);
					        const aria = (rec.getAttribute && rec.getAttribute('aria-label')) || '';
					        const block = (label + ' ' + aria).trim();
					        if (/你可能也会喜欢|猜你喜欢|相关推荐|推荐阅读|大家在看|更多推荐/i.test(block)) {
					          inRec = true;
					        }
					      }
					    } catch (e) { /* ignore */ }
					    if (inRec) excluded++;
					    if (samples.length < 6) {
					      samples.push({
					        href: href.slice(0, 160),
					        excluded: inRec,
					        text: ((a.innerText || a.textContent || '') + '').replace(/\\s+/g, ' ').trim().slice(0, 50)
					      });
					    }
					  }
					  return {
					    mangaKeys: Array.from(keys),
					    mangareadTotal: document.querySelectorAll('a[href*="mangaread"]').length,
					    belongsTotal: belongsCount,
					    excludedInRecommend: excluded,
					    samples: samples
					  };
					}
					""");
			log.warn("   章節連結診斷：keys={} mangaread={} belongs={} excludedInRecommend={} samples={}",
					diag.get("mangaKeys"), diag.get("mangareadTotal"),
					diag.get("belongsTotal"), diag.get("excludedInRecommend"), diag.get("samples"));
		} catch (Exception e) {
			log.debug("章節診斷失敗：{}", e.getMessage());
		}
	}

	private static List<ChapterRef> mergeChapterLists(List<ChapterRef> first, List<ChapterRef> second) {
		java.util.LinkedHashMap<String, ChapterRef> byUrl = new java.util.LinkedHashMap<>();
		for (ChapterRef c : first) {
			byUrl.put(c.url(), c);
		}
		for (ChapterRef c : second) {
			ChapterRef prev = byUrl.get(c.url());
			if (prev == null) {
				byUrl.put(c.url(), c);
			} else {
				String t1 = prev.title() != null ? prev.title() : "";
				String t2 = c.title() != null ? c.title() : "";
				if (t2.length() > t1.length()) {
					byUrl.put(c.url(), new ChapterRef(prev.indexOneBased(), t2, c.url()));
				}
			}
		}
		List<ChapterRef> merged = new ArrayList<>(byUrl.values());
		int idx = 1;
		List<ChapterRef> out = new ArrayList<>();
		for (ChapterRef c : merged) {
			out.add(new ChapterRef(idx++, c.title(), c.url()));
		}
		return out;
	}

	private void logChapterListStats(List<ChapterRef> chapters, String passLabel) {
		if (chapters.isEmpty()) {
			log.info("   {}：0 話", passLabel);
			return;
		}
		int minEp = Integer.MAX_VALUE;
		int maxEp = Integer.MIN_VALUE;
		for (ChapterRef c : chapters) {
			Integer ep = parseEpisodeFromTitle(c.title());
			if (ep != null) {
				minEp = Math.min(minEp, ep);
				maxEp = Math.max(maxEp, ep);
			}
		}
		if (minEp != Integer.MAX_VALUE) {
			log.info("   {}：{} 話，話數約第 {}–{} 话；首筆「{}」",
					passLabel, chapters.size(), minEp, maxEp, chapters.get(0).title());
		} else {
			log.info("   {}：{} 話", passLabel, chapters.size());
		}
	}

	private static Integer parseEpisodeFromTitle(String title) {
		if (title == null) {
			return null;
		}
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("第\\s*([0-9０-９]+)\\s*[话話]").matcher(title);
		if (!m.find()) {
			return null;
		}
		StringBuilder sb = new StringBuilder();
		for (char ch : m.group(1).toCharArray()) {
			if (ch >= '０' && ch <= '９') {
				sb.append((char) ('0' + (ch - '０')));
			} else {
				sb.append(ch);
			}
		}
		try {
			return Integer.parseInt(sb.toString());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static boolean isUsableChapterTitle(String title) {
		if (title == null || title.isBlank()) {
			return false;
		}
		if (title.contains("共") && title.contains("章节")) {
			return false;
		}
		if (title.contains("显示全部") || title.contains("顯示全部") || title.contains("给本王")) {
			return false;
		}
		return parseEpisodeFromTitle(title) != null;
	}

	/** 從候選中選最新一話：優先取標題話數最大者，否則取列表第一筆（預期為新話在前）。 */
	private static Candidate pickNewestChapterCandidate(List<Candidate> candidates) {
		Candidate byEpisode = null;
		int maxEp = -1;
		for (Candidate c : candidates) {
			if (!isUsableChapterTitle(c.chapterTitle)) {
				continue;
			}
			Integer ep = parseEpisodeFromTitle(c.chapterTitle);
			if (ep != null && ep > maxEp) {
				maxEp = ep;
				byEpisode = c;
			}
		}
		if (byEpisode != null) {
			return byEpisode;
		}
		return candidates.stream()
				.filter(c -> isUsableChapterTitle(c.chapterTitle))
				.findFirst()
				.orElse(null);
	}

	/**
	 * 下載單一話的所有圖片到 {@code outputDir}。
	 *
	 * @return 已寫入磁碟的檔案路徑
	 */
	/** 僅合併已下載的章節資料夾（可修復 AVIF 偽裝成 jpg 的舊檔）。 */
	public void mergeChapterDirectory(Path chapterDir, VerticalChapterMerger.MergeSettings settings)
			throws Exception {
		if (!settings.enabled()) {
			return;
		}
		Page page = null;
		try {
			page = context.newPage();
			page.navigate("about:blank");
			List<Path> merged = VerticalChapterMerger.mergeIfEnabled(chapterDir, settings, page);
			if (merged.isEmpty() || settings.deletePartsAfterMerge()) {
				return;
			}
			try {
				VerticalChapterMerger.convertSlicesToJpeg(
						chapterDir, settings.mergedBaseName(), page, settings.jpegQuality());
			} catch (Exception e) {
				log.error("   切片轉 JPG 失敗（長圖已保留）：{}", e.getMessage());
				log.debug("切片轉檔詳情", e);
			}
		} finally {
			closePageIfNeeded(page);
		}
	}

	public List<Path> downloadChapter(String chapterUrl, Path outputDir,
			int imageDelayMs, int delayJitterMs, boolean humanLikeScroll) throws Exception {
		Files.createDirectories(outputDir);
		Map<String, byte[]> capturedFromBrowser = new ConcurrentHashMap<>();
		Page page = null;
		try {
			page = context.newPage();
			page.setDefaultTimeout(60_000);
			page.setDefaultNavigationTimeout(60_000);
			attachImageResponseCapture(page, capturedFromBrowser);

			log.info("→ 連線：{}", chapterUrl);
			page.navigate(chapterUrl);
			waitPastCloudflare(page);
			waitPageReady(page);

			if (isCaptchaTitle(safeTitle(page))) {
				throw new IllegalStateException("章節頁仍為人機驗證，請先完成 Cloudflare 驗證後重試");
			}
			scrollForLazyImages(page);
			waitPageReady(page);
			DownloadPace.pause(page, humanLikeScroll ? 1500 : 800, delayJitterMs);

			@SuppressWarnings("unchecked")
			List<String> imageUrls = (List<String>) page.evaluate(CHAPTER_IMAGES_JS);
			if (imageUrls == null || imageUrls.isEmpty()) {
				log.warn("   未找到漫畫圖片：{}", chapterUrl);
				return List.of();
			}
			log.info("   找到 {} 張圖片（瀏覽器已攔截 {} 筆 CDN 回應，humanLikeScroll={}）",
					imageUrls.size(), capturedFromBrowser.size(), humanLikeScroll);
			log.info("   開始寫入磁碟（共 {} 張，請稍候）…", imageUrls.size());

			APIRequestContext request = context.request();
			List<Path> saved = new ArrayList<>();
			int digits = String.valueOf(imageUrls.size()).length();
			String fmt = "%0" + Math.max(3, digits) + "d";
			int fail403 = 0;
			int progressStep = Math.max(10, imageUrls.size() / 20);
			int readingEvery = 6 + java.util.concurrent.ThreadLocalRandom.current().nextInt(5);

			for (int i = 0; i < imageUrls.size(); i++) {
				String imgUrl = imageUrls.get(i);
				if (humanLikeScroll) {
					try {
						page.evaluate("""
								(i) => {
								  const imgs = document.querySelectorAll('img');
								  // best-effort: scroll roughly by index among manga images
								  const candidates = Array.from(imgs).filter(img => {
								    const s = img.currentSrc || img.src || '';
								    return s.includes('http') && img.naturalWidth > 100;
								  });
								  const el = candidates[i] || imgs[i];
								  if (el) el.scrollIntoView({ block: 'center', behavior: 'instant' });
								}
								""", i);
						DownloadPace.pause(page, Math.max(200, imageDelayMs / 3), delayJitterMs / 2);
					} catch (Exception ignore) { }
				}

				String ext = guessExtension(imgUrl);
				Path dest = outputDir.resolve(String.format(fmt, i + 1) + ext);

				DownloadOutcome outcome = saveImage(
						page, request, capturedFromBrowser, imgUrl, dest, chapterUrl);
				if (outcome.success) {
					saved.add(dest);
				} else {
					if (outcome.httpStatus == 403) {
						fail403++;
					}
					log.warn("   下載失敗（{}）：{}", outcome.httpStatus > 0 ? outcome.httpStatus : "err", imgUrl);
				}
				int done = i + 1;
				if (done == imageUrls.size() || done % progressStep == 0) {
					log.info("   進度 {}/{}（已成功 {} 張）", done, imageUrls.size(), saved.size());
				}
				if (i < imageUrls.size() - 1) {
					DownloadPace.pause(page, imageDelayMs, delayJitterMs);
					DownloadPace.pausePageExtra(page, DownloadPace.readingPauseMs(done, readingEvery));
				}
			}
			if (fail403 > 0 && saved.isEmpty()) {
				log.error("   全部圖片皆 403：請先執行 check.bat 並在瀏覽器完成驗證，勿使用 --headless");
			}
			log.info("   話數下載完成：{}/{} 張 → {}", saved.size(), imageUrls.size(), outputDir);
			return saved;
		} finally {
			closePageIfNeeded(page);
		}
	}

	private enum DownloadMethod {
		BROWSER_CAPTURE, PAGE_FETCH, HTTP
	}

	private record DownloadOutcome(boolean success, DownloadMethod method, int httpStatus) {
	}

	private void attachImageResponseCapture(Page page, Map<String, byte[]> sink) {
		page.onResponse(response -> {
			try {
				if (!isMangaImageUrl(response.url())) {
					return;
				}
				if (response.status() != 200) {
					return;
				}
				String ct = response.headers().get("content-type");
				if (ct != null && !ct.toLowerCase().startsWith("image/")) {
					return;
				}
				byte[] body = response.body();
				if (body == null || body.length == 0) {
					return;
				}
				putCaptured(sink, response.url(), body);
			} catch (Exception e) {
				log.trace("攔截圖片回應略過：{}", e.getMessage());
			}
		});
	}

	private static void putCaptured(Map<String, byte[]> sink, String url, byte[] body) {
		sink.put(url, body);
		String key = urlWithoutQuery(url);
		if (!key.equals(url)) {
			sink.put(key, body);
		}
	}

	private static byte[] lookupCaptured(Map<String, byte[]> sink, String url) {
		byte[] body = sink.get(url);
		if (body != null) {
			return body;
		}
		return sink.get(urlWithoutQuery(url));
	}

	private DownloadOutcome saveImage(
			Page page,
			APIRequestContext request,
			Map<String, byte[]> captured,
			String imageUrl,
			Path dest,
			String referer) {
		try {
			byte[] fromBrowser = lookupCaptured(captured, imageUrl);
			if (fromBrowser != null) {
				byte[] toWrite = MangaImageBytes.isJpeg(fromBrowser)
						? fromBrowser
						: MangaImageBytes.toJpegViaBrowser(page, fromBrowser);
				Files.write(dest, toWrite);
				return new DownloadOutcome(true, DownloadMethod.BROWSER_CAPTURE, 200);
			}
			DownloadOutcome fetch = downloadViaPageFetch(page, imageUrl, dest);
			if (fetch.success) {
				return fetch;
			}
			return downloadToFile(page, request, imageUrl, dest, referer);
		} catch (Exception e) {
			log.warn("   寫入檔案失敗 {}：{}", dest, e.getMessage());
			return new DownloadOutcome(false, DownloadMethod.HTTP, 0);
		}
	}

	@SuppressWarnings("unchecked")
	private DownloadOutcome downloadViaPageFetch(Page page, String imageUrl, Path dest) {
		try {
			Object raw = page.evaluate(
					"""
							async (url) => {
							  try {
							    const r = await fetch(url, {
							      credentials: 'include',
							      referrer: document.location.href,
							      mode: 'cors'
							    });
							    if (!r.ok) return { ok: false, status: r.status };
							    const ab = await r.arrayBuffer();
							    return { ok: true, status: r.status, data: Array.from(new Uint8Array(ab)) };
							  } catch (e) {
							    return { ok: false, status: 0, error: String(e) };
							  }
							}
							""",
					imageUrl);
			if (!(raw instanceof Map<?, ?> map)) {
				return new DownloadOutcome(false, DownloadMethod.PAGE_FETCH, 0);
			}
			Object ok = map.get("ok");
			if (!Boolean.TRUE.equals(ok)) {
				Object status = map.get("status");
				int code = status instanceof Number n ? n.intValue() : 0;
				return new DownloadOutcome(false, DownloadMethod.PAGE_FETCH, code);
			}
			Object data = map.get("data");
			if (!(data instanceof List<?> list) || list.isEmpty()) {
				return new DownloadOutcome(false, DownloadMethod.PAGE_FETCH, 0);
			}
			byte[] bytes = new byte[list.size()];
			for (int i = 0; i < list.size(); i++) {
				Object n = list.get(i);
				bytes[i] = (byte) (n instanceof Number num ? num.intValue() : 0);
			}
			if (!MangaImageBytes.isJpeg(bytes)) {
				bytes = MangaImageBytes.toJpegViaBrowser(page, bytes);
			}
			Files.write(dest, bytes);
			return new DownloadOutcome(true, DownloadMethod.PAGE_FETCH, 200);
		} catch (Exception e) {
			log.debug("   page.fetch 失敗 {}：{}", imageUrl, e.getMessage());
			return new DownloadOutcome(false, DownloadMethod.PAGE_FETCH, 0);
		}
	}

	private void waitPageReady(Page page) {
		try {
			page.waitForLoadState(LoadState.DOMCONTENTLOADED);
		} catch (Exception ignore) {
			// no-op
		}
		try {
			page.waitForLoadState(LoadState.NETWORKIDLE,
					new Page.WaitForLoadStateOptions().setTimeout(20_000));
		} catch (Exception ignore) {
			// no-op
		}
		page.waitForTimeout(800);
	}

	private static boolean isMangaImageUrl(String url) {
		if (url == null || url.isBlank()) {
			return false;
		}
		String u = url.toLowerCase();
		return u.contains("ruicdn.happymh.com")
				|| (u.contains("happymh.com") && u.matches(".*\\.(jpe?g|png|webp|gif)(\\?.*)?$"));
	}

	private static String urlWithoutQuery(String url) {
		int q = url.indexOf('?');
		return q > 0 ? url.substring(0, q) : url;
	}

	private Page openAndNavigate(String url) {
		Page page = context.newPage();
		page.setDefaultTimeout(60_000);
		page.setDefaultNavigationTimeout(60_000);
		log.info("→ 連線：{}", url);
		page.navigate(url);
		waitPastCloudflare(page);
		try {
			page.waitForLoadState(LoadState.DOMCONTENTLOADED);
		} catch (Exception ignore) {
			// no-op
		}
		try {
			page.waitForLoadState(LoadState.NETWORKIDLE,
					new Page.WaitForLoadStateOptions().setTimeout(15_000));
		} catch (Exception ignore) {
			// no-op
		}
		page.waitForTimeout(1500);
		return page;
	}

	private void closePageIfNeeded(Page page) {
		if (page != null && !keepPagesOpen) {
			try {
				page.close();
			} catch (Exception ignore) {
				// no-op
			}
		}
	}

	/**
	 * 更新檢查用：展開並捲動章節列表，但不切換排序（維持網站預設「新話在前」）。
	 * 下載流程請使用 {@link #ensureFullChapterListLoaded}。
	 */
	private void ensureChapterListForUpdateCheck(Page page) {
		waitForDetailContent(page);
		page.waitForTimeout(400);
		clickExpandAllChaptersButton(page);
		page.waitForTimeout(1200);
		scrollFullChapterList(page);
		try {
			page.evaluate("() => window.scrollTo(0, 0)");
			page.waitForTimeout(300);
		} catch (Exception ignore) {
			// no-op
		}
	}

	/**
	 * 詳情頁章節常為折疊或虛擬列表；happymh 需先點「显示全部章节」等按鈕才會掛上完整列表與標題。
	 */
	private void ensureFullChapterListLoaded(Page page) {
		waitForDetailContent(page);
		page.waitForTimeout(400);
		clickExpandAllChaptersButton(page);
		page.waitForTimeout(1200);
		clickChapterSortToggle(page);
		page.waitForTimeout(1500);
		scrollFullChapterList(page);
		try {
			page.evaluate("() => window.scrollTo(0, 0)");
			page.waitForTimeout(300);
		} catch (Exception ignore) {
			// no-op
		}
	}

	/** 章節虛擬列表：先回到列表頂端，再逐步往下捲以載入更多 DOM。 */
	private void scrollFullChapterList(Page page) {
		try {
			page.evaluate(CHAPTER_LIST_SCROLL_TO_TOP_JS);
			page.waitForTimeout(400);
		} catch (Exception ignore) {
			// no-op
		}
		int lastCount = -1;
		int unchangedRounds = 0;
		for (int round = 0; round < 120; round++) {
			Object raw = page.evaluate(CHAPTER_LIST_COUNT_JS);
			int count = raw instanceof Number ? ((Number) raw).intValue() : 0;
			if (count == lastCount) {
				unchangedRounds++;
				if (unchangedRounds >= 6 && round > 12) {
					log.info("   本章節列表連結載入穩定（約 {} 個 mangaread 錨點）", count);
					break;
				}
			} else {
				unchangedRounds = 0;
				lastCount = count;
			}
			try {
				page.evaluate(CHAPTER_LIST_SCROLL_JS);
			} catch (Exception ignore) {
				// no-op
			}
			page.waitForTimeout(280);
		}
	}

	/**
	 * happymh 詳情頁：預設只顯示少量章節，需點「给本王显示全部章节」等才載入完整列表（否則關鍵字／all 都會缺話）。
	 */
	private void clickExpandAllChaptersButton(Page page) {
		boolean clicked = false;
		String[] playwrightSelectors = {
				"[class*='chapterButton-moreButton']",
				"[class*='moreButton']",
				"text=/显示全部章节/",
				"text=/顯示全部章節/",
				"text=/全部章节/",
				"text=/全部章節/",
				"role=button >> text=/显示全部/",
		};
		for (String sel : playwrightSelectors) {
			try {
				Locator loc = page.locator(sel);
				if (loc.count() == 0) {
					continue;
				}
				Locator first = loc.first();
				first.scrollIntoViewIfNeeded();
				first.click(new Locator.ClickOptions().setTimeout(8000));
				String label = first.innerText();
				log.info("   已點擊展開全部章節：{}", truncate(label, 60));
				clicked = true;
				break;
			} catch (Exception e) {
				log.trace("展開按鈕選取器 {}：{}", sel, e.getMessage());
			}
		}
		if (!clicked) {
			try {
				Object ok = page.evaluate("""
						async () => {
						  const delay = ms => new Promise(r => setTimeout(r, ms));
						  const patterns = [
						    /显示全部章节/i, /顯示全部章節/i, /全部章节/i, /全部章節/i,
						    /显示全部/i, /查看更多章节/i, /更多章节/i
						  ];
						  const candidates = document.querySelectorAll(
						    '[class*=\"chapterButton-moreButton\"], [class*=\"moreButton\"], ' +
						    '[role=\"button\"], button, a, div, span'
						  );
						  for (const el of candidates) {
						    const t = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
						    if (!t || t.length > 120) continue;
						    if (!patterns.some(p => p.test(t))) continue;
						    try {
						      el.scrollIntoView({ block: 'center' });
						      el.click();
						      await delay(800);
						      return { ok: true, text: t.slice(0, 80) };
						    } catch (e) { /* ignore */ }
						  }
						  return { ok: false };
						}
						""");
				if (ok instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("ok"))) {
					log.info("   已點擊展開全部章節（JS）：{}", map.get("text"));
					clicked = true;
				}
			} catch (Exception e) {
				log.debug("JS 展開章節按鈕失敗：{}", e.getMessage());
			}
		}
		if (!clicked) {
			log.warn("   未找到「显示全部章节」按鈕；若章節不全請在瀏覽器視窗手動點一下該按鈕後重試");
		}
	}

	/**
	 * happymh 詳情頁：預設新話在前，虛擬列表常只掛載一段話數；點「点我改变排序」後才會露出第 1、2 话等。
	 *
	 * @return 是否成功點擊
	 */
	private boolean clickChapterSortToggle(Page page) {
		String[] playwrightSelectors = {
				"text=/点我改变排序/",
				"text=/點我改變排序/",
				"text=/改变排序/",
				"text=/改變排序/",
				"[class*='ListItemText-secondary']:has-text('排序')",
				"p:has-text('改变排序')",
		};
		for (String sel : playwrightSelectors) {
			try {
				Locator loc = page.locator(sel);
				if (loc.count() == 0) {
					continue;
				}
				Locator first = loc.first();
				first.scrollIntoViewIfNeeded();
				first.click(new Locator.ClickOptions().setTimeout(8000));
				log.info("   已點擊改變排序：{}", truncate(first.innerText(), 60));
				return true;
			} catch (Exception e) {
				log.trace("排序按鈕選取器 {}：{}", sel, e.getMessage());
			}
		}
		try {
			Object ok = page.evaluate("""
					async () => {
					  const delay = ms => new Promise(r => setTimeout(r, ms));
					  const patterns = [/点我改变排序/i, /點我改變排序/i, /改变排序/i, /改變排序/i];
					  const candidates = document.querySelectorAll(
					    '[class*="ListItemText-secondary"], p, span, [role="button"], button');
					  for (const el of candidates) {
					    const t = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
					    if (!t || t.length > 40) continue;
					    if (!patterns.some(p => p.test(t))) continue;
					    try {
					      el.scrollIntoView({ block: 'center' });
					      el.click();
					      await delay(800);
					      return { ok: true, text: t };
					    } catch (e) { /* ignore */ }
					  }
					  return { ok: false };
					}
					""");
			if (ok instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("ok"))) {
				log.info("   已點擊改變排序（JS）：{}", map.get("text"));
				return true;
			}
		} catch (Exception e) {
			log.debug("JS 改變排序失敗：{}", e.getMessage());
		}
		log.warn("   未找到「点我改变排序」；若缺少早期話數請在瀏覽器手動點一下後重試");
		return false;
	}

	private static String truncate(String s, int max) {
		if (s == null) {
			return "";
		}
		String t = s.replaceAll("\\s+", " ").trim();
		return t.length() <= max ? t : t.substring(0, max) + "…";
	}

	private void scrollForLazyImages(Page page) {
		try {
			page.evaluate("""
					async () => {
					  const delay = ms => new Promise(r => setTimeout(r, ms));
					  const step = Math.max(300, Math.floor(window.innerHeight * 0.8));
					  let y = 0;
					  const max = Math.max(document.body.scrollHeight, document.documentElement.scrollHeight);
					  while (y < max) {
					    window.scrollTo(0, y);
					    await delay(400);
					    y += step;
					  }
					  window.scrollTo(0, 0);
					  await delay(500);
					}
					""");
			page.waitForTimeout(1000);
		} catch (Exception e) {
			log.warn("   滾動載入圖片時發生錯誤：{}", e.getMessage());
		}
	}

	private DownloadOutcome downloadToFile(
			Page page, APIRequestContext request, String imageUrl, Path dest, String referer) {
		try {
			RequestOptions opts = RequestOptions.create()
					.setHeader("User-Agent", DEFAULT_UA)
					.setHeader("Referer", referer)
					.setHeader("Origin", "https://m.happymh.com")
					.setHeader("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
					.setHeader("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
					.setHeader("Sec-Fetch-Dest", "image")
					.setHeader("Sec-Fetch-Mode", "no-cors")
					.setHeader("Sec-Fetch-Site", "same-site");
			APIResponse resp = request.get(imageUrl, opts);
			if (!resp.ok()) {
				return new DownloadOutcome(false, DownloadMethod.HTTP, resp.status());
			}
			byte[] body = resp.body();
			if (!MangaImageBytes.isJpeg(body)) {
				body = MangaImageBytes.toJpegViaBrowser(page, body);
			}
			Files.write(dest, body);
			return new DownloadOutcome(true, DownloadMethod.HTTP, resp.status());
		} catch (Exception e) {
			log.debug("   HTTP 下載錯誤 {}：{}", imageUrl, e.getMessage());
			return new DownloadOutcome(false, DownloadMethod.HTTP, 0);
		}
	}

	private static boolean isCaptchaTitle(String title) {
		if (title == null) {
			return false;
		}
		return title.contains("人机验证") || title.contains("人機驗證")
				|| title.contains("CAPTCHA") || title.contains("验证");
	}

	private static String guessExtension(String url) {
		String lower = url.toLowerCase();
		if (lower.contains(".png")) {
			return ".png";
		}
		if (lower.contains(".webp")) {
			return ".webp";
		}
		if (lower.contains(".gif")) {
			return ".gif";
		}
		return ".jpg";
	}

	private static final String CHAPTER_IMAGES_JS = """
			() => {
			  function pickSrc(img) {
			    return img.currentSrc || img.src || img.getAttribute('data-src') || img.getAttribute('data-original') || '';
			  }
			  function isMangaImg(img, src) {
			    const id = (img.id || '');
			    if (src.includes('ruicdn.happymh.com')) return true;
			    if (id.startsWith('scan')) return true;
			    if (src.includes('happymh.com') && /\\.(jpe?g|png|webp|gif)(\\?|$)/i.test(src)) return true;
			    return false;
			  }
			  const items = [];
			  const seen = new Set();
			  for (const img of document.querySelectorAll('img')) {
			    const src = pickSrc(img);
			    if (!src || seen.has(src)) continue;
			    if (!isMangaImg(img, src)) continue;
			    seen.add(src);
			    const id = img.id || '';
			    items.push({ src, id, order: id.startsWith('scan') ? id : src });
			  }
			  items.sort((a, b) => a.order.localeCompare(b.order, undefined, { numeric: true }));
			  return items.map(x => x.src);
			}
			""";

	/** 若有 Cloudflare 挑戰畫面則等到通過為止。 */
	private void waitPastCloudflare(Page page) {
		try {
			page.waitForLoadState(LoadState.DOMCONTENTLOADED);
		} catch (Exception ignore) {
			// no-op
		}

		if (!isCloudflareChallenge(page)) {
			return;
		}

		if (headless) {
			log.warn("   偵測到 Cloudflare 人機驗證但目前為 headless 模式，"
					+ "建議改用 headless=false 至少先解過一次。");
		} else {
			log.warn("   偵測到 Cloudflare 人機驗證，請在瀏覽器視窗中完成驗證 "
					+ "(最多等待 {} 秒) ...", CF_WAIT_SECONDS);
		}

		long until = System.currentTimeMillis() + CF_WAIT_SECONDS * 1000L;
		while (System.currentTimeMillis() < until) {
			page.waitForTimeout(2000);
			if (!isCloudflareChallenge(page)) {
				log.info("   ✓ Cloudflare 已通過");
				return;
			}
		}
		log.warn("   等待 Cloudflare 通過逾時，仍嘗試解析現有頁面。");
	}

	/**
	 * 等詳情頁主要內容出現（SPA 常晚於 DOMContentLoaded）。
	 */
	private void waitForDetailContent(Page page) {
		String combined = "a[href*='/reads/'], a[href*='reads/'], a[href*='read'], "
				+ "h1, [class*='chapter'], [class*='Chapter'], [class*='manga']";
		try {
			page.waitForSelector(combined, new Page.WaitForSelectorOptions().setTimeout(25_000));
		} catch (Exception e) {
			log.warn("   等待詳情頁元素逾時（仍繼續萃取）：{}", e.getMessage());
		}
	}

	/**
	 * 用 Playwright 定位「更新时间」標籤，再從父層 innerText 抽日期（JS 抓不到時的後備）。
	 */
	private static String tryOfficialUpdatePlaywright(Page page) {
		try {
			Locator labs = page.locator("text=/更新时间|更新時間/");
			if (labs.count() == 0) {
				return null;
			}
			Object block = labs.first().evaluate(
					"node => {\n"
							+ "  let n = node;\n"
							+ "  for (let i = 0; i < 10 && n; i++) {\n"
							+ "    const t = (n.innerText || '').replace(/\\s+/g, ' ').trim();\n"
							+ "    if (t.length >= 6) return t;\n"
							+ "    n = n.parentElement;\n"
							+ "  }\n"
							+ "  return (node.innerText || '').replace(/\\s+/g, ' ').trim();\n"
							+ "}");
			if (block == null) {
				return null;
			}
			String s = block.toString();
			for (String key : new String[] { "更新时间", "更新時間" }) {
				int idx = s.indexOf(key);
				if (idx < 0) {
					continue;
				}
				String tail = s.substring(idx + key.length()).trim();
				Matcher m = Pattern.compile(
						"(\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}|\\d{1,2}[-/.月]\\d{1,2})")
						.matcher(tail);
				if (m.find()) {
					return m.group(1).replace('年', '-').replace('月', '-').replace('.', '-');
				}
			}
			Matcher m2 = Pattern.compile("(\\d{1,2})[-/.月](\\d{1,2})").matcher(s);
			if (m2.find()) {
				return m2.group(1) + "-" + m2.group(2);
			}
		} catch (Exception ignore) {
			// no-op
		}
		return null;
	}

	/** 是否還停留在 Cloudflare 挑戰畫面 / Turnstile。 */
	private boolean isCloudflareChallenge(Page page) {
		String title = safeTitle(page);
		if (title != null) {
			String t = title.toLowerCase();
			if (title.contains("人机验证") || title.contains("人機驗證")
					|| t.contains("just a moment")
					|| t.contains("attention required")
					|| t.contains("verifying you are human")) {
				return true;
			}
		}
		String url = page.url();
		if (url != null && url.contains("__cf_chl_")) {
			return true;
		}
		try {
			if (page.locator("iframe[src*='challenges.cloudflare.com']").count() > 0
					|| page.locator("#challenge-form, #challenge-running").count() > 0) {
				return true;
			}
		} catch (Exception ignore) {
			// no-op
		}
		return false;
	}

	/** 一個 (章節, 日期文字) 候選。 */
	private static class Candidate {
		final String chapterTitle;
		final String chapterUrl;
		final String dateText;
		LocalDate parsedDate;

		Candidate(String chapterTitle, String chapterUrl, String dateText) {
			this.chapterTitle = chapterTitle;
			this.chapterUrl = chapterUrl;
			this.dateText = dateText;
		}
	}

	private static String safeTitle(Page page) {
		try {
			return page.title();
		} catch (Exception e) {
			return null;
		}
	}

	private static String stringOrNull(Object v) {
		if (v == null) {
			return null;
		}
		String s = v.toString().trim();
		return s.isEmpty() ? null : s;
	}

	/* ====================================================================== *
	 * 日期解析
	 * ====================================================================== */

	private static final Pattern P_YMD =
			Pattern.compile("(\\d{4})[-/\\.年](\\d{1,2})[-/\\.月](\\d{1,2})");
	private static final Pattern P_MD =
			Pattern.compile("(?<![0-9])(\\d{1,2})[-/\\.月](\\d{1,2})");
	private static final Pattern P_N_DAYS_AGO =
			Pattern.compile("(\\d+)\\s*(?:天前|day(?:s)?\\s*ago|d\\s*ago)");
	private static final Pattern P_N_HOURS_AGO =
			Pattern.compile("(\\d+)\\s*(?:小時前|小时前|hour(?:s)?\\s*ago|h\\s*ago)");
	private static final Pattern P_N_MIN_AGO =
			Pattern.compile("(\\d+)\\s*(?:分鐘前|分钟前|min(?:ute)?(?:s)?\\s*ago)");

	/**
	 * 將頁面抓到的原始日期字串轉成 LocalDate。
	 * 支援：2026-05-13、2026/5/13、2026年5月13日、5-13、今天、昨天、前天、N 天前、N 小時前 ...
	 */
	static LocalDate parseDate(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String s = raw.trim();
		LocalDate today = LocalDate.now();

		if (s.contains("剛剛") || s.contains("刚刚")) {
			return today;
		}
		if (s.contains("今天") || s.equalsIgnoreCase("today")) {
			return today;
		}
		if (s.contains("昨天") || s.equalsIgnoreCase("yesterday")) {
			return today.minusDays(1);
		}
		if (s.contains("前天")) {
			return today.minusDays(2);
		}

		Matcher m;

		m = P_N_MIN_AGO.matcher(s);
		if (m.find()) {
			return today;
		}
		m = P_N_HOURS_AGO.matcher(s);
		if (m.find()) {
			int hours = Integer.parseInt(m.group(1));
			return today.minusDays(hours / 24);
		}
		m = P_N_DAYS_AGO.matcher(s);
		if (m.find()) {
			return today.minusDays(Integer.parseInt(m.group(1)));
		}

		m = P_YMD.matcher(s);
		if (m.find()) {
			try {
				return LocalDate.parse(
						String.format("%04d-%02d-%02d",
								Integer.parseInt(m.group(1)),
								Integer.parseInt(m.group(2)),
								Integer.parseInt(m.group(3))),
						DateTimeFormatter.ISO_LOCAL_DATE);
			} catch (Exception ignore) {
				// no-op
			}
		}

		m = P_MD.matcher(s);
		if (m.find()) {
			try {
				int month = Integer.parseInt(m.group(1));
				int day = Integer.parseInt(m.group(2));
				LocalDate candidate = LocalDate.of(today.getYear(), month, day);
				if (candidate.isAfter(today)) {
					candidate = candidate.minusYears(1);
				}
				return candidate;
			} catch (Exception ignore) {
				// no-op
			}
		}

		return null;
	}

	/** 只統計當前漫畫的 mangaread 連結（排除「你可能也会喜欢」等區塊）。 */
	private static final String CHAPTER_LIST_COUNT_JS = """
			() => {
			  function getMangaKeys() {
			    const keys = new Set();
			    try {
			      if (typeof MIP !== 'undefined' && MIP.getData) {
			        const c = MIP.getData('serie_code');
			        if (c != null && String(c).length > 0) keys.add(String(c));
			      }
			    } catch (e) { /* ignore */ }
			    const m = location.pathname.match(/\\/manga\\/([^/?#]+)/);
			    if (m && m[1]) keys.add(m[1]);
			    return keys;
			  }
			  function belongs(href, keys) {
			    if (keys.size === 0) return true;
			    for (const k of keys) {
			      if (href.includes('/mangaread/' + k + '/')) return true;
			    }
			    return false;
			  }
			  const keys = getMangaKeys();
			  let n = 0;
			  for (const a of document.querySelectorAll('a[href*="mangaread"]')) {
			    if (belongs(a.href, keys)) n++;
			  }
			  return n;
			}
			""";

	private static final String CHAPTER_LIST_SCROLL_TO_TOP_JS = """
			() => {
			  function findChapterListRoot() {
			    const more = document.querySelector('[class*="chapterButton-moreButton"]');
			    if (more) {
			      let el = more.parentElement;
			      for (let i = 0; i < 18 && el; i++) {
			        if (el.querySelectorAll('[class*="ListItemText-primary"]').length >= 2) return el;
			        el = el.parentElement;
			      }
			    }
			    return null;
			  }
			  function scrollableOf(el) {
			    let p = el;
			    for (let i = 0; i < 22 && p; i++) {
			      const st = window.getComputedStyle(p);
			      const oy = st.overflowY;
			      if ((oy === 'auto' || oy === 'scroll') && p.scrollHeight > p.clientHeight + 40) return p;
			      p = p.parentElement;
			    }
			    return null;
			  }
			  const root = findChapterListRoot();
			  const box = root ? scrollableOf(root) : null;
			  if (box) {
			    box.scrollTop = 0;
			  } else {
			    window.scrollTo(0, 0);
			  }
			}
			""";

	private static final String CHAPTER_LIST_SCROLL_JS = """
			() => {
			  function findChapterListRoot() {
			    const more = document.querySelector('[class*="chapterButton-moreButton"]');
			    if (more) {
			      let el = more.parentElement;
			      for (let i = 0; i < 18 && el; i++) {
			        if (el.querySelectorAll('[class*="ListItemText-primary"]').length >= 2) return el;
			        el = el.parentElement;
			      }
			    }
			    return null;
			  }
			  function scrollableOf(el) {
			    let p = el;
			    for (let i = 0; i < 22 && p; i++) {
			      const st = window.getComputedStyle(p);
			      const oy = st.overflowY;
			      if ((oy === 'auto' || oy === 'scroll') && p.scrollHeight > p.clientHeight + 40) return p;
			      p = p.parentElement;
			    }
			    return null;
			  }
			  const root = findChapterListRoot();
			  const box = root ? scrollableOf(root) : null;
			  if (box) {
			    box.scrollTop = Math.min(box.scrollTop + box.clientHeight * 0.9, box.scrollHeight);
			  } else {
			    const h = Math.max(
			      document.body ? document.body.scrollHeight : 0,
			      document.documentElement ? document.documentElement.scrollHeight : 0);
			    window.scrollTo(0, h);
			  }
			}
			""";

	/**
	 * 在頁面中萃取資料。
	 *
	 * <p>優先從詳情頁「更新时间／更新時間」區塊讀取官方更新日（例如 05-13），
	 * 與使用者在手機版看到的資訊一致。
	 *
	 * <p>另列出所有指向 /reads/ 的章節連結，對每一個連結往上找附近的日期文字作為候選；
	 * 若頁面沒有官方更新日，Java 會從候選中挑「日期最新」的一筆。
	 */
	private static final String EXTRACTOR_JS = """
			() => {
			  function normalizeZW(s) {
			    return (s || '').replace(/[\\u200B-\\u200D\\uFEFF]/g, '');
			  }

			  // ---------- 官方「更新时间」----------
			  function extractOfficialUpdateDateText() {
			    let raw = (document.body && document.body.innerText) ? document.body.innerText : '';
			    if (!raw && document.documentElement) {
			      raw = document.documentElement.innerText || '';
			    }
			    let compact = normalizeZW(raw).replace(/\\r?\\n/g, ' ').replace(/\\s+/g, ' ');
			    const patterns = [
			      /(更新时间|更新時間)\\s*[:：]?\\s*((\\d{4})[-\\/\\.年](\\d{1,2})[-\\/\\.月](\\d{1,2}))\\b/,
			      /(更新时间|更新時間)\\s*[:：]?\\s*((\\d{1,2})[-\\/\\.月](\\d{1,2}))\\b/,
			      /(更新时间|更新時間)[^\\d]{0,40}?((\\d{4})[-\\/\\.](\\d{1,2})[-\\/\\.](\\d{1,2}))\\b/,
			      /(更新时间|更新時間)[^\\d]{0,40}?((\\d{1,2})[-\\/\\.月](\\d{1,2}))\\b/
			    ];
			    for (const re of patterns) {
			      const m = compact.match(re);
			      if (m && m[2]) return m[2].trim();
			    }
			    const labels = ['更新时间', '更新時間'];
			    const all = document.querySelectorAll('div, span, p, li, td, th, label, strong, b, em, i, h2, h3, h4');
			    for (const el of all) {
			      const t = normalizeZW((el.innerText || '').trim());
			      if (labels.includes(t) && t.length <= 8) {
			        const p = el.parentElement;
			        if (!p) continue;
			        const block = normalizeZW((p.innerText || '')).replace(/\\s+/g, ' ');
			        const m = block.match(/(更新时间|更新時間)\\s*[:：]?\\s*((\\d{4})[-\\/\\.年](\\d{1,2})[-\\/\\.月](\\d{1,2}))/) ||
			                    block.match(/(更新时间|更新時間)\\s*[:：]?\\s*((\\d{1,2})[-\\/\\.月](\\d{1,2}))\\b/);
			        if (m && m[2]) return m[2].trim();
			      }
			    }
			    return null;
			  }

			  const PAT_FULL = /(\\d{4}[-\\/\\.年]\\d{1,2}[-\\/\\.月]\\d{1,2})/;
			  const PAT_REL  = /(今天|昨天|前天|刚刚|剛剛|\\d+\\s*天前|\\d+\\s*小[時时]前|\\d+\\s*分[鐘钟]前)/;
			  const PAT_MD   = /(?:^|[^0-9-])(\\d{1,2}[-\\/\\.月]\\d{1,2})(?![0-9-])/;

			  function findDate(text) {
			    if (!text) return null;
			    let m;
			    if ((m = text.match(PAT_FULL))) return m[1].trim();
			    if ((m = text.match(PAT_REL)))  return m[1].trim();
			    if ((m = text.match(PAT_MD)))   return m[1].trim();
			    return null;
			  }

			  function dateNearLink(link) {
			    let cur = link;
			    for (let depth = 0; depth < 8 && cur; depth++) {
			      const text = normalizeZW(cur.innerText || cur.textContent || '');
			      if (text && text.length < 800) {
			        const d = findDate(text);
			        if (d) return d;
			      }
			      let sib = cur.previousElementSibling;
			      for (let k = 0; k < 3 && sib; k++) {
			        const d = findDate(normalizeZW(sib.innerText || sib.textContent || ''));
			        if (d) return d;
			        sib = sib.previousElementSibling;
			      }
			      sib = cur.nextElementSibling;
			      for (let k = 0; k < 3 && sib; k++) {
			        const d = findDate(normalizeZW(sib.innerText || sib.textContent || ''));
			        if (d) return d;
			        sib = sib.nextElementSibling;
			      }
			      cur = cur.parentElement;
			    }
			    return null;
			  }

			  const SKIP_CHAPTER_TITLE = /显示全部|顯示全部|全部章节|全部章節|给本王/i;

			  function getMangaKeys() {
			    const keys = new Set();
			    try {
			      if (typeof MIP !== 'undefined' && MIP.getData) {
			        const c = MIP.getData('serie_code');
			        if (c != null && String(c).length > 0) keys.add(String(c));
			      }
			    } catch (e) { /* ignore */ }
			    const m = location.pathname.match(/\\/manga\\/([^/?#]+)/);
			    if (m && m[1]) keys.add(m[1]);
			    return keys;
			  }

			  function hrefBelongsToCurrentManga(href) {
			    const keys = getMangaKeys();
			    if (keys.size === 0) return true;
			    for (const k of keys) {
			      if (href.includes('/mangaread/' + k + '/')) return true;
			      if (href.includes('/mangaread/' + k + '?')) return true;
			    }
			    return false;
			  }

			  function isInExcludedSection(el) {
			    if (!el || !el.closest) return false;
			    const rec = el.closest(
			        '[class*="recommend"], [class*="Recommend"], [class*="similar"], ' +
			        '[class*="guess"], [class*="Guess"], aside');
			    if (rec) {
			      const header = rec.querySelector(
			          'h2, h3, h4, [class*="SectionTitle"], [class*="sectionTitle"], [class*="title"]');
			      const label = ((header && (header.innerText || header.textContent)) || '')
			          .replace(/\\s+/g, ' ').trim().slice(0, 120);
			      const aria = (rec.getAttribute && rec.getAttribute('aria-label')) || '';
			      const block = (label + ' ' + aria).trim();
			      if (/你可能也会喜欢|猜你喜欢|相关推荐|推荐阅读|大家在看|更多推荐/i.test(block)) {
			        return true;
			      }
			    }
			    let p = el.parentElement;
			    for (let d = 0; d < 10 && p; d++) {
			      const aria = (p.getAttribute && p.getAttribute('aria-label')) || '';
			      if (/你可能也会喜欢|猜你喜欢|相关推荐|推荐阅读|大家在看|更多推荐/i.test(aria)) {
			        return true;
			      }
			      p = p.parentElement;
			    }
			    return false;
			  }

			  function findChapterListRoot() {
			    const more = document.querySelector('[class*="chapterButton-moreButton"]');
			    if (more) {
			      let el = more.parentElement;
			      for (let i = 0; i < 18 && el; i++) {
			        const n = el.querySelectorAll('[class*="ListItemText-primary"]').length;
			        if (n >= 2) return el;
			        el = el.parentElement;
			      }
			      if (more.parentElement && more.parentElement.parentElement) {
			        return more.parentElement.parentElement;
			      }
			    }
			    for (const list of document.querySelectorAll('[class*="chapter"], .MuiList-root')) {
			      const n = list.querySelectorAll('[class*="ListItemText-primary"]').length;
			      if (n >= 3 && /第\\s*[0-9０-９]+\\s*[话話]/.test(list.innerText || '')) return list;
			    }
			    return null;
			  }

			  function isChapterReadHref(href) {
			    if (!href || /login|register|help|vip|javascript:/i.test(href)) return false;
			    if (!/\\/reads\\/|\\/read\\/|reads\\/|mangaread|chapter|episode|话|話/i.test(href)) return false;
			    return hrefBelongsToCurrentManga(href);
			  }

			  /** happymh：標題常在 MuiListItemText-primary，<a> 本身無文字 */
			  function chapterTitleFromLink(link) {
			    const direct = normalizeZW((link.innerText || link.textContent || '').trim())
			        .replace(/\\s+/g, ' ');
			    if (direct.length >= 2 && /第\\s*[0-9０-９]+\\s*[话話]/.test(direct) && !SKIP_CHAPTER_TITLE.test(direct)) {
			      return direct.slice(0, 120);
			    }
			    const roots = [];
			    if (link.closest) {
			      const btn = link.closest('[class*="ListItemButton"], [class*="ListItem-root"], li, [role="listitem"]');
			      if (btn) roots.push(btn);
			    }
			    let el = link.parentElement;
			    for (let depth = 0; depth < 10 && el; depth++) {
			      roots.push(el);
			      el = el.parentElement;
			    }
			    for (const root of roots) {
			      const primary = root.querySelector('[class*="ListItemText-primary"]');
			      if (primary) {
			        const t = normalizeZW((primary.innerText || primary.textContent || '').trim())
			            .replace(/\\s+/g, ' ');
			        if (t.length >= 2 && !SKIP_CHAPTER_TITLE.test(t)) {
			          return t.slice(0, 120);
			        }
			      }
			      const block = normalizeZW((root.innerText || root.textContent || '').trim())
			          .replace(/\\s+/g, ' ');
			      if (block.length >= 2 && /第\\s*[0-9０-９]+\\s*[话話]/.test(block) && !SKIP_CHAPTER_TITLE.test(block)) {
			        return block.slice(0, 120);
			      }
			    }
			    if (direct.length >= 2 && !SKIP_CHAPTER_TITLE.test(direct)) {
			      return direct.slice(0, 120);
			    }
			    return null;
			  }

			  function collectChapterLinksInScope(scope) {
			    const selectors = [
			      "a[href*='/mangaread/']",
			      "a[href*='mangaread']",
			      "a[href*='/reads/']",
			      "a[href*='reads/']",
			      "a[href*='/read/']",
			      "a[href*='read?']",
			      "a[href*='chapter']",
			      "a[href*='Chapter']"
			    ];
			    const seen = new Set();
			    const out = [];
			    for (const sel of selectors) {
			      for (const link of scope.querySelectorAll(sel)) {
			        if (isInExcludedSection(link)) continue;
			        const href = link.href || link.getAttribute('href') || '';
			        if (!href || !isChapterReadHref(href)) continue;
			        if (seen.has(link.href)) continue;
			        seen.add(link.href);
			        out.push(link);
			        if (out.length >= 2000) return out;
			      }
			    }
			    if (out.length === 0) {
			      for (const link of scope.querySelectorAll('a[href]')) {
			        if (isInExcludedSection(link)) continue;
			        const h = link.href || link.getAttribute('href') || '';
			        if (!isChapterReadHref(h)) continue;
			        if (seen.has(link.href)) continue;
			        seen.add(link.href);
			        out.push(link);
			        if (out.length >= 2000) return out;
			      }
			    }
			    return out;
			  }

			  /** 虛擬列表的 mangaread 連結有時掛在 chapterListRoot 外，scoped 為 0 時改搜整頁。 */
			  function collectChapterLinks() {
			    const root = findChapterListRoot();
			    if (root) {
			      const scoped = collectChapterLinksInScope(root);
			      if (scoped.length > 0) return scoped;
			    }
			    return collectChapterLinksInScope(document);
			  }

			  function mergeCandidate(byUrl, url, chapterTitle, dateText) {
			    if (!url) return;
			    const prev = byUrl.get(url);
			    if (!prev) {
			      byUrl.set(url, {
			        chapterTitle: chapterTitle || null,
			        chapterUrl: url,
			        dateText: dateText || null
			      });
			      return;
			    }
			    const prevTitle = prev.chapterTitle || '';
			    const newTitle = chapterTitle || '';
			    if (newTitle.length > prevTitle.length) {
			      prev.chapterTitle = newTitle;
			    }
			    if (!prev.dateText && dateText) {
			      prev.dateText = dateText;
			    }
			  }

			  function findReadUrlNear(el) {
			    if (!el) return null;
			    const roots = [];
			    if (el.closest) {
			      const near = el.closest(
			          '[class*="ListItemButton"], [class*="ListItem-root"], li, [role="listitem"]');
			      if (near) roots.push(near);
			    }
			    let p = el.parentElement;
			    for (let d = 0; d < 12 && p; d++) {
			      roots.push(p);
			      p = p.parentElement;
			    }
			    for (const root of roots) {
			      if (root.tagName === 'A' && root.href && isChapterReadHref(root.href)) {
			        return root.href;
			      }
			      const a = root.querySelector(
			          'a[href*="/reads/"], a[href*="reads/"], a[href*="mangaread"], a[href*="/read/"]');
			      if (a && a.href && isChapterReadHref(a.href)) return a.href;
			      const dh = root.getAttribute && (root.getAttribute('data-href') || root.getAttribute('data-url'));
			      if (dh) {
			        try {
			          const abs = new URL(dh, location.origin).href;
			          if (isChapterReadHref(abs)) return abs;
			        } catch (e) { /* ignore */ }
			      }
			    }
			    return null;
			  }

			  function enrichFromListItemTitles(byUrl) {
			    const titlePattern = /第\\s*[0-9０-９]+\\s*[话話章]/;
			    function enrichInScope(scope) {
			      const titleEls = scope.querySelectorAll(
			          '[class*="ListItemText-primary"], .MuiListItemText-primary');
			      for (const span of titleEls) {
			        if (isInExcludedSection(span)) continue;
			        const t = normalizeZW((span.innerText || span.textContent || '').trim())
			            .replace(/\\s+/g, ' ');
			        if (t.length < 2 || SKIP_CHAPTER_TITLE.test(t)) continue;
			        if (!titlePattern.test(t)) continue;
			        const href = findReadUrlNear(span);
			        if (!href || !isChapterReadHref(href)) continue;
			        mergeCandidate(byUrl, href, t.slice(0, 120), null);
			      }
			    }
			    const root = findChapterListRoot();
			    if (root) {
			      enrichInScope(root);
			    }
			    if (byUrl.size === 0) {
			      enrichInScope(document);
			    }
			  }

			  const titleEl = document.querySelector('h1, .manga-title, [class*=\"manga-title\"]');
			  const title = (titleEl && titleEl.innerText) ? titleEl.innerText : (document.title || '');

			  const links = collectChapterLinks();
			  const byUrl = new Map();
			  for (const link of links) {
			    const url = link.href || null;
			    const chapterTitle = chapterTitleFromLink(link);
			    const dateText = dateNearLink(link);
			    mergeCandidate(byUrl, url, chapterTitle, dateText);
			  }
			  enrichFromListItemTitles(byUrl);
			  const candidates = Array.from(byUrl.values());

			  const bodyT = normalizeZW((document.body && document.body.innerText) ? document.body.innerText : '');
			  const listRoot = findChapterListRoot();
			  const debug = {
			    mangaKeys: Array.from(getMangaKeys()),
			    chapterListRoot: !!listRoot,
			    scopedMangaread: listRoot
			        ? listRoot.querySelectorAll('a[href*=\"mangaread\"]').length : 0,
			    documentMangaread: document.querySelectorAll('a[href*=\"mangaread\"]').length,
			    readsAnchors: document.querySelectorAll("a[href*='/reads/']").length,
			    readLikeAnchors: document.querySelectorAll('a[href*=\"read\"]').length,
			    hasUpdateTimeInBody: bodyT.includes('更新时间') || bodyT.includes('更新時間'),
			    bodyTextLen: bodyT.length
			  };

			  return {
			    title: title ? title.trim() : null,
			    officialUpdateDateText: extractOfficialUpdateDateText(),
			    candidates: candidates,
			    debug: debug
			  };
			}
			""";
}
