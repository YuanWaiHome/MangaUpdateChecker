package com.tools.mangaUpdate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 依 {@link MangaDownloadConfig} 在磁碟上尋找已下載章節並合併（避免 CLI 傳中文路徑亂碼）。
 */
public final class MangaMergeRunner {

	private static final Logger log = LoggerFactory.getLogger(MangaMergeRunner.class);

	private MangaMergeRunner() {
	}

	public static void runFromConfig(HappyMhScraper scraper, MangaDownloadConfig cfg) throws Exception {
		Path root = Paths.get(cfg.getOutputDir()).toAbsolutePath();
		if (!Files.isDirectory(root)) {
			throw new IOException("找不到下載根目錄：" + root);
		}
		for (MangaDownloadItem item : cfg.getItems()) {
			String folderName = sanitizeDirName(item.getName() != null && !item.getName().isBlank()
					? item.getName()
					: item.displayName());
			Path mangaDir = root.resolve(folderName);
			if (!Files.isDirectory(mangaDir)) {
				log.warn("略過《{}》：找不到資料夾 {}", item.displayName(), mangaDir);
				continue;
			}
			List<Path> chapterDirs = listChapterDirsWithSlices(mangaDir);
			if (chapterDirs.isEmpty()) {
				log.warn("《{}》底下沒有含切片的章節資料夾", item.displayName());
				continue;
			}
			List<Path> targets = selectChapterDirs(chapterDirs, item.getChapters());
			log.info("《{}》將合併 {} 個章節資料夾", item.displayName(), targets.size());

			VerticalChapterMerger.MergeSettings merge = mergeSettings(cfg, item);
			for (Path chapterDir : targets) {
				log.info("--- 合併 {} ---", chapterDir.getFileName());
				scraper.mergeChapterDirectory(chapterDir, merge);
			}
		}
	}

	static Path resolveMergeDirArg(String value) throws IOException {
		String trimmed = value.trim();
		if (trimmed.startsWith("@")) {
			Path file = Paths.get(trimmed.substring(1));
			if (!Files.exists(file)) {
				throw new IOException("找不到路徑檔案：" + file.toAbsolutePath());
			}
			String line = Files.readString(file, StandardCharsets.UTF_8).trim();
			if (line.startsWith("\uFEFF")) {
				line = line.substring(1).trim();
			}
			return Paths.get(line);
		}
		return Paths.get(trimmed);
	}

	private static VerticalChapterMerger.MergeSettings mergeSettings(
			MangaDownloadConfig cfg, MangaDownloadItem item) {
		boolean enabled = item.getMergeVertical() != null
				? item.getMergeVertical()
				: cfg.isMergeVertical();
		if (!enabled) {
			enabled = true;
		}
		return new VerticalChapterMerger.MergeSettings(
				enabled,
				cfg.isDeletePartsAfterMerge(),
				cfg.getMergedFileName(),
				cfg.getMergeStripMaxHeight(),
				(float) cfg.getMergeJpegQuality());
	}

	private static List<Path> listChapterDirsWithSlices(Path mangaDir) throws IOException {
		List<Path> dirs = new ArrayList<>();
		try (Stream<Path> stream = Files.list(mangaDir)) {
			stream.filter(Files::isDirectory).forEach(dir -> {
				try {
					if (hasSliceImages(dir)) {
						dirs.add(dir);
					}
				} catch (IOException e) {
					log.warn("無法讀取 {}：{}", dir, e.getMessage());
				}
			});
		}
		dirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
		return dirs;
	}

	private static boolean hasSliceImages(Path dir) throws IOException {
		try (Stream<Path> stream = Files.list(dir)) {
			long count = stream
					.filter(Files::isRegularFile)
					.map(p -> p.getFileName().toString().toLowerCase())
					.filter(n -> n.matches("\\d+\\.(jpg|jpeg|png|webp|avif|gif)"))
					.count();
			return count >= 2;
		}
	}

	private static List<Path> selectChapterDirs(List<Path> chapterDirs, JsonNode chaptersSpec) {
		if (chapterDirs.isEmpty()) {
			return List.of();
		}
		if (chaptersSpec == null || chaptersSpec.isNull()) {
			return List.copyOf(chapterDirs);
		}
		if (chaptersSpec.isTextual()) {
			String t = chaptersSpec.asText().trim();
			if (t.isEmpty() || "all".equalsIgnoreCase(t)) {
				return List.copyOf(chapterDirs);
			}
			if ("latest".equalsIgnoreCase(t)) {
				return List.of(mostRecentlyModified(chapterDirs));
			}
		}
		if (chaptersSpec.isInt() || chaptersSpec.isLong()) {
			int n = Math.max(1, chaptersSpec.asInt());
			return List.copyOf(chapterDirs.subList(0, Math.min(n, chapterDirs.size())));
		}
		return List.copyOf(chapterDirs);
	}

	private static Path mostRecentlyModified(List<Path> dirs) {
		return dirs.stream()
				.max(Comparator.comparingLong(MangaMergeRunner::lastModifiedSafe))
				.orElse(dirs.get(0));
	}

	private static long lastModifiedSafe(Path p) {
		try {
			return Files.getLastModifiedTime(p).toMillis();
		} catch (IOException e) {
			return 0L;
		}
	}

	private static String sanitizeDirName(String name) {
		return name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
	}
}
