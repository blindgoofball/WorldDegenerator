package com.worlddegenerator;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Rewrites a region (.mca) file without its unused sectors, so deleted chunks actually give disk space back.
 *
 * It runs as a task on the storage's own IO thread, so nothing else touches the file meanwhile. The
 * game's open handle for the region is closed first (it reopens on next use), the compacted copy is
 * written to a temp file, and then swapped in, so a crash never leaves a half-written region.
 */
final class RegionCompactor {
	private static final int SECTOR = 4096;
	private static final int HEADER = 2 * SECTOR;

	private RegionCompactor() {}

	/** Completes with the number of bytes reclaimed on disk (0 if nothing could be reclaimed). */
	static CompletableFuture<Long> compact(SimpleRegionStorage storage, int regionX, int regionZ) {
		IOWorker worker = storage.worker;
		return worker.submitThrowingTask(() -> {
			RegionFileStorage regions = worker.storage;
			Optional<RegionFile> open = regions.regionCache.remove(ChunkPos.pack(regionX, regionZ));
			if (open != null && open.isPresent()) {
				open.get().close();
			}
			return compactFile(regions.folder.resolve("r." + regionX + "." + regionZ + ".mca"));
		});
	}

	private static long compactFile(Path path) throws IOException {
		if (!Files.isRegularFile(path)) return 0L;
		long oldSize = Files.size(path);
		Path tmp = path.resolveSibling(path.getFileName() + ".compact");
		try {
			long newSize = rewrite(path, tmp, oldSize);
			if (newSize < 0) { // nothing to reclaim, or file looked unsafe to touch
				Files.deleteIfExists(tmp);
				return 0L;
			}
			if (newSize == 0) { // no chunks left at all
				Files.deleteIfExists(tmp);
				Files.delete(path);
				return oldSize;
			}
			Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			return oldSize - newSize;
		} catch (IOException | RuntimeException e) {
			Files.deleteIfExists(tmp);
			throw e;
		}
	}

	/** Returns the new size, 0 if the region has no chunks, or -1 if it should be left alone. */
	private static long rewrite(Path src, Path dst, long oldSize) throws IOException {
		try (FileChannel in = FileChannel.open(src, StandardOpenOption.READ)) {
			ByteBuffer header = ByteBuffer.allocate(HEADER);
			if (readFully(in, header, 0) < HEADER) return -1;

			ByteBuffer newHeader = header.duplicate();
			newHeader.position(0).limit(HEADER);
			ByteBuffer out = ByteBuffer.allocate(HEADER);
			out.put(newHeader).clear();
			for (int i = 0; i < 1024; i++) out.putInt(i * 4, 0); // offsets rebuilt below; timestamps kept

			List<int[]> entries = new ArrayList<>(); // {index, sector, count}
			for (int i = 0; i < 1024; i++) {
				int entry = header.getInt(i * 4);
				if (entry == 0) continue;
				int sector = entry >>> 8, count = entry & 0xFF;
				if (sector < 2 || count == 0 || sector * (long) SECTOR >= oldSize) {
					WorldDegenerator.LOGGER.warn("Not compacting {}: invalid chunk entry at index {}", src, i);
					return -1;
				}
				entries.add(new int[] {i, sector, count});
			}
			if (entries.isEmpty()) return 0;
			entries.sort((a, b) -> Integer.compare(a[1], b[1]));

			int next = 2;
			try (FileChannel outCh = FileChannel.open(dst, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
				for (int[] e : entries) {
					ByteBuffer data = ByteBuffer.allocate(e[2] * SECTOR); // zero padded if the file is cut short
					readFully(in, data, e[1] * (long) SECTOR);
					data.clear();
					writeFully(outCh, data, next * (long) SECTOR);
					out.putInt(e[0] * 4, (next << 8) | e[2]);
					next += e[2];
				}
				out.clear();
				writeFully(outCh, out, 0);
				outCh.force(true);
			}
			long newSize = next * (long) SECTOR;
			return newSize >= oldSize ? -1 : newSize;
		}
	}

	private static int readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
		int total = 0;
		while (buf.hasRemaining()) {
			int n = ch.read(buf, pos + total);
			if (n < 0) break;
			total += n;
		}
		return total;
	}

	private static void writeFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
		long p = pos;
		while (buf.hasRemaining()) p += ch.write(buf, p);
	}
}
