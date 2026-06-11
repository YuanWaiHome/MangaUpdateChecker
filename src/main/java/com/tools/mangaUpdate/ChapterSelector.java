package com.tools.mangaUpdate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 依 manga-download.json 的 {@code chapters} 欄位篩選要下載的話數。
 */
public final class ChapterSelector {

	private static final Logger log = LoggerFactory.getLogger(ChapterSelector.class);
	private static final Pattern RANGE = Pattern.compile("^(\\d+)\\s*-\\s*(\\d+)$");
	private static final Pattern EPISODE_IN_TITLE = Pattern.compile("第\\s*([0-9０-９]+)\\s*[话話]");

	private ChapterSelector() {
	}

	public static List<ChapterRef> select(List<ChapterRef> all, JsonNode spec) {
		if (all == null || all.isEmpty()) {
			return List.of();
		}
		if (spec == null || spec.isNull()) {
			return List.copyOf(all);
		}
		if (spec.isTextual()) {
			return selectFromText(all, spec.asText().trim());
		}
		if (spec.isInt() || spec.isLong()) {
			return latest(all, spec.asInt());
		}
		if (spec.isArray()) {
			return selectFromArray(all, spec);
		}
		log.warn("無法辨識的 chapters 設定：{}，改為下載全部", spec);
		return List.copyOf(all);
	}

	private static List<ChapterRef> selectFromText(List<ChapterRef> all, String text) {
		if (text.isEmpty() || "all".equalsIgnoreCase(text)) {
			return List.copyOf(all);
		}
		if ("latest".equalsIgnoreCase(text)) {
			return latest(all, 1);
		}
		Matcher m = RANGE.matcher(text);
		if (m.matches()) {
			int from = Integer.parseInt(m.group(1));
			int to = Integer.parseInt(m.group(2));
			if (from > to) {
				int tmp = from;
				from = to;
				to = tmp;
			}
			return byIndexRange(all, from, to);
		}
		try {
			int n = Integer.parseInt(text);
			if (n > 0) {
				return latest(all, n);
			}
		} catch (NumberFormatException ignore) {
			// not a plain number
		}
		return byTitleKeywords(all, List.of(text));
	}

	private static List<ChapterRef> selectFromArray(List<ChapterRef> all, JsonNode array) {
		List<Integer> indices = new ArrayList<>();
		List<String> keywords = new ArrayList<>();
		for (JsonNode node : array) {
			if (node.isInt() || node.isLong()) {
				indices.add(node.asInt());
			} else if (node.isTextual()) {
				String t = node.asText().trim();
				if (t.matches("\\d+")) {
					indices.add(Integer.parseInt(t));
				} else {
					keywords.add(t);
				}
			}
		}
		if (!indices.isEmpty() && keywords.isEmpty()) {
			return byIndices(all, indices);
		}
		if (!keywords.isEmpty() && indices.isEmpty()) {
			return byTitleKeywords(all, keywords);
		}
		Set<ChapterRef> merged = new HashSet<>();
		if (!indices.isEmpty()) {
			merged.addAll(byIndices(all, indices));
		}
		if (!keywords.isEmpty()) {
			merged.addAll(byTitleKeywords(all, keywords));
		}
		List<ChapterRef> out = new ArrayList<>();
		for (ChapterRef c : all) {
			if (merged.contains(c)) {
				out.add(c);
			}
		}
		return out;
	}

	private static List<ChapterRef> latest(List<ChapterRef> all, int count) {
		int n = Math.max(1, Math.min(count, all.size()));
		return List.copyOf(all.subList(0, n));
	}

	private static List<ChapterRef> byIndexRange(List<ChapterRef> all, int from, int to) {
		List<Integer> indices = new ArrayList<>();
		for (int i = from; i <= to; i++) {
			indices.add(i);
		}
		return byIndices(all, indices);
	}

	private static List<ChapterRef> byIndices(List<ChapterRef> all, List<Integer> indices) {
		List<ChapterRef> out = new ArrayList<>();
		for (int idx : indices) {
			if (idx < 1 || idx > all.size()) {
				log.warn("章節序號 {} 超出範圍（共 {} 話），已略過", idx, all.size());
				continue;
			}
			out.add(all.get(idx - 1));
		}
		return out;
	}

	private static List<ChapterRef> byTitleKeywords(List<ChapterRef> all, List<String> keywords) {
		List<ChapterRef> out = new ArrayList<>();
		for (ChapterRef c : all) {
			String title = c.title() != null ? c.title() : "";
			for (String kw : keywords) {
				if (!kw.isEmpty() && titleMatchesKeyword(title, kw)) {
					out.add(c);
					break;
				}
			}
		}
		if (out.isEmpty()) {
			log.warn("找不到標題符合 {} 的章節。{}", keywords, describeListForKeywordMiss(all, keywords));
		}
		return out;
	}

	private static String describeListForKeywordMiss(List<ChapterRef> all, List<String> keywords) {
		StringBuilder sb = new StringBuilder();
		sb.append("前 8 筆：").append(previewTitles(all, 8));
		int minEp = Integer.MAX_VALUE;
		int maxEp = Integer.MIN_VALUE;
		for (ChapterRef c : all) {
			Integer ep = parseEpisodeNumber(c.title());
			if (ep != null) {
				minEp = Math.min(minEp, ep);
				maxEp = Math.max(maxEp, ep);
			}
		}
		if (minEp != Integer.MAX_VALUE) {
			sb.append("；列表話數約第 ").append(minEp).append("–").append(maxEp)
					.append(" 话（共 ").append(all.size()).append(" 筆）");
		}
		int tail = Math.min(3, all.size());
		if (tail > 0) {
			sb.append("；最末 ").append(tail).append(" 筆：");
			for (int i = all.size() - tail; i < all.size(); i++) {
				ChapterRef c = all.get(i);
				sb.append("[").append(c.indexOneBased()).append("] ")
						.append(c.title() != null ? c.title() : "(無標題)");
				if (i < all.size() - 1) {
					sb.append(", ");
				}
			}
		}
		for (String kw : keywords) {
			Matcher m = EPISODE_IN_TITLE.matcher(kw);
			if (m.find() && minEp != Integer.MAX_VALUE) {
				int want = Integer.parseInt(toAsciiDigits(m.group(1)));
				if (want < minEp || want > maxEp) {
					sb.append("；「").append(kw).append("」不在此範圍內（可能抓到其他漫畫連結，或章節列表未載全）");
				}
			}
		}
		return sb.toString();
	}

	private static Integer parseEpisodeNumber(String title) {
		if (title == null || title.isBlank()) {
			return null;
		}
		Matcher m = EPISODE_IN_TITLE.matcher(title);
		if (!m.find()) {
			return null;
		}
		try {
			return Integer.parseInt(toAsciiDigits(m.group(1)));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static List<String> previewTitles(List<ChapterRef> all, int n) {
		List<String> parts = new ArrayList<>();
		int limit = Math.min(n, all.size());
		for (int i = 0; i < limit; i++) {
			ChapterRef c = all.get(i);
			parts.add("[" + c.indexOneBased() + "] " + (c.title() != null ? c.title() : "(無標題)"));
		}
		return parts;
	}

	/**
	 * 比對章節連結文字：統一 话/話、全形數字、空白後再比；並支援第2话與第02话。
	 */
	static boolean titleMatchesKeyword(String rawTitle, String rawKw) {
		if (rawKw == null || rawKw.isEmpty()) {
			return false;
		}
		String titleN = normalizeForMatch(rawTitle);
		String kwN = normalizeForMatch(rawKw);
		if (!titleN.isEmpty() && !kwN.isEmpty() && titleN.contains(kwN)) {
			return true;
		}
		Matcher mEp = Pattern.compile("第\\s*([0-9０-９]+)\\s*[话話話]").matcher(rawKw);
		if (mEp.find()) {
			String n = toAsciiDigits(mEp.group(1));
			Pattern flex = Pattern.compile("第\\s*0*" + n + "\\s*[话話話]");
			if (flex.matcher(rawTitle).find()) {
				return true;
			}
			if (flex.matcher(normalizeForMatch(rawTitle)).find()) {
				return true;
			}
		}
		String digitsOnly = rawKw.replaceAll("[^0-9０-９]", "");
		if (!digitsOnly.isEmpty()) {
			String asciiDigits = toAsciiDigits(digitsOnly);
			Pattern numPat = Pattern.compile("第\\s*0*" + Pattern.quote(asciiDigits) + "\\s*[话話話]");
			if (numPat.matcher(rawTitle).find()) {
				return true;
			}
		}
		return false;
	}

	private static String normalizeForMatch(String s) {
		if (s == null) {
			return "";
		}
		String t = s.replace('\uFEFF', ' ').trim();
		t = toAsciiDigits(t);
		t = t.replace('話', '话');
		t = t.replaceAll("\\s+", "");
		return t;
	}

	private static String toAsciiDigits(String s) {
		StringBuilder sb = new StringBuilder();
		for (char c : s.toCharArray()) {
			if (c >= '０' && c <= '９') {
				sb.append((char) ('0' + (c - '０')));
			} else {
				sb.append(c);
			}
		}
		return sb.toString();
	}
}
