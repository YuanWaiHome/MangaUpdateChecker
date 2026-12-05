package com.tools.mangaUpdate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 依 {@link MangaDownloadConfig} 下載漫畫圖片。
 * HappyMh URL 使用 {@link HappyMhScraper}；Webtoons URL 使用 {@link WebtoonsScraper}；
 * 嬉皮漫畫 URL 使用 {@link HipMhScraper}。
 */
public class MangaImageDownloader {

	private static final Logger log = LoggerFactory.getLogger(MangaImageDownloader.class);

	private enum Site {
		HIPMH, WEBTOONS, HAPPYMH
	}

	private final HappyMhScraper scraper;
	/** 若設定中無 Webtoons 項目可為 null。 */
	private final WebtoonsScraper webtoonsScraper;
	/** 若設定中無嬉皮漫畫項目可為 null。 */
	private final HipMhScraper hipMhScraper;
	private final MangaDownloadConfig config;

	public MangaImageDownloader(HappyMhScraper scraper, MangaDownloadConfig config) {
		this(scraper, null, null, config);
	}

	public MangaImageDownloader(HappyMhScraper scraper, WebtoonsScraper webtoonsScraper,
			MangaDownloadConfig config) {
		this(scraper, webtoonsScraper, null, config);
	}

	public MangaImageDownloader(HappyMhScraper scraper, WebtoonsScraper webtoonsScraper,
			HipMhScraper hipMhScraper, MangaDownloadConfig config) {
		this.scraper = scraper;
		this.webtoonsScraper = webtoonsScraper;
		this.hipMhScraper = hipMhScraper;
		this.config = config;
	}

	/**
	 * @return 每部漫畫下載的圖片總數
	 */
	public int runAll() throws Exception {
		Path root = Paths.get(config.getOutputDir()).toAbsolutePath();
		Files.createDirectories(root);
		int totalImages = 0;
		List<MangaDownloadItem> items = config.getItems();
		for (int i = 0; i < items.size(); i++) {
			MangaDownloadItem item = items.get(i);
			log.info("========== [{}/{}] {} ==========", i + 1, items.size(), item.displayName());
			totalImages += downloadItem(item, root);
		}
		return totalImages;
	}

	private int downloadItem(MangaDownloadItem item, Path rootDir) throws Exception {
		Site site = siteOf(item.getUrl());
		if (site == Site.WEBTOONS && webtoonsScraper == null) {
			log.error("偵測到 Webtoons URL 但 WebtoonsScraper 尚未初始化，請確認程式邏輯：{}", item.getUrl());
			return 0;
		}
		if (site == Site.HIPMH && hipMhScraper == null) {
			log.error("偵測到嬉皮漫畫 URL 但 HipMhScraper 尚未初始化，請確認程式邏輯：{}", item.getUrl());
			return 0;
		}
		VerticalChapterMerger.MergeSettings merge = resolveMergeSettings(item);

		if (item.isChapterPageUrl()) {
			String folder = sanitizeDirName(item.displayName());
			Path chapterDir = rootDir.resolve(folder);
			List<Path> files = downloadChapter(site, item.getUrl(), chapterDir);
			afterChapterDownload(chapterDir, merge);
			log.info("單話下載完成：{} 張 → {}", files.size(), chapterDir);
			return files.size();
		}

		List<ChapterRef> allChapters = switch (site) {
			case WEBTOONS -> webtoonsScraper.fetchChapterList(item.getUrl());
			case HIPMH -> hipMhScraper.fetchChapterList(item.getUrl());
			case HAPPYMH -> scraper.fetchChapterList(item.getUrl());
		};
		if (allChapters.isEmpty()) {
			log.error("找不到章節連結：{}", item.getUrl());
			return 0;
		}
		log.info("詳情頁共 {} 話，依設定篩選…", allChapters.size());

		String order = item.getChapterIndexOrder() != null && !item.getChapterIndexOrder().isBlank()
				? item.getChapterIndexOrder()
				: config.getChapterIndexOrder();
		List<ChapterRef> forSelect = ChapterOrder.applyIndexOrder(allChapters, order);

		List<ChapterRef> selected = ChapterSelector.select(forSelect, item.getChapters());
		if (selected.isEmpty()) {
			log.warn("篩選後沒有可下載的章節：{}", item.displayName());
			return 0;
		}
		log.info("將下載 {} 話", selected.size());

		String mangaFolder = sanitizeDirName(resolveMangaFolderName(item, allChapters));
		Path mangaDir = rootDir.resolve(mangaFolder);
		Files.createDirectories(mangaDir);

		int count = 0;
		for (int c = 0; c < selected.size(); c++) {
			ChapterRef ch = selected.get(c);
			Path chapterDir = mangaDir.resolve(ch.safeFolderName());
			log.info("--- [{}/{}] {} ---", c + 1, selected.size(), ch.title());
			List<Path> files = downloadChapter(site, ch.url(), chapterDir);
			afterChapterDownload(chapterDir, merge);
			count += files.size();
			if (c < selected.size() - 1 && config.getChapterDelayMs() > 0) {
				DownloadPace.pauseThread(config.getChapterDelayMs(), config.getDelayJitterMs());
			}
		}
		log.info("《{}》完成，共 {} 張圖片 → {}", item.displayName(), count, mangaDir);
		return count;
	}

	private static Site siteOf(String url) {
		if (HipMhScraper.isHipMhUrl(url)) {
			return Site.HIPMH;
		}
		if (WebtoonsScraper.isWebtoonUrl(url)) {
			return Site.WEBTOONS;
		}
		return Site.HAPPYMH;
	}

	private List<Path> downloadChapter(Site site, String url, Path chapterDir) throws Exception {
		int imageDelay = config.getImageDelayMs();
		int jitter = config.getDelayJitterMs();
		boolean human = config.isHumanLikeScroll();
		return switch (site) {
			case WEBTOONS -> webtoonsScraper.downloadChapter(url, chapterDir, imageDelay, jitter, human);
			case HIPMH -> hipMhScraper.downloadChapter(url, chapterDir, imageDelay, jitter, human);
			case HAPPYMH -> scraper.downloadChapter(url, chapterDir, imageDelay, jitter, human);
		};
	}

	private static String resolveMangaFolderName(MangaDownloadItem item, List<ChapterRef> chapters) {
		if (item.getName() != null && !item.getName().isBlank()) {
			return item.getName().trim();
		}
		return item.displayName();
	}

	private static String sanitizeDirName(String name) {
		return name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
	}

	private VerticalChapterMerger.MergeSettings resolveMergeSettings(MangaDownloadItem item) {
		boolean enabled = item.getMergeVertical() != null
				? item.getMergeVertical()
				: config.isMergeVertical();
		return new VerticalChapterMerger.MergeSettings(
				enabled,
				config.isDeletePartsAfterMerge(),
				config.getMergedFileName(),
				config.getMergeStripMaxHeight(),
				(float) config.getMergeJpegQuality());
	}

	private void afterChapterDownload(Path chapterDir, VerticalChapterMerger.MergeSettings merge) {
		try {
			scraper.mergeChapterDirectory(chapterDir, merge);
		} catch (Exception e) {
			log.error("   合併長圖失敗（切片仍保留）：{}", e.getMessage());
			log.debug("合併錯誤詳情", e);
		}
	}
}
