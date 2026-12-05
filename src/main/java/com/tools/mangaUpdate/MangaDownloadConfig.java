package com.tools.mangaUpdate;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * manga-download.json 根設定。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MangaDownloadConfig {

	/** 下載根目錄（每部漫畫會再建子資料夾）。 */
	private String outputDir = "./downloads";

	/** 每話之間停留毫秒（預設偏像讀完一話再換下一話）。 */
	private int chapterDelayMs = 8000;

	/** 每張圖／每次捲動之間停留毫秒（預設偏像往下滑閱讀）。 */
	private int imageDelayMs = 1000;

	/**
	 * 延遲隨機抖動毫秒：實際等待約 {@code delay ± jitter/2}，避免固定節拍。
	 * 設 0 關閉抖動。
	 */
	private int delayJitterMs = 400;

	/**
	 * 是否模擬閱讀捲動（進頁後停一下、逐張 scrollIntoView，再下載）。
	 * Webtoons／HappyMh 下載都會套用。
	 */
	private boolean humanLikeScroll = true;

	/**
	 * 是否將每話的多張切片垂直合併成長圖（韓漫直向閱讀）。
	 * 單筆 {@link MangaDownloadItem#getMergeVertical()} 可覆寫此預設。
	 */
	private boolean mergeVertical = false;

	/** 合併後是否刪除原始切片（001.jpg …）。 */
	private boolean deletePartsAfterMerge = false;

	/** 合併檔主檔名（不含副檔名），預設 merged → merged.jpg。 */
	private String mergedFileName = "merged";

	/**
	 * 單張長圖最大高度（像素）。超過時自動拆成 merged-01.jpg、merged-02.jpg …
	 * 避免單檔過大或記憶體不足。
	 */
	private int mergeStripMaxHeight = 28000;

	/** 合併輸出 JPEG 品質（0.1～1.0）。 */
	private double mergeJpegQuality = 0.92;

	/**
	 * 數字序號語意：{@code newestFirst}＝與網站相同（1＝列表第一筆＝通常最新）；
	 * {@code oldestFirst}＝反轉後再算序號（1＝最舊話、適合「第 2 话＝第二話」）。
	 */
	private String chapterIndexOrder = "newestFirst";

	private List<MangaDownloadItem> items = new ArrayList<>();

	public String getOutputDir() {
		return outputDir;
	}

	public void setOutputDir(String outputDir) {
		this.outputDir = outputDir;
	}

	public int getChapterDelayMs() {
		return chapterDelayMs;
	}

	public void setChapterDelayMs(int chapterDelayMs) {
		this.chapterDelayMs = chapterDelayMs;
	}

	public int getImageDelayMs() {
		return imageDelayMs;
	}

	public void setImageDelayMs(int imageDelayMs) {
		this.imageDelayMs = imageDelayMs;
	}

	public int getDelayJitterMs() {
		return delayJitterMs;
	}

	public void setDelayJitterMs(int delayJitterMs) {
		this.delayJitterMs = delayJitterMs;
	}

	public boolean isHumanLikeScroll() {
		return humanLikeScroll;
	}

	public void setHumanLikeScroll(boolean humanLikeScroll) {
		this.humanLikeScroll = humanLikeScroll;
	}

	public boolean isMergeVertical() {
		return mergeVertical;
	}

	public void setMergeVertical(boolean mergeVertical) {
		this.mergeVertical = mergeVertical;
	}

	public boolean isDeletePartsAfterMerge() {
		return deletePartsAfterMerge;
	}

	public void setDeletePartsAfterMerge(boolean deletePartsAfterMerge) {
		this.deletePartsAfterMerge = deletePartsAfterMerge;
	}

	public String getMergedFileName() {
		return mergedFileName;
	}

	public void setMergedFileName(String mergedFileName) {
		this.mergedFileName = mergedFileName;
	}

	public int getMergeStripMaxHeight() {
		return mergeStripMaxHeight;
	}

	public void setMergeStripMaxHeight(int mergeStripMaxHeight) {
		this.mergeStripMaxHeight = mergeStripMaxHeight;
	}

	public double getMergeJpegQuality() {
		return mergeJpegQuality;
	}

	public void setMergeJpegQuality(double mergeJpegQuality) {
		this.mergeJpegQuality = mergeJpegQuality;
	}

	public String getChapterIndexOrder() {
		return chapterIndexOrder;
	}

	public void setChapterIndexOrder(String chapterIndexOrder) {
		this.chapterIndexOrder = chapterIndexOrder;
	}

	public List<MangaDownloadItem> getItems() {
		return items;
	}

	public void setItems(List<MangaDownloadItem> items) {
		this.items = items != null ? items : new ArrayList<>();
	}
}
