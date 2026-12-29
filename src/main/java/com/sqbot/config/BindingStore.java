package com.sqbot.config;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sqbot.SqBotMod;
import com.sqbot.util.Json;

/**
 * 玩家 -> 专属出货假人名字 的绑定（config/sqbot/sq_bindings.json）。
 *
 * <p>取货固定由常驻拾取假人 sqbot 完成；绑定了专属假人的玩家，取到的货装进自己绑定的假人，
 * 没绑定的玩家装进默认的 bot1、bot2……。绑定关系会写进 json，重启不丢。</p>
 */
public final class BindingStore {
	public static final String DEFAULT_PICKER = "sqbot";

	private static final Map<UUID, String> BINDINGS = new HashMap<>();

	private BindingStore() {
	}

	public static Path file() {
		return Json.configFile("sq_bindings.json");
	}

	/**
	 * 玩家绑定的专属出货假人名字；没绑定返回 null（用 bot1、bot2……）。
	 */
	public static String cargoOf(UUID playerId) {
		return BINDINGS.get(playerId);
	}

	/** 所有玩家绑定的专属出货假人名字（小写、去重）；给重启后的首次兼容认领用。 */
	public static Set<String> boundCargoNames() {
		Set<String> names = new HashSet<>();
		for (String name : BINDINGS.values()) {
			if (name != null && !name.isBlank()) {
				names.add(name.toLowerCase(Locale.ROOT));
			}
		}
		return names;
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
