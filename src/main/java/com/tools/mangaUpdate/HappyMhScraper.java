package com.tools.mangaUpdate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.LoadState;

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
	private final BrowserContext context;
	private final boolean headless;
	/** 抓完一頁是否保留分頁不關閉（用來除錯）。 */
	private boolean keepPagesOpen = false;
	/** 每頁之間的延遲（毫秒），可見模式下方便人眼確認。 */
	private int interPageDelayMs = 0;

	public HappyMhScraper(boolean headless, Path userDataDir) {
		this.headless = headless;
		this.playwright = Playwright.create();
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
			page.waitForTimeout(1500);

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

			// 列表通常為降序：第一個 /reads/ 即最新話
			Candidate firstReads = candidates.stream()
					.filter(c -> c.chapterUrl != null || c.chapterTitle != null)
					.findFirst()
					.orElse(null);

			// 優先：官方「更新时间」；否則退回章節列附近推斷出的最大日期
			if (officialDate != null) {
				result.setLatestChapterDate(officialDate);
				result.setRawDateText(officialRaw);
				if (firstReads != null) {
					result.setLatestChapter(firstReads.chapterTitle);
					result.setLatestChapterUrl(firstReads.chapterUrl);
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
			} else if (firstReads != null) {
				result.setLatestChapter(firstReads.chapterTitle);
				result.setLatestChapterUrl(firstReads.chapterUrl);
				result.setRawDateText(firstReads.dateText);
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

			  function collectChapterLinks() {
			    const selectors = [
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
			      for (const link of document.querySelectorAll(sel)) {
			        const href = (link.getAttribute('href') || '') + (link.href || '');
			        if (!href || seen.has(link.href)) continue;
			        if (/login|register|help|vip|javascript:/i.test(href)) continue;
			        seen.add(link.href);
			        out.push(link);
			        if (out.length >= 80) return out;
			      }
			    }
			    if (out.length === 0) {
			      for (const link of document.querySelectorAll('a[href]')) {
			        const h = (link.getAttribute('href') || '') + (link.href || '');
			        if (!/read|episode|chapter|话|話|話數/i.test(h)) continue;
			        if (/login|register|javascript:/i.test(h)) continue;
			        if (seen.has(link.href)) continue;
			        seen.add(link.href);
			        out.push(link);
			        if (out.length >= 80) return out;
			      }
			    }
			    return out;
			  }

			  const titleEl = document.querySelector('h1, .manga-title, [class*=\"manga-title\"]');
			  const title = (titleEl && titleEl.innerText) ? titleEl.innerText : (document.title || '');

			  const links = collectChapterLinks();
			  const candidates = [];
			  for (const link of links) {
			    const chapterTitle = normalizeZW((link.innerText || link.textContent || '').trim())
			        .replace(/\\s+/g, ' ').slice(0, 120);
			    const dateText = dateNearLink(link);
			    candidates.push({
			      chapterTitle: chapterTitle || null,
			      chapterUrl:   link.href || null,
			      dateText:     dateText || null
			    });
			  }

			  const bodyT = normalizeZW((document.body && document.body.innerText) ? document.body.innerText : '');
			  const debug = {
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
