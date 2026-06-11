package com.tools.mangaUpdate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 依 {@link MangaDownloadConfig} 使用 {@link HappyMhScraper} 下載漫畫圖片。
 */
public class MangaImageDownloader {

	private static final Logger log = LoggerFactory.getLogger(MangaImageDownloader.class);

	private final HappyMhScraper scraper;
	private final MangaDownloadConfig config;

	public MangaImageDownloader(HappyMhScraper scraper, MangaDownloadConfig config) {
		this.scraper = scraper;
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
		VerticalChapterMerger.MergeSettings merge = resolveMergeSettings(item);
		if (item.isChapterPageUrl()) {
			String folder = sanitizeDirName(item.displayName());
			Path chapterDir = rootDir.resolve(folder);
			List<Path> files = scraper.downloadChapter(item.getUrl(), chapterDir, config.getImageDelayMs());
			afterChapterDownload(chapterDir, merge);
			log.info("單話下載完成：{} 張 → {}", files.size(), chapterDir);
			return files.size();
		}

		List<ChapterRef> allChapters = scraper.fetchChapterList(item.getUrl());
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
			List<Path> files = scraper.downloadChapter(ch.url(), chapterDir, config.getImageDelayMs());
			afterChapterDownload(chapterDir, merge);
			count += files.size();
			if (c < selected.size() - 1 && config.getChapterDelayMs() > 0) {
				Thread.sleep(config.getChapterDelayMs());
			}
		}
		log.info("《{}》完成，共 {} 張圖片 → {}", item.displayName(), count, mangaDir);
		return count;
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
