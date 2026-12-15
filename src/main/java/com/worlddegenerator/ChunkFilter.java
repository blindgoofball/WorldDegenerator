package com.worlddegenerator;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/** A condition a chunk must meet to be selected. Chained filters are combined with AND. */
public sealed interface ChunkFilter {

	/** Chunk-coordinate rectangle, inclusive on both ends; corners are normalized so min <= max. */
	record Area(int minX, int minZ, int maxX, int maxZ) implements ChunkFilter {
		public Area {
			int x1 = Math.min(minX, maxX), x2 = Math.max(minX, maxX);
			int z1 = Math.min(minZ, maxZ), z2 = Math.max(minZ, maxZ);
			minX = x1; maxX = x2; minZ = z1; maxZ = z2;
		}

		public static Area ofBlocks(int x1, int z1, int x2, int z2) {
			return new Area(x1 >> 4, z1 >> 4, x2 >> 4, z2 >> 4);
		}

		public boolean contains(ChunkPos pos) {
			return pos.x() >= minX && pos.x() <= maxX && pos.z() >= minZ && pos.z() <= maxZ;
		}
	}

	/** Which dimension to operate on; defaults to the dimension of whoever runs the command. */
	record In(ServerLevel level) implements ChunkFilter {}

	/** Matches chunks last saved at least {@code seconds} ago. */
	record OlderThan(long seconds) implements ChunkFilter {}

	/** Selects only chunks entirely outside the world border, plus {@code margin} blocks of slack. */
	record OutsideBorder(int margin) implements ChunkFilter {}

	/** Chunks inside this rectangle are never selected, even if every other filter matches. */
	record Exclude(Area area) implements ChunkFilter {}

	/** Matches chunks whose InhabitedTime (ticks) is at most {@code maxTicks}. */
	record Inhabited(long maxTicks) implements ChunkFilter {
		public boolean test(long inhabitedTicks) {
			return inhabitedTicks <= maxTicks;
		}
	}
}
