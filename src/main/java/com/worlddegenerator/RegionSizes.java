package com.worlddegenerator;

import net.minecraft.world.level.ChunkPos;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Reads how many bytes a chunk occupies in a region (.mca) folder, from the region file headers. */
final class RegionSizes {
	private static final int SECTOR = 4096;
	private final Path dir;
	private final Map<Long, int[]> cache = new HashMap<>();

	RegionSizes(Path dir) {
		this.dir = dir;
	}

	long bytes(ChunkPos pos) {
		int rx = pos.x() >> 5, rz = pos.z() >> 5;
		int[] sectors = cache.computeIfAbsent(((long) rx << 32) | (rz & 0xFFFFFFFFL), k -> load(rx, rz));
		return sectors[(pos.x() & 31) + (pos.z() & 31) * 32] * (long) SECTOR;
	}

	private int[] load(int rx, int rz) {
		int[] sectors = new int[1024];
		Path file = dir.resolve("r." + rx + "." + rz + ".mca");
		if (!Files.isRegularFile(file)) return sectors;
		try (InputStream in = Files.newInputStream(file)) {
			byte[] header = in.readNBytes(SECTOR);
			if (header.length < SECTOR) return sectors;
			ByteBuffer buf = ByteBuffer.wrap(header);
			for (int i = 0; i < 1024; i++) {
				sectors[i] = buf.getInt() & 0xFF; // low byte of each entry = sector count
			}
		} catch (IOException e) {
			WorldDegenerator.LOGGER.warn("Could not read region header {}", file, e);
		}
		return sectors;
	}
}
