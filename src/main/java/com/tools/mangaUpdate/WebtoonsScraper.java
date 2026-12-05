package com.tools.mangaUpdate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.RequestOptions;

/**
 * Webtoons scraper: fetches chapter list via Mobile JSON API and
 * downloads images via Playwright desktop viewer page.
 *
 * Chapter list API:
 *   https://m.webtoons.com/api/v1/{webtoon|canvas}/{title_no}/episodes?pageSize=99999
 * Image extraction:
 *   Opens desktop viewer, scrolls panels into view (optional human-like pace),
 *   prefers bytes from the page's own image responses, falls back to request.get.
 */
public class WebtoonsScraper implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(WebtoonsScraper.class);

	private static final String DESKTOP_UA =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
					+ "AppleWebKit/537.36 (KHTML, like Gecko) "
					+ "Chrome/126.0.0.0 Safari/537.36";

	private static final String WEBTOONS_BASE = "https://www.webtoons.com";
	private static final String API_BASE = "https://m.webtoons.com/api/v1";

	/** 單次圖片下載逾時、最多嘗試次數。 */
	private static final double DOWNLOAD_TIMEOUT_MS = 30_000;
	private static final int DOWNLOAD_MAX_ATTEMPTS = 3;
	/** 下載迴圈超過此時間沒有進展就警告／強制結束。 */
	private static final long STALL_WARN_MS = 90_000;
	private static final long STALL_ABORT_MS = 5 * 60_000;

	private static final Pattern TITLE_NO_PAT = Pattern.compile("[?&]title_no=(\\d+)");

	private final Playwright playwright;
	private final Browser browser;
	private final BrowserContext context;
	private final HttpClient httpClient;
	private final ObjectMapper mapper = new ObjectMapper();

	public WebtoonsScraper(boolean headless) {
		this.playwright = Playwright.create();
		this.browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
				.setHeadless(headless)
				.setArgs(List.of("--disable-blink-features=AutomationControlled", "--no-sandbox")));
		this.context = browser.newContext(new Browser.NewContextOptions()
				.setUserAgent(DESKTOP_UA)
				.setViewportSize(1280, 900)
				.setLocale("zh-TW")
				.setTimezoneId("Asia/Taipei")
				.setIgnoreHTTPSErrors(true));
		this.httpClient = HttpClient.newBuilder()
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();
		log.info("WebtoonsScraper started (headless={})", headless);
	}

	@Override
	public void close() {
		try {
			context.close();
		} catch (Exception ignore) { }
		try {
			browser.close();
		} catch (Exception ignore) { }
		try {
			playwright.close();
		} catch (Exception ignore) { }
	}

	/* ====================================================================== *
	 * Chapter list (via Mobile JSON API)
	 * ====================================================================== */

	/**
	 * Fetches all episodes for a series from the Webtoons Mobile API.
	 * Supported URL formats:
	 *   https://www.webtoons.com/zh-hant/drama/SLUG/list?title_no=8532
	 *   https://www.webtoons.com/zh-hant/canvas/SLUG/list?title_no=123
	 */
	public List<ChapterRef> fetchChapterList(String mangaUrl) throws Exception {
		int titleNo = parseTitleNo(mangaUrl);
		String type = resolveType(mangaUrl);
		String apiUrl = API_BASE + "/" + type + "/" + titleNo + "/episodes?pageSize=99999";
		log.info("Webtoons API: {}", apiUrl);

		HttpRequest req = HttpRequest.newBuilder()
				.uri(URI.create(apiUrl))
				.header("User-Agent", DESKTOP_UA)
				.header("Accept", "application/json")
				.header("Referer", WEBTOONS_BASE + "/")
				.GET()
				.build();

		HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
		if (resp.statusCode() != 200) {
			throw new IOException("Webtoons API returned HTTP " + resp.statusCode() + " for: " + apiUrl);
		}

		JsonNode root = mapper.readTree(resp.body());
		JsonNode episodeList = root.path("result").path("episodeList");
		if (!episodeList.isArray()) {
			throw new IOException("Webtoons API response missing episodeList array");
		}

		List<ChapterRef> chapters = new ArrayList<>();
		for (JsonNode ep : episodeList) {
			long expMs = ep.path("exposureDateMillis").asLong(0);
			if (expMs <= 0) continue;
			int epNo = ep.path("episodeNo").asInt(0);
			if (epNo <= 0) continue;
			String viewerLink = ep.path("viewerLink").asText("").trim();
			if (viewerLink.isEmpty()) continue;
			String viewerUrl = viewerLink.startsWith("http")
					? viewerLink
					: WEBTOONS_BASE + viewerLink;
			String title = ep.path("episodeTitle").asText("").trim();
			if (title.isEmpty()) title = "Episode " + epNo;
			chapters.add(new ChapterRef(chapters.size() + 1, title, viewerUrl));
		}
		log.info("Webtoons: {} episodes found", chapters.size());
		return chapters;
	}

	/* ====================================================================== *
	 * Image download (via Playwright viewer page)
	 * ====================================================================== */

	/**
	 * Opens the viewer page and downloads all images to outputDir.
	 * When {@code humanLikeScroll} is true, scrolls each panel into view before fetching
	 * (and prefers bytes captured from the page's own image loads).
	 */
	public List<Path> downloadChapter(String viewerUrl, Path outputDir,
			int imageDelayMs, int delayJitterMs, boolean humanLikeScroll) throws Exception {
		Files.createDirectories(outputDir);
		Page page = null;
		StallWatchdog watchdog = null;
		try {
			page = context.newPage();
			page.setDefaultTimeout(60_000);
			page.setDefaultNavigationTimeout(60_000);

			Map<String, byte[]> captured = new ConcurrentHashMap<>();
			attachImageCapture(page, captured);

			log.info("-> navigate: {}", viewerUrl);
			page.navigate(viewerUrl);
			page.waitForLoadState(LoadState.NETWORKIDLE);

			tryDismissAgeGate(page);

			try {
				page.waitForSelector("#_imageList",
						new Page.WaitForSelectorOptions().setTimeout(15_000));
			} catch (Exception e) {
				log.warn("   #_imageList not found within timeout, proceeding anyway");
			}

			// Settle like a reader who just opened the episode
			DownloadPace.pause(page, humanLikeScroll ? 1500 : 400, delayJitterMs);

			@SuppressWarnings("unchecked")
			List<String> imageUrls = (List<String>) page.evaluate("""
					() => {
					  const imgs = document.querySelectorAll('#_imageList img');
					  const urls = [];
					  for (const img of imgs) {
					    const u = img.getAttribute('data-url') || img.src || '';
					    if (u && u.startsWith('http')) urls.push(u);
					  }
					  return urls;
					}
					""");

			if (imageUrls == null || imageUrls.isEmpty()) {
				log.warn("   No images found on viewer page: {}", viewerUrl);
				return List.of();
			}
			log.info("   Found {} images (humanLikeScroll={})", imageUrls.size(), humanLikeScroll);

			List<Path> saved = new ArrayList<>();
			int digits = String.valueOf(imageUrls.size()).length();
			String fmt = "%0" + Math.max(3, digits) + "d";
			int step = Math.max(1, imageUrls.size() / 10);
			int readingEvery = 6 + ThreadLocalRandom.current().nextInt(5); // 6–10

			// 停滯監控：Playwright 的某個呼叫若沒有回應（例如頁面凍結），Java 端會無限等下去、畫面也沒有任何訊息。
			// 這裡每張圖都回報目前步驟；太久沒進展會警告，超過上限就結束程式，下次重跑即可。
			watchdog = new StallWatchdog("下載 " + outputDir.getFileName(), STALL_WARN_MS, STALL_ABORT_MS);

			for (int i = 0; i < imageUrls.size(); i++) {
				String imgUrl = imageUrls.get(i);
				int no = i + 1;
				if (humanLikeScroll) {
					watchdog.progress("第 " + no + "/" + imageUrls.size() + " 張：捲動到圖片位置");
					scrollImageIntoView(page, i);
					watchdog.progress("第 " + no + "/" + imageUrls.size() + " 張：捲動後停頓");
					DownloadPace.pause(page, Math.max(200, imageDelayMs / 3), delayJitterMs / 2);
				}

				String ext = guessExt(imgUrl);
				Path dest = outputDir.resolve(String.format(fmt, no) + ext);
				watchdog.progress("第 " + no + "/" + imageUrls.size() + " 張：儲存圖片");
				boolean ok = saveCapturedOrDownload(captured, imgUrl, dest, viewerUrl);
				if (ok) {
					saved.add(dest);
				} else {
					log.warn("   Download failed ({}/{}): {}", no, imageUrls.size(), imgUrl);
				}
				int done = no;
				if (done == imageUrls.size() || done % step == 0) {
					log.info("   Progress {}/{} ({} saved)", done, imageUrls.size(), saved.size());
				}
				if (i < imageUrls.size() - 1) {
					watchdog.progress("第 " + no + "/" + imageUrls.size() + " 張：張間停頓");
					DownloadPace.pause(page, imageDelayMs, delayJitterMs);
					DownloadPace.pausePageExtra(page, DownloadPace.readingPauseMs(done, readingEvery));
				}
				watchdog.progress("第 " + no + "/" + imageUrls.size() + " 張完成");
			}
			log.info("   Done: {}/{} images -> {}", saved.size(), imageUrls.size(), outputDir);
			return saved;
		} finally {
			if (watchdog != null) {
				watchdog.close();
			}
			if (page != null) {
				try {
					page.close();
				} catch (Exception ignore) { }
			}
		}
	}

	/* ====================================================================== *
	 * Private helpers
	 * ====================================================================== */

	private void attachImageCapture(Page page, Map<String, byte[]> sink) {
		// 用 requestfinished 而不是 response：此時圖片本體已完整收完，body() 會立刻回傳。
		// 若在 response 事件裡呼叫 body()，遇到尚未載完／被取消的請求會一直等下去，連帶卡死整個程式。
		page.onRequestFinished((Request request) -> {
			try {
				Response response = request.response();
				if (response == null || response.status() != 200) {
					return;
				}
				String url = response.url();
				if (!looksLikeWebtoonImage(url)) {
					return;
				}
				String ct = response.headers().get("content-type");
				if (ct != null && !ct.toLowerCase().startsWith("image/")) {
					return;
				}
				byte[] body = response.body();
				if (body == null || body.length < 100) {
					return;
				}
				sink.put(url, body);
				int q = url.indexOf('?');
				if (q > 0) {
					sink.putIfAbsent(url.substring(0, q), body);
				}
			} catch (Exception ignore) {
				// response body may already be consumed; ignore
			}
		});
	}

	private static boolean looksLikeWebtoonImage(String url) {
		if (url == null || url.isBlank()) {
			return false;
		}
		String u = url.toLowerCase();
		return u.contains("webtoon") || u.contains("line-scdn") || u.contains("line-apps")
				|| u.contains("/image/") || u.endsWith(".jpg") || u.endsWith(".jpeg")
				|| u.endsWith(".png") || u.endsWith(".webp") || u.endsWith(".gif");
	}

	private void scrollImageIntoView(Page page, int index) {
		try {
			page.evaluate("""
					(i) => {
					  const imgs = document.querySelectorAll('#_imageList img');
					  if (i >= 0 && i < imgs.length) {
					    imgs[i].scrollIntoView({ block: 'center', behavior: 'instant' });
					  }
					}
					""", index);
		} catch (Exception e) {
			log.debug("   scrollIntoView failed at {}: {}", index, e.getMessage());
		}
	}

	private boolean saveCapturedOrDownload(Map<String, byte[]> captured, String imgUrl,
			Path dest, String referer) {
		byte[] body = captured.get(imgUrl);
		if (body == null) {
			int q = imgUrl.indexOf('?');
			if (q > 0) {
				body = captured.get(imgUrl.substring(0, q));
			}
		}
		if (body != null) {
			try {
				Files.write(dest, body);
				return true;
			} catch (Exception e) {
				log.warn("   Write captured failed: {} - {}", imgUrl, e.getMessage());
			}
		}
		return downloadImage(imgUrl, dest, referer);
	}

	/** Downloads one image using Playwright APIRequestContext (shares context cookies). */
	private boolean downloadImage(String imgUrl, Path dest, String referer) {
		for (int attempt = 1; attempt <= DOWNLOAD_MAX_ATTEMPTS; attempt++) {
			try {
				var response = context.request().get(imgUrl,
						RequestOptions.create()
								.setTimeout(DOWNLOAD_TIMEOUT_MS)
								.setHeader("Referer", referer)
								.setHeader("User-Agent", DESKTOP_UA));
				if (response.ok()) {
					Files.write(dest, response.body());
					return true;
				}
				log.warn("   HTTP {} (attempt {}/{}): {}", response.status(), attempt,
						DOWNLOAD_MAX_ATTEMPTS, imgUrl);
				if (response.status() >= 400 && response.status() < 500 && response.status() != 429) {
					return false; // 4xx 重試沒意義
				}
			} catch (Exception e) {
				log.warn("   Download error (attempt {}/{}): {} - {}", attempt,
						DOWNLOAD_MAX_ATTEMPTS, imgUrl, e.getMessage());
			}
			if (attempt < DOWNLOAD_MAX_ATTEMPTS) {
				try {
					Thread.sleep(1500L * attempt);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
		}
		return false;
	}

	/**
	 * 停滯監控：背景執行緒定時檢查「最後一次回報進度」的時間。
	 * 超過 warnMs 每分鐘印一次警告（含卡住的步驟）；超過 abortMs 直接結束 JVM，
	 * 避免整晚無人看守時卡死。不會碰 Playwright（它不是 thread-safe），只讀取時間戳。
	 */
	private static final class StallWatchdog implements AutoCloseable {
		private volatile long lastProgressMs = System.currentTimeMillis();
		private volatile String step = "";
		private final Thread thread;

		StallWatchdog(String label, long warnMs, long abortMs) {
			this.thread = new Thread(() -> {
				long lastWarnMs = 0;
				try {
					while (!Thread.currentThread().isInterrupted()) {
						Thread.sleep(5_000);
						long now = System.currentTimeMillis();
						long idle = now - lastProgressMs;
						if (idle >= abortMs) {
							log.error("[{}] 已超過 {} 秒沒有進展（卡在：{}），強制結束程式；"
									+ "已下載的圖片會保留，請重新執行同一支 bat 續傳。",
									label, idle / 1000, step);
							Runtime.getRuntime().halt(2);
						}
						if (idle >= warnMs && now - lastWarnMs >= 60_000) {
							lastWarnMs = now;
							log.warn("[{}] 已 {} 秒沒有進展（卡在：{}），{} 秒後將自動結束程式",
									label, idle / 1000, step, Math.max(0, (abortMs - idle) / 1000));
						}
					}
				} catch (InterruptedException ignore) {
					Thread.currentThread().interrupt();
				}
			}, "stall-watchdog");
			this.thread.setDaemon(true);
			this.thread.start();
		}

		void progress(String currentStep) {
			this.step = currentStep;
			this.lastProgressMs = System.currentTimeMillis();
		}

		@Override
		public void close() {
			thread.interrupt();
		}
	}

	/** Clicks through age-gate confirmation dialogs that may appear for 16+ content. */
	private void tryDismissAgeGate(Page page) {
		String[] candidates = {
			".pg_btn",
			"button[class*='confirm']",
			".age_limit button",
			"button:has-text('Confirm')"
		};
		for (String sel : candidates) {
			try {
				Locator loc = page.locator(sel).first();
				if (loc.isVisible(new Locator.IsVisibleOptions().setTimeout(2000))) {
					loc.click();
					page.waitForTimeout(500);
					return;
				}
			} catch (Exception ignore) { }
		}
	}

	private static int parseTitleNo(String url) {
		Matcher m = TITLE_NO_PAT.matcher(url);
		if (m.find()) return Integer.parseInt(m.group(1));
		throw new IllegalArgumentException("title_no not found in URL: " + url);
	}

	private static String resolveType(String url) {
		return url.contains("/canvas/") ? "canvas" : "webtoon";
	}

	private static String guessExt(String url) {
		String path = url.split("[?#]")[0].toLowerCase();
		if (path.endsWith(".png")) return ".png";
		if (path.endsWith(".gif")) return ".gif";
		if (path.endsWith(".webp")) return ".webp";
		return ".jpg";
	}

	/* ====================================================================== *
	 * Static URL utilities (for routing in MangaImageDownloader)
	 * ====================================================================== */

	/** Returns true if the URL belongs to webtoons.com. */
	public static boolean isWebtoonUrl(String url) {
		return url != null && url.contains("webtoons.com");
	}

	/** Returns true if the URL is a Webtoons single-episode viewer page. */
	public static boolean isWebtoonViewerUrl(String url) {
		return isWebtoonUrl(url) && url.contains("/viewer?");
	}
}
