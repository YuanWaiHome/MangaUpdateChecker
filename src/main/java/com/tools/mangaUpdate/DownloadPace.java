package com.tools.mangaUpdate;

import java.util.concurrent.ThreadLocalRandom;

import com.microsoft.playwright.Page;

/**
 * 下載節奏：在基準延遲上加隨機抖動，並偶爾插入較長停頓，讓請求間隔較像真人閱讀。
 */
public final class DownloadPace {

	private DownloadPace() {
	}

	/**
	 * @param baseMs   基準毫秒（&lt;=0 表示不停留）
	 * @param jitterMs 抖動幅度；實際延遲約為 {@code base ± jitter/2}
	 */
	public static int jitteredMs(int baseMs, int jitterMs) {
		if (baseMs <= 0) {
			return 0;
		}
		if (jitterMs <= 0) {
			return baseMs;
		}
		int half = jitterMs / 2;
		int delta = ThreadLocalRandom.current().nextInt(jitterMs + 1) - half;
		return Math.max(50, baseMs + delta);
	}

	/** 約每 {@code everyN} 張插入一次較長「閱讀停頓」（1.5～3.5 秒）。 */
	public static int readingPauseMs(int imageIndex, int everyN) {
		int n = Math.max(4, everyN);
		if (imageIndex <= 0 || imageIndex % n != 0) {
			return 0;
		}
		return 1500 + ThreadLocalRandom.current().nextInt(2001);
	}

	public static void pause(Page page, int baseMs, int jitterMs) {
		int ms = jitteredMs(baseMs, jitterMs);
		if (ms > 0 && page != null) {
			page.waitForTimeout(ms);
		}
	}

	public static void pauseThread(int baseMs, int jitterMs) throws InterruptedException {
		int ms = jitteredMs(baseMs, jitterMs);
		if (ms > 0) {
			Thread.sleep(ms);
		}
	}

	public static void pausePageExtra(Page page, int extraMs) {
		if (extraMs > 0 && page != null) {
			page.waitForTimeout(extraMs);
		}
	}
}
