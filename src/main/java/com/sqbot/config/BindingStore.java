package com.sqbot.config;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sqbot.SqBotMod;
import com.sqbot.util.Json;

/**
 * 玩家 -> 专属拾取假人名字 的绑定（config/sqbot/sq_bindings.json）。
 *
 * <p>绑定了专属假人的玩家，发起的拾取任务都由自己绑定的假人去开箱；
 * 未绑定的玩家统一使用默认的 sqbot。绑定关系会写进 json，重启不丢。</p>
 */
public final class BindingStore {
	public static final String DEFAULT_PICKER = "sqbot";

	private static final Map<UUID, String> BINDINGS = new HashMap<>();

	private BindingStore() {
	}

	public static Path file() {
		return Json.configFile("sq_bindings.json");
	}

	public static String pickerOf(UUID playerId) {
		return BINDINGS.getOrDefault(playerId, DEFAULT_PICKER);
	}

	public static boolean isBound(UUID playerId) {
		return BINDINGS.containsKey(playerId);
	}

	public static boolean set(UUID playerId, String botName) {
		if (!isValidBotName(botName)) {
			return false;
		}
		BINDINGS.put(playerId, botName);
		save();
		return true;
	}

	public static void clear(UUID playerId) {
		BINDINGS.remove(playerId);
		save();
	}

	public static boolean isValidBotName(String name) {
		if (name == null || name.isEmpty() || name.length() > 16) {
			return false;
		}
		if (DEFAULT_PICKER.equalsIgnoreCase(name)) {
			return false;
		}
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
			if (!ok) {
				return false;
			}
		}
		return true;
	}

	public static void load() {
		BINDINGS.clear();
		JsonObject root = Json.read(file());
		JsonElement map = root.get("bindings");
		if (map == null || !map.isJsonObject()) {
			return;
		}
		for (Map.Entry<String, JsonElement> entry : map.getAsJsonObject().entrySet()) {
			try {
				BINDINGS.put(UUID.fromString(entry.getKey()), entry.getValue().getAsString());
			} catch (IllegalArgumentException e) {
				SqBotMod.LOGGER.warn("跳过一个无效的玩家 UUID: {}", entry.getKey());
			}
		}
	}

	public static void save() {
		JsonObject root = new JsonObject();
		JsonObject map = new JsonObject();
		for (Map.Entry<UUID, String> entry : BINDINGS.entrySet()) {
			map.addProperty(entry.getKey().toString(), entry.getValue());
		}
		root.add("bindings", map);
		Json.write(file(), root);
	}
}
