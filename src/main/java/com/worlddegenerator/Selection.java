package com.worlddegenerator;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The combined (ANDed) result of a chain of filters: a chunk rectangle, optional inhabited cap, optional
 * minimum age in seconds, and rectangles that must never be selected.
 */
public record Selection(int minX, int minZ, int maxX, int maxZ, Long maxInhabited, Long olderThanSeconds,
		List<ChunkFilter.Area> excludes) {

	/** Empty if the chain has no area, or if its areas do not overlap. */
	public static Optional<Selection> of(List<ChunkFilter> filters) {
		int minX = Integer.MIN_VALUE, minZ = Integer.MIN_VALUE, maxX = Integer.MAX_VALUE, maxZ = Integer.MAX_VALUE;
		boolean hasArea = false;
		Long inhabited = null, olderThan = null;
		List<ChunkFilter.Area> excludes = new ArrayList<>();
		for (ChunkFilter f : filters) {
			if (f instanceof ChunkFilter.Area a) {
				hasArea = true;
				minX = Math.max(minX, a.minX()); minZ = Math.max(minZ, a.minZ());
				maxX = Math.min(maxX, a.maxX()); maxZ = Math.min(maxZ, a.maxZ());
			} else if (f instanceof ChunkFilter.Inhabited i) {
				inhabited = inhabited == null ? i.maxTicks() : Math.min(inhabited, i.maxTicks());
			} else if (f instanceof ChunkFilter.OlderThan o) {
				// Must be older than every given age, i.e. at least the largest one.
				olderThan = olderThan == null ? o.seconds() : Math.max(olderThan, o.seconds());
			} else if (f instanceof ChunkFilter.Exclude e) {
				excludes.add(e.area());
			}
		}
		if (!hasArea || minX > maxX || minZ > maxZ) return Optional.empty();
		return Optional.of(new Selection(minX, minZ, maxX, maxZ, inhabited, olderThan, List.copyOf(excludes)));
	}

	public long chunkCount() {
		return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
	}

	public boolean isExcluded(int x, int z) {
		for (ChunkFilter.Area a : excludes) {
			if (x >= a.minX() && x <= a.maxX() && z >= a.minZ() && z <= a.maxZ()) return true;
		}
		return false;
	}
}
