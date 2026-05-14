package com.tools.mangaUpdate;

import java.time.LocalDate;

/**
 * 單一漫畫的爬取結果。
 */
public class UpdateResult {

	public enum Status {
		/** 在指定天數內有更新。 */
		UPDATED_RECENTLY,
		/** 抓到了資料，但更新時間早於指定天數。 */
		NO_RECENT_UPDATE,
		/** 抓到網頁，但無法解析出日期。 */
		DATE_UNPARSEABLE,
		/** 整個流程出錯。 */
		ERROR
	}

	private final MangaInfo manga;
	private String siteTitle;
	private String latestChapter;
	private String latestChapterUrl;
	/** 從頁面抓到的原始日期字串（例如 "今天"、"2 天前"、"2026-05-12"）。 */
	private String rawDateText;
	private LocalDate latestChapterDate;
	private Status status = Status.ERROR;
	private String errorMessage;

	public UpdateResult(MangaInfo manga) {
		this.manga = manga;
	}

	public MangaInfo getManga() {
		return manga;
	}

	public String getSiteTitle() {
		return siteTitle;
	}

	public void setSiteTitle(String siteTitle) {
		this.siteTitle = siteTitle;
	}

	public String getLatestChapter() {
		return latestChapter;
	}

	public void setLatestChapter(String latestChapter) {
		this.latestChapter = latestChapter;
	}

	public String getLatestChapterUrl() {
		return latestChapterUrl;
	}

	public void setLatestChapterUrl(String latestChapterUrl) {
		this.latestChapterUrl = latestChapterUrl;
	}

	public String getRawDateText() {
		return rawDateText;
	}

	public void setRawDateText(String rawDateText) {
		this.rawDateText = rawDateText;
	}

	public LocalDate getLatestChapterDate() {
		return latestChapterDate;
	}

	public void setLatestChapterDate(LocalDate latestChapterDate) {
		this.latestChapterDate = latestChapterDate;
	}

	public Status getStatus() {
		return status;
	}

	public void setStatus(Status status) {
		this.status = status;
	}

	public String getErrorMessage() {
		return errorMessage;
	}

	public void setErrorMessage(String errorMessage) {
		this.errorMessage = errorMessage;
	}

	public String displayTitle() {
		if (manga.getName() != null && !manga.getName().isBlank()) {
			return manga.getName();
		}
		if (siteTitle != null && !siteTitle.isBlank()) {
			return siteTitle;
		}
		return manga.getUrl();
	}
}
