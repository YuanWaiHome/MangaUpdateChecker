package com.tools.mangaUpdate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public final class MangaDownloadConfigLoader {

	private MangaDownloadConfigLoader() {
	}

	public static MangaDownloadConfig load(Path explicit) throws IOException {
		Path p = explicit != null ? explicit : Paths.get("manga-download.json");
		if (!Files.exists(p)) {
			throw new IOException("找不到下載設定檔：" + p.toAbsolutePath()
					+ "（可複製 manga-download.json.example 並修改）");
		}
		ObjectMapper om = new ObjectMapper()
				.registerModule(new JavaTimeModule())
				.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
		MangaDownloadConfig cfg = om.readValue(p.toFile(), MangaDownloadConfig.class);
		List<MangaDownloadItem> valid = new ArrayList<>();
		for (MangaDownloadItem item : cfg.getItems()) {
			if (item != null && item.getUrl() != null && !item.getUrl().isBlank()) {
				valid.add(item);
			}
		}
		cfg.setItems(valid);
		return cfg;
	}
}
