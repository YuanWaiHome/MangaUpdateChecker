package com.tools.mangaUpdate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 詳情頁原始列表多為「新話在前」；下載設定若用數字序號，可透過本類切換語意。
 */
public final class ChapterOrder {

	private static final Logger log = LoggerFactory.getLogger(ChapterOrder.class);

	private ChapterOrder() {
	}

	/**
	 * @param order {@code newestFirst}（預設）：1＝列表第 1 筆＝最新話；{@code oldestFirst}：1＝最舊話（由尾端往回數的顯示順序）
	 */
	public static List<ChapterRef> applyIndexOrder(List<ChapterRef> all, String order) {
		if (all == null || all.isEmpty()) {
			return all;
		}
		if (order == null || order.isBlank() || "newestFirst".equalsIgnoreCase(order.trim())) {
			return all;
		}
		if ("oldestFirst".equalsIgnoreCase(order.trim())) {
			List<ChapterRef> rev = new ArrayList<>(all);
			Collections.reverse(rev);
			List<ChapterRef> out = new ArrayList<>();
			for (int i = 0; i < rev.size(); i++) {
				ChapterRef c = rev.get(i);
				out.add(new ChapterRef(i + 1, c.title(), c.url()));
			}
			log.info("   章節序號已改為 oldestFirst（1＝最舊話），共 {} 話", out.size());
			return out;
		}
		log.warn("未知 chapterIndexOrder「{}」，沿用網站列表順序（newestFirst）", order);
		return all;
	}
}
