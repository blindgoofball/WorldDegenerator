package com.worlddegenerator;

import java.util.List;
import java.util.Optional;

/** The combined (ANDed) result of a chain of filters: a chunk rectangle plus an optional inhabited cap. */
public record Selection(int minX, int minZ, int maxX, int maxZ, Long maxInhabited) {

	/** Empty if the chain has no area, or if its areas do not overlap. */
	public static Optional<Selection> of(List<ChunkFilter> filters) {
		int minX = Integer.MIN_VALUE, minZ = Integer.MIN_VALUE, maxX = Integer.MAX_VALUE, maxZ = Integer.MAX_VALUE;
		boolean hasArea = false;
		Long inhabited = null;
		for (ChunkFilter f : filters) {
			if (f instanceof ChunkFilter.Area a) {
				hasArea = true;
				minX = Math.max(minX, a.minX()); minZ = Math.max(minZ, a.minZ());
				maxX = Math.min(maxX, a.maxX()); maxZ = Math.min(maxZ, a.maxZ());
			} else if (f instanceof ChunkFilter.Inhabited i) {
				inhabited = inhabited == null ? i.maxTicks() : Math.min(inhabited, i.maxTicks());
			}
		}
		if (!hasArea || minX > maxX || minZ > maxZ) return Optional.empty();
		return Optional.of(new Selection(minX, minZ, maxX, maxZ, inhabited));
	}

	public long chunkCount() {
		return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
	}
}
