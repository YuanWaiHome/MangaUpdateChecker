package com.tools.mangaUpdate;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.LoadState;

/**
 * 嬉皮漫畫（m.hipmh.com）下載。
 * 章節清單與圖片位址走公開 API，圖片本體用閱讀頁的解碼腳本還原後，
 * 從線路 2（Cloudflare CDN）直接抓。不開啟 {@code /chapter/go}，避免換話廣告。
 */
public class HipMhScraper implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(HipMhScraper.class);

	private static final String UA =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
					+ "AppleWebKit/537.36 (KHTML, like Gecko) "
					+ "Chrome/131.0.0.0 Safari/537.36";

	private static final String API_BASE = "https://hipapi1.s3file.top";
	private static final String DECODER_URL = "https://reader.hipmh.top/assets/runtime/chapter-decoder.js";
	private static final String LINE2_HOST = "https://hip-cf-1.s3imgs.top";
	private static final String LINE2_SLOW_HOST = "https://hip-cf-s1.s3imgs.top";
	private static final int PER_PAGE = 50;
	private static final int MAX_PAGES = 100;
	private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);
	private static final int DOWNLOAD_ATTEMPTS = 3;

	/** 與閱讀頁相同的誘餌圖位移常數（JS `>>> 0` 後的 uint32）。 */
	private static final BigInteger DECOY_D = BigInteger.valueOf(2654435761L);
	private static final BigInteger DECOY_R = BigInteger.valueOf(2246822507L);

	private static final Pattern MANGA_ID = Pattern.compile("^m:(\\d+)$");

	private final Playwright playwright;
	private final Browser browser;
	private final BrowserContext context;
	private final Page decoderPage;
	private final HttpClient httpClient;
	private final ObjectMapper mapper = new ObjectMapper();
	private volatile boolean decoderReady;

	public HipMhScraper() {
		this.playwright = Playwright.create();
		this.browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
				.setHeadless(true)
				.setArgs(List.of("--disable-blink-features=AutomationControlled", "--no-sandbox")));
		this.context = browser.newContext(new Browser.NewContextOptions()
				.setUserAgent(UA)
				.setLocale("zh-TW"));
		this.decoderPage = context.newPage();
		this.decoderPage.navigate("about:blank");
		this.decoderPage.waitForLoadState(LoadState.DOMCONTENTLOADED);
		this.httpClient = HttpClient.newBuilder()
				.followRedirects(HttpClient.Redirect.NORMAL)
				.connectTimeout(Duration.ofSeconds(20))
				.build();
		log.info("HipMhScraper 啟動（章節 API + 線路 2，解碼用無頭瀏覽器）");
	}

	@Override
	public void close() {
		try {
			decoderPage.close();
		} catch (Exception ignore) { }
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

	public static boolean isHipMhUrl(String url) {
		if (url == null || url.isBlank()) {
			return false;
		}
		String u = url.toLowerCase(Locale.ROOT);
		return u.contains("hipmh.com") || u.contains("hipmh.top");
	}

	/** 單話網址（閱讀頁或 {@code /chapter/go?hid=}）。作品頁不是。 */
	public static boolean isHipMhChapterUrl(String url) {
		if (!isHipMhUrl(url)) {
			return false;
		}
		String u = url.toLowerCase(Locale.ROOT);
		return u.contains("/chapter/") || u.contains("hid=");
	}

	/**
	 * 作品頁 → 章節清單。順序與站上預設相同：第 1 筆是最新話。
	 */
	public List<ChapterRef> fetchChapterList(String mangaUrl) throws Exception {
		int mangaId = parseMangaId(mangaUrl);
		log.info("嬉皮漫畫章節 API：mid={}", mangaId);
		List<ChapterRef> chapters = new ArrayList<>();
		int page = 1;
		int totalPages = 1;
		while (page <= totalPages && page <= MAX_PAGES) {
			String api = API_BASE + "/v1/manga/chapters?mid=" + mangaId
					+ "&page=" + page + "&per_page=" + PER_PAGE + "&order=desc";
			JsonNode root = readJson(api);
			if (root.path("code").asInt() != 200) {
				throw new IOException("章節清單 API 回傳 code=" + root.path("code").asInt());
			}
			JsonNode data = root.path("data");
			totalPages = Math.max(1, data.path("total_pages").asInt(1));
			JsonNode items = data.path("items");
			if (!items.isArray() || items.isEmpty()) {
				break;
			}
			for (JsonNode item : items) {
				String hid = item.path("hid").asText("").trim();
				String title = item.path("title").asText("").trim();
				if (hid.isEmpty()) {
					continue;
				}
				if (title.isEmpty()) {
					title = "第" + item.path("chapter_number").asInt(chapters.size() + 1) + "話";
				}
				chapters.add(new ChapterRef(chapters.size() + 1, title, chapterUrl(hid)));
			}
			page++;
		}
		log.info("嬉皮漫畫共 {} 話", chapters.size());
		return chapters;
	}

	public List<Path> downloadChapter(String chapterUrl, Path outputDir,
			int imageDelayMs, int delayJitterMs, boolean humanLikeScroll) throws Exception {
		Files.createDirectories(outputDir);
		String frontendHid = frontendHid(chapterUrl);
		String apiHid = toApiHid(frontendHid);
		log.info("→ 章節 API：{}", apiHid);
		JsonNode root = readJson(API_BASE + "/v2/chapter?hid=" + urlEncode(apiHid));
		if (root.path("code").asInt() != 200 || !root.has("data")) {
			throw new IOException("章節 API 失敗 code=" + root.path("code").asInt());
		}
		JsonNode data = root.path("data");
		List<String> paths = decodeImagePaths(data.path("images"));
		paths = dropDecoy(paths, data.path("order_id"), data.path("sid"));
		if (paths.isEmpty()) {
			log.warn("   解碼後沒有圖片");
			return List.of();
		}
		String host = data.path("line").asInt(1) == 9 ? LINE2_SLOW_HOST : LINE2_HOST;
		List<String> urls = new ArrayList<>(paths.size());
		for (String path : paths) {
			urls.add(absoluteImage(host, path));
		}
		log.info("   {} 張（線路 2 {}）", urls.size(), host);

		List<Path> saved = new ArrayList<>();
		int digits = String.valueOf(urls.size()).length();
		String fmt = "%0" + Math.max(3, digits) + "d";
		int step = Math.max(1, urls.size() / 10);
		int readingEvery = 6;
		int seq = 0;
		for (int i = 0; i < urls.size(); i++) {
			byte[] body = downloadImage(urls.get(i));
			if (body == null) {
				log.warn("   下載失敗 {}/{}", i + 1, urls.size());
			} else if (body.length < 1000) {
				log.info("   略過誘餌圖 {}/{}（{} bytes）", i + 1, urls.size(), body.length);
			} else {
				seq++;
				String ext = extensionOf(urls.get(i));
				if (!looksLikeImage(body)) {
					ext = ".webp";
				} else if (body[0] == (byte) 0x89) {
					ext = ".png";
				} else if (body[0] == (byte) 0xFF) {
					ext = ".jpg";
				}
				Path dest = outputDir.resolve(String.format(Locale.ROOT, fmt, seq) + ext);
				if (isReusable(dest)) {
					saved.add(dest);
				} else {
					Files.write(dest, body);
					saved.add(dest);
				}
			}
			int done = i + 1;
			if (done == urls.size() || done % step == 0) {
				log.info("   進度 {}/{}（已成功 {} 張）", done, urls.size(), saved.size());
			}
			if (i < urls.size() - 1) {
				DownloadPace.pauseThread(imageDelayMs, delayJitterMs);
				if (humanLikeScroll) {
					int extra = DownloadPace.readingPauseMs(done, readingEvery);
					if (extra > 0) {
						Thread.sleep(extra);
					}
				}
			}
		}
		log.info("   話數下載完成：{}/{} 張 → {}", saved.size(), urls.size(), outputDir);
		return saved;
	}

	private List<String> decodeImagePaths(JsonNode images) throws Exception {
		if (images == null || images.isNull() || images.isMissingNode()) {
			return List.of();
		}
		if (images.isArray()) {
			List<String> paths = new ArrayList<>();
			for (JsonNode n : images) {
				if (n.isTextual() && !n.asText().isBlank()) {
					paths.add(n.asText().trim());
				}
			}
			return paths;
		}
		if (!images.isTextual() || images.asText().isBlank()) {
			return List.of();
		}
		ensureDecoder();
		Object raw = decoderPage.evaluate(
				"""
						async (payload) => {
						  const decode = window.__cimg && window.__cimg.r;
						  if (typeof decode !== 'function') {
						    throw new Error('chapter decoder missing');
						  }
						  const arr = await decode(payload);
						  if (!Array.isArray(arr)) {
						    throw new Error('decoder did not return an array');
						  }
						  return arr.filter(x => typeof x === 'string' && x.length > 0);
						}
						""",
				images.asText());
		if (!(raw instanceof List<?> list)) {
			throw new IOException("解碼結果不是清單");
		}
		List<String> paths = new ArrayList<>();
		for (Object item : list) {
			if (item instanceof String s && !s.isBlank()) {
				paths.add(s.trim());
			}
		}
		return paths;
	}

	private void ensureDecoder() throws Exception {
		if (decoderReady) {
			return;
		}
		synchronized (this) {
			if (decoderReady) {
				return;
			}
			String js = httpGet(DECODER_URL);
			decoderPage.addScriptTag(new Page.AddScriptTagOptions().setContent(js));
			Object ok = decoderPage.evaluate("() => typeof window.__cimg?.r === 'function'");
			if (!Boolean.TRUE.equals(ok)) {
				throw new IOException("無法載入章節解碼腳本");
			}
			decoderReady = true;
			log.info("   章節解碼腳本已載入");
		}
	}

	/**
	 * 閱讀頁會依 order_id、sid 拿掉一張誘餌圖。公式與站上腳本相同。
	 */
	static List<String> dropDecoy(List<String> images, JsonNode orderIdNode, JsonNode sidNode) {
		if (images == null || images.isEmpty() || orderIdNode == null || sidNode == null
				|| !orderIdNode.isNumber() || !sidNode.isNumber()) {
			return images == null ? List.of() : images;
		}
		long orderId = orderIdNode.asLong();
		long sid = sidNode.asLong();
		int length = images.size();
		if (orderId < 0 || sid < 0 || orderId > 0xFFFFFFFFL || sid > 0xFFFFFFFFL) {
			return images;
		}
		BigInteger mixed = BigInteger.valueOf(sid).multiply(DECOY_D)
				.xor(BigInteger.valueOf(length).multiply(DECOY_R));
		int slot = mixed.mod(BigInteger.valueOf(length)).intValue();
		long index = (orderId ^ (slot & 0xFFFFFFFFL)) & 0xFFFFFFFFL;
		if (index < 0 || index >= length) {
			return images;
		}
		List<String> copy = new ArrayList<>(images);
		copy.remove((int) index);
		return copy;
	}

	static int parseMangaId(String mangaUrl) {
		URI uri = URI.create(mangaUrl.trim());
		String path = uri.getPath() == null ? "" : uri.getPath();
		int mark = path.indexOf("/works/");
		if (mark < 0) {
			throw new IllegalArgumentException("不是嬉皮漫畫作品頁：" + mangaUrl);
		}
		String slug = path.substring(mark + "/works/".length());
		int slash = slug.indexOf('/');
		if (slash >= 0) {
			slug = slug.substring(0, slash);
		}
		int dash = slug.indexOf('-');
		String token = dash >= 0 ? slug.substring(0, dash) : slug;
		String decoded = b64UrlDecode(token);
		Matcher matcher = MANGA_ID.matcher(decoded);
		if (!matcher.matches()) {
			throw new IllegalArgumentException("無法從網址解析作品編號：" + mangaUrl);
		}
		return Integer.parseInt(matcher.group(1));
	}

	static String frontendHid(String chapterUrl) {
		URI uri = URI.create(chapterUrl.trim());
		String query = uri.getRawQuery();
		if (query != null) {
			for (String part : query.split("&")) {
				if (part.startsWith("hid=")) {
					return URLDecoder.decode(part.substring(4), StandardCharsets.UTF_8);
				}
			}
		}
		String path = uri.getPath() == null ? "" : uri.getPath();
		int mark = path.indexOf("/chapter/");
		if (mark >= 0) {
			String rest = path.substring(mark + "/chapter/".length());
			int slash = rest.indexOf('/');
			if (slash >= 0) {
				rest = rest.substring(0, slash);
			}
			if (!rest.isBlank() && !"go".equalsIgnoreCase(rest)) {
				return URLDecoder.decode(rest, StandardCharsets.UTF_8);
			}
		}
		throw new IllegalArgumentException("找不到章節 hid：" + chapterUrl);
	}

	/** 清單 hid（m:id-c:cid）轉成 v2 API 用的 hid（c:cid）。 */
	static String toApiHid(String frontendHid) {
		int dash = frontendHid.indexOf('-');
		if (dash <= 0 || dash >= frontendHid.length() - 1) {
			throw new IllegalArgumentException("章節 hid 格式不對：" + frontendHid);
		}
		String prefix = b64UrlDecode(frontendHid.substring(0, dash));
		String apiPrefix = prefix.replaceFirst("^m:\\d+-", "");
		if (!apiPrefix.startsWith("c:")) {
			throw new IllegalArgumentException("無法轉換章節 hid：" + frontendHid);
		}
		return b64UrlEncode(apiPrefix) + "-" + frontendHid.substring(dash + 1);
	}

	private static String chapterUrl(String frontendHid) {
		return "https://reader.hipmh.top/chapter/" + frontendHid;
	}

	private static String absoluteImage(String host, String path) {
		String value = path.trim();
		if (value.startsWith("http://") || value.startsWith("https://")) {
			return value;
		}
		if (value.startsWith("//")) {
			return "https:" + value;
		}
		if (!value.startsWith("/")) {
			value = "/" + value;
		}
		return host + value;
	}

	private static String extensionOf(String url) {
		String path = url.split("\\?")[0].toLowerCase(Locale.ROOT);
		if (path.endsWith(".png")) {
			return ".png";
		}
		if (path.endsWith(".gif")) {
			return ".gif";
		}
		if (path.endsWith(".jpg") || path.endsWith(".jpeg")) {
			return ".jpg";
		}
		return ".webp";
	}

	private static boolean isReusable(Path dest) {
		try {
			return Files.isRegularFile(dest) && Files.size(dest) > 1000;
		} catch (IOException e) {
			return false;
		}
	}

	private byte[] downloadImage(String url) {
		String fallback = swapLineHost(url);
		for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
			String current = attempt < DOWNLOAD_ATTEMPTS || fallback == null ? url : fallback;
			try {
				HttpRequest request = HttpRequest.newBuilder()
						.uri(URI.create(current))
						.timeout(HTTP_TIMEOUT)
						.header("User-Agent", UA)
						.header("Accept", "image/webp,image/*,*/*")
						.GET()
						.build();
				HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
				byte[] body = response.body();
				if (response.statusCode() == 200 && body != null && looksLikeImage(body)) {
					return body;
				}
				log.warn("   HTTP {} 長度 {} 檔頭 {}（第 {} 次）", response.statusCode(),
						body == null ? 0 : body.length, headHex(body), attempt);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			} catch (Exception e) {
				log.warn("   下載錯誤（第 {} 次）：{}", attempt, e.getMessage());
			}
			if (attempt < DOWNLOAD_ATTEMPTS) {
				try {
					Thread.sleep(1000L * attempt);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return null;
				}
			}
		}
		return null;
	}

	private static String swapLineHost(String url) {
		if (url.startsWith(LINE2_HOST)) {
			return LINE2_SLOW_HOST + url.substring(LINE2_HOST.length());
		}
		if (url.startsWith(LINE2_SLOW_HOST)) {
			return LINE2_HOST + url.substring(LINE2_SLOW_HOST.length());
		}
		return null;
	}

	private static String headHex(byte[] body) {
		if (body == null || body.length == 0) {
			return "-";
		}
		int n = Math.min(12, body.length);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < n; i++) {
			sb.append(String.format("%02X", body[i]));
		}
		return sb.toString();
	}

	private static boolean looksLikeImage(byte[] body) {
		if (body.length >= 12
				&& body[0] == 'R' && body[1] == 'I' && body[2] == 'F' && body[3] == 'F'
				&& body[8] == 'W' && body[9] == 'E' && body[10] == 'B' && body[11] == 'P') {
			return true;
		}
		if (body[0] == (byte) 0xFF && body[1] == (byte) 0xD8) {
			return true;
		}
		return body[0] == (byte) 0x89 && body[1] == 'P' && body[2] == 'N' && body[3] == 'G';
	}

	private JsonNode readJson(String url) throws Exception {
		return mapper.readTree(httpGet(url));
	}

	private String httpGet(String url) throws Exception {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(HTTP_TIMEOUT)
				.header("User-Agent", UA)
				.header("Accept", "application/json,text/javascript,*/*")
				.GET()
				.build();
		HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() != 200) {
			throw new IOException("HTTP " + response.statusCode() + "：" + url);
		}
		return response.body();
	}

	private static String urlEncode(String value) {
		return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static String b64UrlDecode(String value) {
		String normalized = value.replace('-', '+').replace('_', '/');
		int pad = (4 - normalized.length() % 4) % 4;
		normalized = normalized + "=".repeat(pad);
		return new String(Base64.getDecoder().decode(normalized), StandardCharsets.UTF_8);
	}

	private static String b64UrlEncode(String value) {
		return Base64.getUrlEncoder().withoutPadding()
				.encodeToString(value.getBytes(StandardCharsets.UTF_8));
	}
}
