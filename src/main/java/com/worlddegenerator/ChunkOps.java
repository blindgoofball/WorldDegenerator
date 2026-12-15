package com.worlddegenerator;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Scanning (background thread) and deleting (server thread) chunks. */
final class ChunkOps {
	private ChunkOps() {}

	record Match(ChunkPos pos, long bytes) {}

	/** matches: chunks passing every filter; bytes are region data of chunk + entities + poi. */
	record ScanResult(List<Match> matches, int kept, int notGenerated) {}

	record DeleteResult(int deleted, int skippedLoaded, long bytesFreed, LongSet regions) {}

	private static Path dimensionDir(ServerLevel level) {
		return DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT));
	}

	/** Blocking; call off the server thread. */
	static ScanResult scan(ServerLevel level, Selection sel) {
		Path dim = dimensionDir(level);
		RegionSizes chunks = new RegionSizes(dim.resolve("region"));
		RegionSizes entities = new RegionSizes(dim.resolve("entities"));
		RegionSizes poi = new RegionSizes(dim.resolve("poi"));
		ChunkMap map = level.getChunkSource().chunkMap;

		List<Match> matches = new ArrayList<>();
		int kept = 0, missing = 0;
		for (int x = sel.minX(); x <= sel.maxX(); x++) {
			for (int z = sel.minZ(); z <= sel.maxZ(); z++) {
				ChunkPos pos = new ChunkPos(x, z);
				Optional<CompoundTag> tag = map.read(pos).join();
				if (tag.isEmpty()) {
					missing++;
					continue;
				}
				// A chunk with no InhabitedTime tag has never been inhabited.
				long inhabited = tag.get().getLongOr("InhabitedTime", 0L);
				if (sel.maxInhabited() == null || inhabited <= sel.maxInhabited()) {
					matches.add(new Match(pos, chunks.bytes(pos) + entities.bytes(pos) + poi.bytes(pos)));
				} else {
					kept++;
				}
			}
		}
		return new ScanResult(matches, kept, missing);
	}

	static int countLoaded(ServerLevel level, List<Match> matches) {
		ChunkMap map = level.getChunkSource().chunkMap;
		int loaded = 0;
		for (Match m : matches) {
			if (map.getUpdatingChunkIfPresent(m.pos().pack()) != null) loaded++;
		}
		return loaded;
	}

	static long bytesOfUnloaded(ServerLevel level, List<Match> matches) {
		ChunkMap map = level.getChunkSource().chunkMap;
		long bytes = 0;
		for (Match m : matches) {
			if (map.getUpdatingChunkIfPresent(m.pos().pack()) == null) bytes += m.bytes();
		}
		return bytes;
	}

	/**
	 * Must run on the server thread. Chunks currently held in memory are skipped. Deleted chunks
	 * regenerate the next time they are loaded. {@code done} is completed once all writes finished.
	 */
	static DeleteResult delete(ServerLevel level, List<Match> matches, CompletableFuture<Void> done) {
		ChunkMap map = level.getChunkSource().chunkMap;
		PoiManager poiManager = map.getPoiManager();
		SimpleRegionStorage entityStore = ((EntityStorage) level.getEntityManager().permanentStorage).simpleRegionStorage;
		SimpleRegionStorage poiStore = ((SectionStorage<?, ?>) poiManager).simpleRegionStorage;

		List<CompletableFuture<Void>> writes = new ArrayList<>();
		int deleted = 0, skipped = 0;
		long freed = 0;
		LongSet regions = new LongOpenHashSet();
		for (Match m : matches) {
			ChunkPos pos = m.pos();
			if (map.getUpdatingChunkIfPresent(pos.pack()) != null) {
				skipped++;
				continue;
			}
			// POI sections stay cached in memory after a chunk unloads; drop them or they'd
			// be reused by the regenerated chunk.
			LongArrayList keys = new LongArrayList();
			for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
				keys.add(net.minecraft.core.SectionPos.asLong(pos.x(), y, pos.z()));
			}
			keys.forEach(((SectionStorage<?, ?>) poiManager).storage::remove);
			((SectionStorage<?, ?>) poiManager).loadedChunks.remove(pos.pack());
			poiManager.loadedChunks.remove(pos.pack());
			((SectionStorage<?, ?>) poiManager).dirtyChunks.remove(pos.pack());

			writes.add(map.write(pos, IOWorker.STORE_EMPTY));
			writes.add(entityStore.write(pos, IOWorker.STORE_EMPTY));
			writes.add(poiStore.write(pos, IOWorker.STORE_EMPTY));
			regions.add(ChunkPos.pack(pos.getRegionX(), pos.getRegionZ()));
			deleted++;
			freed += m.bytes();
		}
		CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).whenComplete((v, t) -> {
			if (t != null) done.completeExceptionally(t); else done.complete(null);
		});
		return new DeleteResult(deleted, skipped, freed, regions);
	}

	/**
	 * Compacts the region files touched by a deletion in the chunk, entity and POI storages.
	 * Completes with the total bytes reclaimed on disk.
	 */
	static CompletableFuture<Long> compact(ServerLevel level, LongSet regions) {
		ChunkMap map = level.getChunkSource().chunkMap;
		SimpleRegionStorage entityStore = ((EntityStorage) level.getEntityManager().permanentStorage).simpleRegionStorage;
		SimpleRegionStorage poiStore = ((SectionStorage<?, ?>) map.getPoiManager()).simpleRegionStorage;

		List<CompletableFuture<Long>> tasks = new ArrayList<>();
		for (long key : regions) {
			for (SimpleRegionStorage storage : List.of(map, entityStore, poiStore)) {
				tasks.add(RegionCompactor.compact(storage, ChunkPos.getX(key), ChunkPos.getZ(key)));
			}
		}
		return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new))
			.thenApply(v -> tasks.stream().mapToLong(CompletableFuture::join).sum());
	}
}
