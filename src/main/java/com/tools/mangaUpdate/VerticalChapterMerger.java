package com.tools.mangaUpdate;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
		int scanned = 0;
		for (Path p : parts) {
			scanned++;
			int[] wh = readSize(p, page);
			if (wh == null) {
				log.warn("   合併略過無法讀取的檔案：{}", p.getFileName());
				continue;
			}
			meta.add(new ImagePart(p, wh[0], wh[1]));
			if (scanned % 25 == 0 && scanned < parts.size()) {
				log.info("   讀取切片尺寸 {}/{}…", scanned, parts.size());
			}
		}
		if (meta.size() < 2) {
			log.warn("   合併失敗：可讀取的切片少於 2 張（若為 AVIF 偽裝成 jpg，請用 --merge-dir 重試或重新下載）");
			return List.of();
		}

		int targetWidth = resolveTargetWidth(meta);
		log.info("   整章統一寬度：{}px", targetWidth);
		List<List<ImagePart>> batches = partitionByMaxHeight(meta, settings.maxStripHeightPx(), targetWidth);
		List<Path> outputs = new ArrayList<>();
		for (int i = 0; i < batches.size(); i++) {
			String fileName = batches.size() == 1
					? settings.mergedBaseName() + ".jpg"
					: String.format(Locale.ROOT, "%s-%02d.jpg", settings.mergedBaseName(), i + 1);
			Path out = chapterDir.resolve(fileName);
			log.info("   合併長圖 {}/{}：{}（{} 張切片）…", i + 1, batches.size(), fileName, batches.get(i).size());
			long startNs = System.nanoTime();
			mergeBatch(batches.get(i), out, settings.jpegQuality(), page, targetWidth);
			outputs.add(out);
			log.info("   已合併長圖 {}（{} 張切片，耗時 {} 秒）→ {}", fileName, batches.get(i).size(),
					(System.nanoTime() - startNs) / 1_000_000_000L, out.getFileName());
		}

		if (settings.deletePartsAfterMerge()) {
			for (ImagePart part : meta) {
				Files.deleteIfExists(part.path());
			}
			log.info("   已刪除 {} 張原始切片", meta.size());
		}
		return outputs;
	}

	/**
	 * 長圖已寫出、切片仍保留時，把 WebP／AVIF／HEIC 切片轉成真正的 JPEG（檔頭 FF D8），
	 * 副檔名改為 {@code .jpg} 並刪除原檔。已經是 JPEG 的切片略過。
	 *
	 * @return 成功改寫的張數
	 */
	public static int convertSlicesToJpeg(Path chapterDir, String mergedBaseName, Page page, float jpegQuality)
			throws IOException {
		if (page == null) {
			throw new IOException("沒有瀏覽器頁面可轉檔");
		}
		List<Path> pending = new ArrayList<>();
		for (Path part : listPartImages(chapterDir, mergedBaseName)) {
			String fmt = MangaImageBytes.detectFormat(Files.readAllBytes(part));
			if ("webp".equals(fmt) || "avif".equals(fmt) || "heic".equals(fmt)) {
				pending.add(part);
			}
		}
		if (pending.isEmpty()) {
			return 0;
		}
		log.info("   合併完成，將 {} 張切片轉成 JPG…", pending.size());
		int ok = 0;
		for (int i = 0; i < pending.size(); i++) {
			Path source = pending.get(i);
			Path tmp = null;
			try {
				byte[] jpeg = MangaImageBytes.toJpegViaBrowser(page, Files.readAllBytes(source), jpegQuality);
				if (!MangaImageBytes.isJpeg(jpeg)) {
					log.warn("   轉檔結果不是 JPEG，保留原檔：{}", source.getFileName());
					continue;
				}
				Path dest = jpegDest(source);
				tmp = dest.resolveSibling(dest.getFileName().toString() + ".tmp");
				Files.write(tmp, jpeg);
				try {
					Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				} catch (AtomicMoveNotSupportedException ex) {
					Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
				}
				tmp = null;
				if (!source.equals(dest)) {
					Files.deleteIfExists(source);
				}
				ok++;
			} catch (Exception e) {
				log.warn("   切片轉 JPG 失敗，保留原檔 {}：{}", source.getFileName(), e.getMessage());
				if (tmp != null) {
					Files.deleteIfExists(tmp);
				}
			}
			int done = i + 1;
			if (done == pending.size() || done % 25 == 0) {
				log.info("   轉檔進度 {}/{}", done, pending.size());
			}
		}
		log.info("   切片轉 JPG 完成：{}/{}", ok, pending.size());
		return ok;
	}

	private static Path jpegDest(Path source) {
		String name = source.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		return source.resolveSibling(stem + ".jpg");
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

	/**
	 * 決定整章統一寬度：取「出現次數最多」的切片寬度，次數相同取較大者。
	 * 這樣單張異常寬（例如標題橫幅）的切片會被縮小，而不是把全章其他切片都放大。
	 */
	private static int resolveTargetWidth(List<ImagePart> parts) {
		Map<Integer, Integer> counts = new HashMap<>();
		for (ImagePart p : parts) {
			counts.merge(p.width(), 1, Integer::sum);
		}
		int bestWidth = 0;
		int bestCount = 0;
		for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
			int w = e.getKey();
			int c = e.getValue();
			if (c > bestCount || (c == bestCount && w > bestWidth)) {
				bestWidth = w;
				bestCount = c;
			}
		}
		return bestWidth;
	}

	private static List<List<ImagePart>> partitionByMaxHeight(List<ImagePart> parts, int maxHeight,
			int targetWidth) {
		List<List<ImagePart>> batches = new ArrayList<>();
		List<ImagePart> current = new ArrayList<>();
		int currentHeight = 0;

		for (ImagePart part : parts) {
			int scaledH = scaledHeight(part.width(), part.height(), targetWidth);
			if (!current.isEmpty() && currentHeight + scaledH > maxHeight) {
				batches.add(List.copyOf(current));
				current = new ArrayList<>();
				currentHeight = 0;
			}
			current.add(part);
			currentHeight += scaledH;
		}
		if (!current.isEmpty()) {
			batches.add(current);
		}
		return batches;
	}

	/** 等比縮放高度：將寬度對齊 targetWidth 後的目標高度。 */
	private static int scaledHeight(int srcW, int srcH, int targetWidth) {
		if (srcW <= 0 || srcW == targetWidth) {
			return srcH;
		}
		return (int) Math.round((double) srcH * targetWidth / srcW);
	}

	/**
	 * 垂直合併一批切片。所有切片等比縮放到整章統一寬度 {@code maxWidth}（滿版），
	 * 不用白邊置中填補，且各分段寬度一致。
	 */
	private static void mergeBatch(List<ImagePart> batch, Path output, float jpegQuality, Page page,
			int maxWidth) throws Exception {
		int totalHeight = 0;
		for (ImagePart p : batch) {
			totalHeight += scaledHeight(p.width(), p.height(), maxWidth);
		}

		BufferedImage canvas = new BufferedImage(maxWidth, totalHeight, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = canvas.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
		g.setColor(Color.WHITE);
		g.fillRect(0, 0, maxWidth, totalHeight);

		int y = 0;
		int drawn = 0;
		for (ImagePart part : batch) {
			BufferedImage img = readBufferedImage(part.path(), page);
			if (img == null) {
				throw new IOException("無法讀取圖片：" + part.path());
			}
			int drawH = scaledHeight(img.getWidth(), img.getHeight(), maxWidth);
			g.drawImage(img, 0, y, maxWidth, drawH, null);
			y += drawH;
			img.flush();
			drawn++;
			if (drawn % 25 == 0 && drawn < batch.size()) {
				log.info("      已繪製 {}/{} 張…", drawn, batch.size());
			}
		}
		g.dispose();

		log.info("      編碼 JPEG（{}x{}）…", maxWidth, totalHeight);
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
