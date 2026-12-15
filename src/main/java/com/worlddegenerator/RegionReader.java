package com.worlddegenerator;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Read-only, lock-free view of one region (.mca) file for scanning. It reads straight from disk, so many
 * regions can be scanned in parallel without going through the game's single IO thread, and it only
 * decodes the one NBT field it needs instead of building a whole chunk tag.
 */
final class RegionReader implements AutoCloseable {
	static final long UNKNOWN = -1;
	private static final int SECTOR = 4096;
	private static final int HEADER = 2 * SECTOR;
	private static final int EXTERNAL_FLAG = 128;

	private final FileChannel channel;
	private final int[] offsets = new int[1024];
	private final int[] timestamps = new int[1024];
	private final long fileSize;

	private RegionReader(FileChannel channel, long fileSize) {
		this.channel = channel;
		this.fileSize = fileSize;
	}

	/** Null if the file does not exist or has no complete header. */
	static RegionReader open(Path path) throws IOException {
		if (!Files.isRegularFile(path)) return null;
		FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
		try {
			ByteBuffer header = ByteBuffer.allocate(HEADER);
			if (readFully(ch, header, 0) < HEADER) {
				ch.close();
				return null;
			}
			RegionReader r = new RegionReader(ch, ch.size());
			for (int i = 0; i < 1024; i++) {
				int entry = header.getInt(i * 4);
				int sector = entry >>> 8, count = entry & 0xFF;
				// Same validity rules the game applies when it opens a region file.
				boolean valid = entry != 0 && sector >= 2 && count != 0 && sector * (long) SECTOR <= r.fileSize;
				r.offsets[i] = valid ? entry : 0;
				r.timestamps[i] = header.getInt(SECTOR + i * 4);
			}
			return r;
		} catch (IOException | RuntimeException e) {
			ch.close();
			throw e;
		}
	}

	boolean has(int index) {
		return offsets[index] != 0;
	}

	/** Last-saved time in epoch seconds from the region header, or {@link #UNKNOWN} if it was never recorded (0). */
	long lastSaved(int index) {
		int t = timestamps[index];
		return t == 0 ? UNKNOWN : t & 0xFFFFFFFFL;
	}

	/** Sectors this chunk occupies, in bytes. */
	long bytes(int index) {
		return (offsets[index] & 0xFF) * (long) SECTOR;
	}

	/** InhabitedTime in ticks (0 if the chunk has none), or {@link #UNKNOWN} if it cannot be read. */
	long inhabitedTime(int index) {
		int entry = offsets[index];
		if (entry == 0) return UNKNOWN;
		try {
			ByteBuffer buf = ByteBuffer.allocate((entry & 0xFF) * SECTOR);
			readFully(channel, buf, (entry >>> 8) * (long) SECTOR);
			buf.flip();
			if (buf.remaining() < 5) return UNKNOWN;
			int length = buf.getInt();
			int versionId = buf.get() & 0xFF;
			// Oversized chunks live in a separate .mcc file; don't guess about those.
			if ((versionId & EXTERNAL_FLAG) != 0) return UNKNOWN;
			RegionFileVersion version = RegionFileVersion.fromId(versionId);
			int streamLength = length - 1;
			if (version == null || streamLength <= 0 || streamLength > buf.remaining()) return UNKNOWN;

			CollectFields fields = new CollectFields(new FieldSelector(LongTag.TYPE, "InhabitedTime"));
			try (DataInputStream in = new DataInputStream(version.wrap(new ByteArrayInputStream(buf.array(), buf.position(), streamLength)))) {
				NbtIo.parse(in, fields, NbtAccounter.unlimitedHeap());
			}
			return fields.getResult() instanceof CompoundTag tag ? tag.getLongOr("InhabitedTime", 0L) : UNKNOWN;
		} catch (IOException | RuntimeException e) {
			return UNKNOWN;
		}
	}

	@Override
	public void close() throws IOException {
		channel.close();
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
}
