package com.tools.mangaUpdate;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.microsoft.playwright.Page;

/**
 * 將一話內的多張切片垂直拼接成韓漫式長圖（可設定最大高度分段輸出）。
 */
public final class VerticalChapterMerger {

	private static final Logger log = LoggerFactory.getLogger(VerticalChapterMerger.class);
	private static final Set<String> IMAGE_EXT = Set.of(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp");

	public record MergeSettings(
			boolean enabled,
			boolean deletePartsAfterMerge,
			String mergedBaseName,
			int maxStripHeightPx,
			float jpegQuality) {

		public MergeSettings {
			if (mergedBaseName == null || mergedBaseName.isBlank()) {
				mergedBaseName = "merged";
			}
			if (maxStripHeightPx < 2000) {
				maxStripHeightPx = 28000;
			}
			if (jpegQuality <= 0 || jpegQuality > 1) {
				jpegQuality = 0.92f;
			}
		}
	}

	private record ImagePart(Path path, int width, int height) {
	}

	private VerticalChapterMerger() {
	}

	public static List<Path> mergeIfEnabled(Path chapterDir, MergeSettings settings, Page page) throws Exception {
		if (!settings.enabled()) {
			return List.of();
		}
		List<Path> parts = listPartImages(chapterDir, settings.mergedBaseName());
		if (parts.size() < 2) {
			log.info("   合併略過：僅 {} 張切片（需至少 2 張）", parts.size());
			return List.of();
		}

		log.info("   開始合併 {} 張切片…", parts.size());
		List<ImagePart> meta = new ArrayList<>();
		for (Path p : parts) {
			int[] wh = readSize(p, page);
			if (wh == null) {
				log.warn("   合併略過無法讀取的檔案：{}", p.getFileName());
				continue;
			}
			meta.add(new ImagePart(p, wh[0], wh[1]));
		}
		if (meta.size() < 2) {
			log.warn("   合併失敗：可讀取的切片少於 2 張（若為 AVIF 偽裝成 jpg，請用 --merge-dir 重試或重新下載）");
			return List.of();
		}

		List<List<ImagePart>> batches = partitionByMaxHeight(meta, settings.maxStripHeightPx());
		List<Path> outputs = new ArrayList<>();
		for (int i = 0; i < batches.size(); i++) {
			String fileName = batches.size() == 1
					? settings.mergedBaseName() + ".jpg"
					: String.format(Locale.ROOT, "%s-%02d.jpg", settings.mergedBaseName(), i + 1);
			Path out = chapterDir.resolve(fileName);
			mergeBatch(batches.get(i), out, settings.jpegQuality(), page);
			outputs.add(out);
			log.info("   已合併長圖 {}（{} 張切片）→ {}", fileName, batches.get(i).size(), out.getFileName());
		}

		if (settings.deletePartsAfterMerge()) {
			for (ImagePart part : meta) {
				Files.deleteIfExists(part.path());
			}
			log.info("   已刪除 {} 張原始切片", meta.size());
		}
		return outputs;
	}

	private static List<Path> listPartImages(Path chapterDir, String mergedBaseName) throws IOException {
		String prefix = mergedBaseName.toLowerCase(Locale.ROOT);
		try (Stream<Path> stream = Files.list(chapterDir)) {
			return stream
					.filter(Files::isRegularFile)
					.filter(p -> isPartImage(p, prefix))
					.sorted(Comparator.comparing(p -> p.getFileName().toString()))
					.toList();
		}
	}

	private static boolean isPartImage(Path p, String mergedPrefix) {
		String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
		if (name.startsWith(mergedPrefix)) {
			return false;
		}
		int dot = name.lastIndexOf('.');
		if (dot < 0) {
			return false;
		}
		return IMAGE_EXT.contains(name.substring(dot));
	}

	private static int[] readSize(Path path, Page page) throws Exception {
		byte[] raw = Files.readAllBytes(path);
		String fmt = MangaImageBytes.detectFormat(raw);
		if ("jpeg".equals(fmt) || "png".equals(fmt)) {
			int[] wh = readSizeImageIo(raw);
			if (wh != null) {
				return wh;
			}
		}
		if (page == null) {
			return null;
		}
		BufferedImage img = readBufferedImage(path, page);
		if (img == null) {
			return null;
		}
		return new int[] { img.getWidth(), img.getHeight() };
	}

	private static int[] readSizeImageIo(byte[] raw) throws IOException {
		try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
			if (iis == null) {
				return null;
			}
			Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
			if (!readers.hasNext()) {
				return null;
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(iis, true, true);
				return new int[] { reader.getWidth(0), reader.getHeight(0) };
			} finally {
				reader.dispose();
			}
		}
	}

	private static BufferedImage readBufferedImage(Path path, Page page) throws Exception {
		byte[] raw = Files.readAllBytes(path);
		if (MangaImageBytes.isJpeg(raw) || "png".equals(MangaImageBytes.detectFormat(raw))) {
			BufferedImage img = ImageIO.read(new ByteArrayInputStream(raw));
			if (img != null) {
				return img;
			}
		}
		if (page == null) {
			return null;
		}
		byte[] jpeg = MangaImageBytes.toJpegViaBrowser(page, raw);
		return ImageIO.read(new ByteArrayInputStream(jpeg));
	}

	private static List<List<ImagePart>> partitionByMaxHeight(List<ImagePart> parts, int maxHeight) {
		List<List<ImagePart>> batches = new ArrayList<>();
		List<ImagePart> current = new ArrayList<>();
		int currentHeight = 0;
		int maxWidth = 0;

		for (ImagePart part : parts) {
			int nextHeight = currentHeight + part.height();
			int nextWidth = Math.max(maxWidth, part.width());
			if (!current.isEmpty() && nextHeight > maxHeight) {
				batches.add(List.copyOf(current));
				current = new ArrayList<>();
				currentHeight = 0;
				maxWidth = 0;
			}
			current.add(part);
			currentHeight += part.height();
			maxWidth = Math.max(maxWidth, part.width());
		}
		if (!current.isEmpty()) {
			batches.add(current);
		}
		return batches;
	}

	private static void mergeBatch(List<ImagePart> batch, Path output, float jpegQuality, Page page)
			throws Exception {
		int maxWidth = 0;
		int totalHeight = 0;
		for (ImagePart p : batch) {
			maxWidth = Math.max(maxWidth, p.width());
			totalHeight += p.height();
		}

		BufferedImage canvas = new BufferedImage(maxWidth, totalHeight, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = canvas.createGraphics();
		g.setColor(Color.WHITE);
		g.fillRect(0, 0, maxWidth, totalHeight);

		int y = 0;
		for (ImagePart part : batch) {
			BufferedImage img = readBufferedImage(part.path(), page);
			if (img == null) {
				throw new IOException("無法讀取圖片：" + part.path());
			}
			int x = (maxWidth - img.getWidth()) / 2;
			g.drawImage(img, x, y, null);
			y += img.getHeight();
			img.flush();
		}
		g.dispose();

		writeJpeg(canvas, output, jpegQuality);
		canvas.flush();
	}

	private static void writeJpeg(BufferedImage image, Path dest, float quality) throws IOException {
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
		if (!writers.hasNext()) {
			throw new IOException("找不到 JPEG 編碼器");
		}
		ImageWriter writer = writers.next();
		ImageWriteParam param = writer.getDefaultWriteParam();
		if (param.canWriteCompressed()) {
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(quality);
		}
		try (ImageOutputStream ios = ImageIO.createImageOutputStream(Files.newOutputStream(dest))) {
			writer.setOutput(ios);
			writer.write(null, new IIOImage(image, null, null), param);
		} finally {
			writer.dispose();
		}
	}
}
