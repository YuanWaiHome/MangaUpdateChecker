package com.tools.mangaUpdate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 一筆要追蹤的漫畫資料。
 * 可從 manga-list.json 或 manga-list.txt 載入。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MangaInfo {

	/** 顯示用名稱（可省略，未填時會用網站抓到的標題）。 */
	private String name;

	/** 漫畫詳情頁網址，例如 https://m.happymh.com/manga/xxx */
	private String url;

	public MangaInfo() {
	}

	public MangaInfo(String name, String url) {
		this.name = name;
		this.url = url;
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

	public String displayName() {
		return (name == null || name.isBlank()) ? url : name;
	}
}
