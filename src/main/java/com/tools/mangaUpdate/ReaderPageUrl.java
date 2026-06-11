package com.tools.mangaUpdate;

/**
 * 報告／郵件中的網址：使用清單 JSON 的漫畫詳情頁（不帶話次）。
 */
public final class ReaderPageUrl {

	private ReaderPageUrl() {
	}

	public static String forReport(UpdateResult result) {
		return result.getManga().getUrl();
	}
}
