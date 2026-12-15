package com.worlddegenerator;

/** Parses durations like "30d", "24h" or "3d5h30m" into seconds. Units: w, d, h, m, s. */
final class Durations {
	private Durations() {}

	/** @throws IllegalArgumentException with a user-readable message if the text is not a valid duration */
	static long parseSeconds(String text) {
		String s = text.trim().toLowerCase();
		if (s.isEmpty()) throw bad(text);
		long total = 0;
		int i = 0;
		while (i < s.length()) {
			int start = i;
			while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
			if (i == start || i >= s.length() || i - start > 9) throw bad(text);
			long amount = Long.parseLong(s.substring(start, i));
			long unit = switch (s.charAt(i++)) {
				case 'w' -> 604_800L;
				case 'd' -> 86_400L;
				case 'h' -> 3_600L;
				case 'm' -> 60L;
				case 's' -> 1L;
				default -> throw bad(text);
			};
			total = Math.addExact(total, amount * unit);
		}
		return total;
	}

	private static IllegalArgumentException bad(String text) {
		return new IllegalArgumentException("Invalid duration '" + text + "'. Use units like 30d, 24h or 3d5h (w, d, h, m, s).");
	}
}
