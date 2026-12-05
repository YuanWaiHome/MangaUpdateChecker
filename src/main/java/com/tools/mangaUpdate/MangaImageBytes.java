package com.tools.mangaUpdate;

import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.microsoft.playwright.Page;

/**
 * 辨識漫畫 CDN 常見格式（含 AVIF / WebP），並透過瀏覽器轉成 JPEG 供 ImageIO 合併。
 */
public final class MangaImageBytes {

	private MangaImageBytes() {
	}

	public static String detectFormat(byte[] data) {
		if (data == null || data.length < 12) {
			return "unknown";
		}
		if (data[0] == (byte) 0xFF && data[1] == (byte) 0xD8) {
			return "jpeg";
		}
		if (data[0] == (byte) 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47) {
			return "png";
		}
		if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
				&& data.length > 11 && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
			return "webp";
		}
		if (data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
			String brand = new String(data, 8, Math.min(4, data.length - 8), java.nio.charset.StandardCharsets.US_ASCII)
					.toLowerCase(Locale.ROOT);
			if (brand.startsWith("avif") || containsAscii(data, "avif") || containsAscii(data, "avis")) {
				return "avif";
			}
			if (brand.startsWith("heic") || brand.startsWith("heix") || containsAscii(data, "heic")) {
				return "heic";
			}
		}
		if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F') {
			return "gif";
		}
		return "unknown";
	}

	public static boolean isJpeg(byte[] data) {
		return "jpeg".equals(detectFormat(data));
	}

	public static String extensionForFormat(String format) {
		return switch (format) {
			case "jpeg" -> ".jpg";
			case "png" -> ".png";
			case "webp" -> ".webp";
			case "avif" -> ".avif";
			case "gif" -> ".gif";
			default -> ".img";
		};
	}

	public static String mimeForFormat(String format) {
		return switch (format) {
			case "jpeg" -> "image/jpeg";
			case "png" -> "image/png";
			case "webp" -> "image/webp";
			case "avif" -> "image/avif";
			case "heic" -> "image/heic";
			case "gif" -> "image/gif";
			default -> "application/octet-stream";
		};
	}

	/**
	 * 將任意瀏覽器可解碼的圖片位元組轉成 JPEG（合併與存檔用）。
	 */
	public static byte[] toJpegViaBrowser(Page page, byte[] raw) throws Exception {
		return toJpegViaBrowser(page, raw, 0.92);
	}

	public static byte[] toJpegViaBrowser(Page page, byte[] raw, double jpegQuality) throws Exception {
		if (isJpeg(raw)) {
			return raw;
		}
		double quality = jpegQuality > 0 && jpegQuality <= 1 ? jpegQuality : 0.92;
		String format = detectFormat(raw);
		String mime = mimeForFormat(format);
		String base64 = Base64.getEncoder().encodeToString(raw);
		Object result = page.evaluate(
				"""
						async ({ base64, mime, quality }) => {
						  const dataUrl = `data:${mime};base64,${base64}`;
						  const img = await new Promise((resolve, reject) => {
						    const i = new Image();
						    i.onload = () => resolve(i);
						    i.onerror = () => reject(new Error('image decode failed'));
						    i.src = dataUrl;
						  });
						  const canvas = document.createElement('canvas');
						  canvas.width = img.naturalWidth;
						  canvas.height = img.naturalHeight;
						  const ctx = canvas.getContext('2d');
						  ctx.fillStyle = '#ffffff';
						  ctx.fillRect(0, 0, canvas.width, canvas.height);
						  ctx.drawImage(img, 0, 0);
						  const blob = await new Promise((resolve, reject) => {
						    canvas.toBlob(
						      b => (b ? resolve(b) : reject(new Error('toBlob failed'))),
						      'image/jpeg',
						      quality
						    );
						  });
						  const ab = await blob.arrayBuffer();
						  return Array.from(new Uint8Array(ab));
						}
						""",
				Map.of("base64", base64, "mime", mime, "quality", quality));
		return toByteArray(result);
	}

	@SuppressWarnings("unchecked")
	private static byte[] toByteArray(Object result) {
		if (!(result instanceof List<?> list) || list.isEmpty()) {
			throw new IllegalStateException("瀏覽器轉檔未回傳資料");
		}
		byte[] bytes = new byte[list.size()];
		for (int i = 0; i < list.size(); i++) {
			Object n = list.get(i);
			bytes[i] = (byte) (n instanceof Number num ? num.intValue() : 0);
		}
		return bytes;
	}

	private static boolean containsAscii(byte[] data, String token) {
		String s = new String(data, 0, Math.min(data.length, 64), java.nio.charset.StandardCharsets.US_ASCII)
				.toLowerCase(Locale.ROOT);
		return s.contains(token);
	}
}
