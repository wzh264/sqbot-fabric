package com.sqbot.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sqbot.SqBotMod;

/**
 * 简单的 JSON 读写工具，写盘时先写临时文件再原子替换，避免半截文件。
 */
public final class Json {
	public static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private Json() {
	}

	public static Path configFile(String fileName) {
		Path dir = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("sqbot");
		try {
			Files.createDirectories(dir);
		} catch (IOException e) {
			SqBotMod.LOGGER.error("无法创建配置目录 {}", dir, e);
		}
		return dir.resolve(fileName);
	}

	public static JsonObject read(Path path) {
		if (!Files.exists(path)) {
			return new JsonObject();
		}
		try {
			String text = Files.readString(path, StandardCharsets.UTF_8);
			if (text.isBlank()) {
				return new JsonObject();
			}
			return JsonParser.parseString(text).getAsJsonObject();
		} catch (Exception e) {
			SqBotMod.LOGGER.error("读取配置失败 {}", path, e);
			return new JsonObject();
		}
	}

	public static void write(Path path, JsonObject object) {
		try {
			Files.createDirectories(path.getParent());
			Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
			Files.writeString(tmp, GSON.toJson(object), StandardCharsets.UTF_8);
			try {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException atomicUnsupported) {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			SqBotMod.LOGGER.error("写入配置失败 {}", path, e);
		}
	}
}
