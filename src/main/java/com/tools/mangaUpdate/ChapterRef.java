package com.tools.mangaUpdate;

/**
 * 漫畫詳情頁上的一個章節連結（列表通常為新話在前）。
 */
public record ChapterRef(int indexOneBased, String title, String url) {

	public String safeFolderName() {
		String t = (title == null || title.isBlank()) ? ("第" + indexOneBased + "话") : title.trim();
		return t.replaceAll("[\\\\/:*?\"<>|]", "_").replaceAll("\\s+", " ");
	}
}
