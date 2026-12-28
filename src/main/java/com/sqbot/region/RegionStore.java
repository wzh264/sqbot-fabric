package com.sqbot.region;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sqbot.util.Json;

import net.minecraft.core.BlockPos;

/**
 * 拾取区域的内存列表 + JSON 持久化（config/sqbot/sq_regions.json）。
 *
 * <p>只持久化坐标和注释，不保存任何箱子内容。</p>
 */
public final class RegionStore {
	private static final List<WarehouseRegion> REGIONS = new ArrayList<>();

	private RegionStore() {
	}

	public static List<WarehouseRegion> regions() {
		return Collections.unmodifiableList(REGIONS);
	}

	public static Path file() {
		return Json.configFile("sq_regions.json");
	}

	public static WarehouseRegion add(BlockPos a, BlockPos b, String comment, String dimension) {
		WarehouseRegion region = new WarehouseRegion(a, b, comment, dimension);
		REGIONS.add(region);
		save();
		return region;
	}

	public static WarehouseRegion removeAt(int index) {
		if (index < 0 || index >= REGIONS.size()) {
			return null;
		}
		WarehouseRegion removed = REGIONS.remove(index);
		save();
		return removed;
	}

	/**
	 * 原地替换某个区域的坐标/大小/注释，序号不变，立即写回配置文件。
	 */
	public static WarehouseRegion replaceAt(int index, BlockPos a, BlockPos b, String comment, String dimension) {
		if (index < 0 || index >= REGIONS.size()) {
			return null;
		}
		WarehouseRegion region = new WarehouseRegion(a, b, comment, dimension);
		REGIONS.set(index, region);
		save();
		return region;
	}

	public static boolean containsAny(BlockPos pos, String dimension) {
		for (WarehouseRegion region : REGIONS) {
			if (region.sameDimension(dimension) && region.contains(pos)) {
				return true;
			}
		}
		return false;
	}

	public static List<WarehouseRegion> inDimension(String dimension) {
		List<WarehouseRegion> out = new ArrayList<>();
		for (WarehouseRegion region : REGIONS) {
			if (region.sameDimension(dimension)) {
				out.add(region);
			}
		}
		return out;
	}

	public static void load() {
		REGIONS.clear();
		JsonObject root = Json.read(file());
		JsonElement array = root.get("regions");
		if (array == null || !array.isJsonArray()) {
			return;
		}
		for (JsonElement element : array.getAsJsonArray()) {
			if (!element.isJsonObject()) {
				continue;
			}
			JsonObject object = element.getAsJsonObject();
			try {
				int x1 = object.get("x1").getAsInt();
				int y1 = object.get("y1").getAsInt();
				int z1 = object.get("z1").getAsInt();
				int x2 = object.get("x2").getAsInt();
				int y2 = object.get("y2").getAsInt();
				int z2 = object.get("z2").getAsInt();
				String comment = object.has("comment") ? object.get("comment").getAsString() : "";
				String dimension = object.has("dimension") ? object.get("dimension").getAsString() : "";
				REGIONS.add(new WarehouseRegion(x1, y1, z1, x2, y2, z2, comment, dimension));
			} catch (RuntimeException e) {
				com.sqbot.SqBotMod.LOGGER.warn("跳过一条无效的区域记录: {}", object, e);
			}
		}
	}

	public static void save() {
		JsonObject root = new JsonObject();
		JsonArray array = new JsonArray();
		for (WarehouseRegion region : REGIONS) {
			JsonObject object = new JsonObject();
			object.addProperty("x1", region.minX());
			object.addProperty("y1", region.minY());
			object.addProperty("z1", region.minZ());
			object.addProperty("x2", region.maxX());
			object.addProperty("y2", region.maxY());
			object.addProperty("z2", region.maxZ());
			object.addProperty("comment", region.comment());
			object.addProperty("dimension", region.dimension());
			array.add(object);
		}
		root.add("regions", array);
		Json.write(file(), root);
	}
}
