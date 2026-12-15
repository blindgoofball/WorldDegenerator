package com.worlddegenerator;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Scanning (background thread) and deleting (server thread) chunks. */
final class ChunkOps {
	private ChunkOps() {}

	/** Packed chunk positions and the bytes each occupies on disk (chunk + entities + POI). */
	record ScanResult(long[] positions, long[] bytes, long kept, long notGenerated, long unreadable, long elapsedMs) {
		int count() {
			return positions.length;
		}
	}

	record DeleteResult(int deleted, int skippedLoaded, long bytesFreed, LongSet regions) {}

	private static Path dimensionDir(ServerLevel level) {
		return DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT));
	}

	/** Partial result for one region file. */
	private record RegionScan(LongArrayList positions, LongArrayList bytes, long kept, long missing, long unreadable) {}

	/**
	 * Blocking; call off the server thread. Works region file by region file: the header says which chunks
	 * exist (so empty space costs nothing), chunk data is only read when an inhabited filter needs it, and
	 * regions are scanned in parallel.
	 */
	static ScanResult scan(ServerLevel level, Selection sel) {
		long start = System.nanoTime();
		Path dim = dimensionDir(level);
		ChunkMap map = level.getChunkSource().chunkMap;
		// Make sure chunks the game has already queued for saving are on disk before we read the files.
		map.synchronize(true).join();

		// Chunks last saved at or before this epoch second count as old enough.
		long cutoff = sel.olderThanSeconds() == null ? Long.MAX_VALUE : System.currentTimeMillis() / 1000L - sel.olderThanSeconds();

		List<int[]> regions = new ArrayList<>();
		for (int rx = sel.minX() >> 5; rx <= sel.maxX() >> 5; rx++) {
			for (int rz = sel.minZ() >> 5; rz <= sel.maxZ() >> 5; rz++) {
				regions.add(new int[] {rx, rz});
			}
		}

		int threads = Math.max(2, Runtime.getRuntime().availableProcessors() - 1);
		ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
			Thread t = new Thread(r, "degenerate-scan");
			t.setDaemon(true);
			return t;
		});
		try {
			List<Future<RegionScan>> futures = new ArrayList<>();
			for (int[] r : regions) {
				futures.add(pool.submit(() -> scanRegion(dim, sel, cutoff, r[0], r[1])));
			}
			LongArrayList positions = new LongArrayList();
			LongArrayList bytes = new LongArrayList();
			long kept = 0, missing = 0, unreadable = 0;
			for (Future<RegionScan> f : futures) {
				RegionScan s = f.get();
				positions.addAll(s.positions());
				bytes.addAll(s.bytes());
				kept += s.kept();
				missing += s.missing();
				unreadable += s.unreadable();
			}
			return new ScanResult(positions.toLongArray(), bytes.toLongArray(), kept, missing, unreadable,
				(System.nanoTime() - start) / 1_000_000L);
		} catch (InterruptedException | ExecutionException e) {
			throw new RuntimeException(e.getCause() != null ? e.getCause() : e);
		} finally {
			pool.shutdownNow();
		}
	}

	private static RegionScan scanRegion(Path dim, Selection sel, long cutoff, int rx, int rz) throws IOException {
		int x0 = Math.max(sel.minX(), rx << 5), x1 = Math.min(sel.maxX(), (rx << 5) + 31);
		int z0 = Math.max(sel.minZ(), rz << 5), z1 = Math.min(sel.maxZ(), (rz << 5) + 31);
		long inArea = (long) (x1 - x0 + 1) * (z1 - z0 + 1);

		LongArrayList positions = new LongArrayList();
		LongArrayList bytes = new LongArrayList();
		long kept = 0, unreadable = 0, existing = 0;
		try (RegionReader region = RegionReader.open(dim.resolve("region").resolve("r." + rx + "." + rz + ".mca"))) {
			if (region != null) {
				RegionSizes entities = new RegionSizes(dim.resolve("entities"));
				RegionSizes poi = new RegionSizes(dim.resolve("poi"));
				for (int x = x0; x <= x1; x++) {
					for (int z = z0; z <= z1; z++) {
						int index = (x & 31) + (z & 31) * 32;
						if (!region.has(index)) continue;
						existing++;
						if (sel.isExcluded(x, z)) {
							kept++;
							continue;
						}
						if (sel.olderThanSeconds() != null) {
							long saved = region.lastSaved(index);
							if (saved == RegionReader.UNKNOWN) {
								unreadable++;
								continue; // no timestamp recorded: keep
							}
							if (saved > cutoff) {
								kept++;
								continue;
							}
						}
						if (sel.maxInhabited() != null) {
							long inhabited = region.inhabitedTime(index);
							if (inhabited == RegionReader.UNKNOWN) {
								unreadable++;
								continue; // when in doubt, keep the chunk
							}
							if (inhabited > sel.maxInhabited()) {
								kept++;
								continue;
							}
						}
						ChunkPos pos = new ChunkPos(x, z);
						positions.add(pos.pack());
						bytes.add(region.bytes(index) + entities.bytes(pos) + poi.bytes(pos));
					}
				}
			}
		}
		return new RegionScan(positions, bytes, kept, inArea - existing, unreadable);
	}

	static int countLoaded(ServerLevel level, ScanResult result) {
		ChunkMap map = level.getChunkSource().chunkMap;
		int loaded = 0;
		for (long pos : result.positions()) {
			if (map.getUpdatingChunkIfPresent(pos) != null) loaded++;
		}
		return loaded;
	}

	static long bytesOfUnloaded(ServerLevel level, ScanResult result) {
		ChunkMap map = level.getChunkSource().chunkMap;
		long total = 0;
		for (int i = 0; i < result.count(); i++) {
			if (map.getUpdatingChunkIfPresent(result.positions()[i]) == null) total += result.bytes()[i];
		}
		return total;
	}


	/**
	 * Must run on the server thread. Chunks currently held in memory are skipped. Deleted chunks
	 * regenerate the next time they are loaded. {@code done} is completed once all writes finished.
	 */
	static DeleteResult delete(ServerLevel level, ScanResult matches, CompletableFuture<Void> done) {
		ChunkMap map = level.getChunkSource().chunkMap;
		PoiManager poiManager = map.getPoiManager();
		SimpleRegionStorage entityStore = ((EntityStorage) level.getEntityManager().permanentStorage).simpleRegionStorage;
		SimpleRegionStorage poiStore = ((SectionStorage<?, ?>) poiManager).simpleRegionStorage;

		List<CompletableFuture<Void>> writes = new ArrayList<>();
		int deleted = 0, skipped = 0;
		long freed = 0;
		LongSet regions = new LongOpenHashSet();
		for (int i = 0; i < matches.count(); i++) {
			ChunkPos pos = ChunkPos.unpack(matches.positions()[i]);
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
			freed += matches.bytes()[i];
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
