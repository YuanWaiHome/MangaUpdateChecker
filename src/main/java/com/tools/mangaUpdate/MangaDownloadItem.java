package com.tools.mangaUpdate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * manga-download.json 內單筆下載任務。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MangaDownloadItem {

	/** 顯示名稱（可省略，會用網站標題或 URL）。 */
	private String name;

	/** 漫畫詳情頁，或直接填某一話的閱讀頁 URL。 */
	private String url;

	/**
	 * 要下載哪些話（可省略，預設 all）。支援：
	 * <ul>
	 *   <li>{@code "all"} — 詳情頁上列出的全部章節</li>
	 *   <li>{@code "latest"} 或整數 {@code 3} — 最新 N 話（列表第 1 話起算）</li>
	 *   <li>{@code "1-5"} — 依列表順序的第 1～5 話（新話通常為 1）</li>
	 *   <li>{@code [1, 3, 5]} — 指定序號</li>
	 *   <li>{@code ["第198话", "第199话"]} — 依連結上顯示的標題比對（已統一 话/話、空白、第02话）</li>
	 * </ul>
	 */
	private JsonNode chapters;

	/**
	 * 覆寫 {@link MangaDownloadConfig#getChapterIndexOrder()}。見該欄說明。
	 */
	private String chapterIndexOrder;

	/** 覆寫全域：是否合併成垂直長圖（null = 沿用 manga-download.json 根設定）。 */
	private Boolean mergeVertical;

	public MangaDownloadItem() {
	}

	public MangaDownloadItem(String name, String url, JsonNode chapters) {
		this.name = name;
		this.url = url;
		this.chapters = chapters;
	}

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getUrl() {
		return url;
	}

	public void setUrl(String url) {
		this.url = url;
	}

	public JsonNode getChapters() {
		return chapters;
	}

	public void setChapters(JsonNode chapters) {
		this.chapters = chapters;
	}

	public Boolean getMergeVertical() {
		return mergeVertical;
	}

	public void setMergeVertical(Boolean mergeVertical) {
		this.mergeVertical = mergeVertical;
	}

	public String getChapterIndexOrder() {
		return chapterIndexOrder;
	}

	public void setChapterIndexOrder(String chapterIndexOrder) {
		this.chapterIndexOrder = chapterIndexOrder;
	}

	public String displayName() {
		return (name == null || name.isBlank()) ? url : name;
	}

	public boolean isChapterPageUrl() {
		if (url == null) {
			return false;
		}
		String u = url.toLowerCase();
		return u.contains("/reads/") || u.contains("/mangaread/")
				|| WebtoonsScraper.isWebtoonViewerUrl(url)
				|| HipMhScraper.isHipMhChapterUrl(url);
	}
}
