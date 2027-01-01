/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/MplsShrinkFilter.java' is part of BRTS.
 * ==============================
 * Copyright (C) 2026 Pablo ABREU
 * ==============================
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Lesser Public License for more details.
 * 
 * You should have received a copy of the GNU General Lesser Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/lgpl-3.0.html>.
 * ===_LICENSE_END_===
 */

package org.brts.lowlevel.shrink;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.brts.common.model.StreamCodingType;

/**
 * Loss-minimizing, binary-only MPLS filter for shrink operations. The input is never modified. This is deliberately
 * separate from the model parser/writer, which does not retain all fields.
 *
 * <p>
 * Map keys are five-byte clip identifiers; an absent key leaves that clip unchanged, and an empty set removes all of
 * its in-mux primary audio and presentation graphics entries. Other stream categories and out-of-mux streams are
 * retained. Secondary audio and PiP graphics that would be removed, unsafe references, unknown extension types, and
 * ambiguous multi-angle selections are rejected rather than silently rewritten. Dolby Vision removal removes only
 * type-4 PID 0x1015 entries and base-playlist type-10 SubPaths. Extension SubPaths are not rewritten. Unknown
 * extensions are accepted only when no changes are needed.
 *
 * @throws IllegalArgumentException if the file is malformed or a requested edit is unsafe
 */
public final class MplsShrinkFilter {

	private MplsShrinkFilter() {
	}

	public static byte[] filter(byte[] source, Map<String, Set<Integer>> retained, boolean dropDolbyVision) {
		return filter(source, retained, dropDolbyVision, Map.of());
	}

	/**
	 * Audio coding attributes as stored in CLPI and MPLS. The coding type is the raw byte; layout and sample rate are
	 * separate unsigned Blu-ray nibbles. Unknown or reserved values are rejected rather than guessed.
	 */
	public record AudioAttributes(byte streamType, int channelLayout, int sampleRate) {
		public AudioAttributes {
			StreamCodingType type = StreamCodingType.fromByte(Byte.toUnsignedInt(streamType), false);
			if (type == null || !type.isAudio() || !Set.of(1, 3, 6, 12).contains(channelLayout)
					|| !Set.of(1, 4, 5, 12, 14).contains(sampleRate))
				throw new IllegalArgumentException("Unsupported audio coding type, channel layout or sample rate");
		}
	}

	/**
	 * Filters and rewrites primary in-mux audio attributes, keyed by clip ID and PID. Values should come from the
	 * regenerated CLPI; language and all other bytes are preserved. Updates for clips not in this playlist are ignored.
	 * For each referenced clip, every requested PID must identify exactly one retained primary in-mux audio stream in
	 * every corresponding play item. All angles sharing an STN must have identical effective attributes, including
	 * angles without an update. Input is never modified, including on failure.
	 *
	 * <p>
	 * Invoke again with actual regenerated CLPI attributes before publication; this method does not perform I/O or
	 * coordinate clip rollback. See {@link #preflightAudioUpdates} for prospective partial-success checks.
	 *
	 * @throws IllegalArgumentException if attributes are missing, ambiguous, unsupported, or unsafe to rewrite
	 */
	public static byte[] filter(byte[] source, Map<String, Set<Integer>> retained, boolean dropDolbyVision,
			Map<String, Map<Integer, AudioAttributes>> audioUpdates) {
		return filter(source, retained, dropDolbyVision, audioUpdates, Map.of());
	}

	private static byte[] filter(byte[] source, Map<String, Set<Integer>> retained, boolean dropDolbyVision,
			Map<String, Map<Integer, AudioAttributes>> audioUpdates, Map<String, Set<Integer>> dynamicLayouts) {
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(retained, "retained");
		Objects.requireNonNull(audioUpdates, "audioUpdates");
		for (var entry : retained.entrySet()) {
			if (entry.getKey() == null || !entry.getKey().matches("[0-9]{5}") || entry.getValue() == null
					|| entry.getValue().stream().anyMatch(pid -> pid == null || pid < 0 || pid > 0x1fff)) {
				throw new IllegalArgumentException("Expected five-digit clip IDs and valid 13-bit PIDs");
			}
		}
		for (var entry : audioUpdates.entrySet()) {
			if (entry.getKey() == null || !entry.getKey().matches("[0-9]{5}") || entry.getValue() == null
					|| entry.getValue().entrySet().stream().anyMatch(
							e -> e.getKey() == null || e.getKey() < 0 || e.getKey() > 0x1fff || e.getValue() == null))
				throw new IllegalArgumentException(
						"Expected five-digit clip IDs, valid 13-bit PIDs and audio attributes");
		}
		return new Filter(source, retained, dropDolbyVision, audioUpdates, dynamicLayouts).run();
	}

	/**
	 * Validates prospective audio edits for the complete set and for each independently successful clip. Since each
	 * shared multi-angle STN has to agree with every unchanged angle, the singleton checks also cover every subset of
	 * audio successes. Filtering and Dolby Vision options are held fixed; callers must separately preflight their own
	 * possible partial filtering/Dolby Vision selections. Run separately against each primary and backup playlist.
	 *
	 * @throws IllegalArgumentException if any prospective edit or independently successful clip is unsafe
	 */
	public static void preflightAudioUpdates(byte[] source, Map<String, Set<Integer>> retained, boolean dropDolbyVision,
			Map<String, Map<Integer, AudioAttributes>> audioUpdates) {
		preflightAudioUpdates(source, retained, dropDolbyVision, audioUpdates, Map.of());
	}

	/**
	 * Preflights audio updates whose layouts may be unknown until extraction. Dynamic entries still have a known codec
	 * and sample rate. Their actual layouts and all multi-angle combinations must be checked again before publication.
	 */
	public static void preflightAudioUpdates(byte[] source, Map<String, Set<Integer>> retained, boolean dropDolbyVision,
			Map<String, Map<Integer, AudioAttributes>> audioUpdates, Map<String, Set<Integer>> dynamicLayouts) {
		Objects.requireNonNull(dynamicLayouts, "dynamicLayouts");
		filter(source, retained, dropDolbyVision, audioUpdates, dynamicLayouts);
		if (audioUpdates.size() > 1) {
			for (var entry : audioUpdates.entrySet()) {
				try {
					filter(source, retained, dropDolbyVision, Map.of(entry.getKey(), entry.getValue()), dynamicLayouts);
				} catch (IllegalArgumentException ex) {
					throw new IllegalArgumentException(
							"MPLS: unsafe partial audio success for clip " + entry.getKey() + ": " + ex.getMessage(),
							ex);
				}
			}
		}
	}

	private record Edit(int start, int end, byte[] replacement) {
	}

	private record Item(int start, int end, int stn, int stnEnd, Set<Integer> selected, List<String> clips) {
	}

	private record Stream(int start, int end, int type, int pid, int subpathOffset, int group, int index, int refsStart,
			int refsCount, int attributes) {
	}

	private static final class Filter {
		private final byte[] b;
		private final Map<String, Set<Integer>> retained;
		private final Map<String, Map<Integer, AudioAttributes>> audioUpdates;
		private final Map<String, Set<Integer>> dynamicLayouts;
		private final boolean dropDv;
		private final List<Edit> edits = new ArrayList<>();
		private final List<Item> items = new ArrayList<>();
		private final List<Set<Integer>> removedPids = new ArrayList<>();
		private int[] subpathMap;
		private int[] subclipCounts;
		private boolean opaqueSubpathTail;
		private boolean opaqueItemTail;

		Filter(byte[] b, Map<String, Set<Integer>> retained, boolean dropDv,
				Map<String, Map<Integer, AudioAttributes>> audioUpdates, Map<String, Set<Integer>> dynamicLayouts) {
			this.b = b;
			this.retained = retained;
			this.dropDv = dropDv;
			this.audioUpdates = audioUpdates;
			this.dynamicLayouts = dynamicLayouts;
		}

		byte[] run() {
			need(0, 44, b.length, "header and appinfo");
			String magic = text(0, 4), version = text(4, 4);
			check(magic.equals("MPLS") && (version.equals("0100") || version.equals("0200") || version.equals("0300")),
					"invalid MPLS signature or version");
			int pl = offset(8), mark = offset(12), ext = offset(16);
			int appEnd = end32(40, b.length, "appinfo");
			check(pl >= appEnd && mark > pl && (ext == 0 || ext > mark), "invalid section order");
			int plEnd = end32(pl, mark, "playlist");
			need(pl + 4, 6, plEnd, "playlist header");
			int itemCount = u16(pl + 6), subCount = u16(pl + 8), p = pl + 10;
			for (int i = 0; i < itemCount; i++) {
				int end = end16(p, plEnd, "play item");
				int start = p + 2;
				need(start, 32, end, "play item header");
				List<String> clips = new ArrayList<>();
				clips.add(text(start, 5));
				Set<Integer> selected = retained.get(clips.getFirst());
				int stn = start + 32;
				if ((u8(start + 10) & 0x10) != 0) {
					need(stn, 2, end, "angle header");
					int angles = u8(stn);
					check(angles > 0, "invalid angle count");
					need(stn + 2, (angles - 1) * 10, end, "angle clips");
					for (int a = 1; a < angles; a++) {
						String clip = text(stn + 2 + (a - 1) * 10, 5);
						clips.add(clip);
						Set<Integer> other = retained.get(clip);
						check(Objects.equals(selected, other), "multi-angle clips have different selections");
					}
					stn += 2 + (angles - 1) * 10;
				}
				int stnEnd = end16(stn, end, "STN");
				items.add(new Item(p, end, stn, stnEnd, selected, clips));
				p = end;
			}
			subpathMap = new int[subCount];
			subclipCounts = new int[subCount];
			int kept = 0;
			for (int i = 0; i < subCount; i++) {
				int end = end32(p, plEnd, "subpath");
				need(p + 4, 6, end, "subpath header");
				int q = p + 10;
				subclipCounts[i] = u8(p + 9);
				for (int j = 0; j < subclipCounts[i]; j++) {
					int subEnd = end16(q, end, "subplay item");
					need(q + 2, 28, subEnd, "subplay item header");
					check(u16(q + 24) < itemCount, "invalid subplay item sync reference");
					int parsedEnd = q + 30;
					if ((u8(q + 14) & 1) != 0) {
						need(parsedEnd, 1, subEnd, "multi-clip count");
						int clips = u8(parsedEnd++);
						check(clips > 0, "invalid multi-clip count");
						need(parsedEnd, (clips - 1) * 10, subEnd, "multi-clip entries");
						parsedEnd += (clips - 1) * 10;
					}
					if (parsedEnd != subEnd)
						opaqueSubpathTail = true;
					q = subEnd;
				}
				if (q != end)
					opaqueSubpathTail = true;
				if (dropDv && u8(p + 5) == 10) {
					subpathMap[i] = -1;
					edit(p, end, new byte[0]);
				} else {
					subpathMap[i] = kept++;
				}
				p = end;
			}
			if (kept != subCount)
				edit(pl + 8, pl + 10, shortBytes(kept));
			int playlistTail = p;
			for (Item item : items)
				filterItem(item);
			validateMarks(mark, ext == 0 ? b.length : ext);
			validateExtensions(ext, !edits.isEmpty());
			if (!edits.isEmpty()) {
				check(playlistTail == plEnd, "unhandled playlist trailing data");
				check(!opaqueSubpathTail && !opaqueItemTail, "unhandled SubPath, STN or play item trailing data");
				int delta = edits.stream().mapToInt(e -> e.replacement.length - (e.end - e.start)).sum();
				edit(pl, pl + 4, intBytes((long) (plEnd - pl - 4) + delta));
				edit(12, 16, intBytes((long) mark + delta));
				if (ext != 0)
					edit(16, 20, intBytes((long) ext + delta));
			}
			return apply();
		}

		private void filterItem(Item item) {
			int stn = item.stn, end = item.stnEnd;
			need(stn + 2, 14, end, "STN header");
			int[] counts = new int[8];
			for (int i = 0; i < 8; i++)
				counts[i] = u8(stn + 4 + i);
			// On disk, PiP PG entries immediately follow primary PG entries, not secondary video.
			int[] groups = { 0, 1, 2, 6, 3, 4, 5, 7 };
			List<Stream> streams = new ArrayList<>();
			int p = stn + 16;
			for (int group : groups) {
				for (int i = 0; i < counts[group]; i++) {
					int start = p;
					need(p, 1, end, "stream entry length");
					int entryEnd = p + 1 + u8(p);
					need(p + 1, entryEnd - p - 1, end, "stream entry");
					need(p + 1, 1, entryEnd, "stream type");
					int type = u8(p + 1), pidOffset, subOffset = -1;
					switch (type) {
					case 1:
						pidOffset = p + 2;
						break;
					case 2:
						subOffset = p + 2;
						pidOffset = p + 4;
						break;
					case 3, 4:
						subOffset = p + 2;
						pidOffset = p + 3;
						break;
					default:
						throw fail("unknown stream entry type " + type);
					}
					need(pidOffset, 2, entryEnd, "stream PID");
					int pid = u16(pidOffset);
					need(entryEnd, 1, end, "stream attributes length");
					p = entryEnd + 1 + u8(entryEnd);
					need(entryEnd + 1, p - entryEnd - 1, end, "stream attributes");
					check(p > entryEnd + 1, "empty stream attributes");
					int refsStart = -1, refsCount = 0;
					if (group == 4 || group == 5) {
						need(p, 2, end, "secondary stream references");
						refsCount = u8(p);
						refsStart = p + 2;
						need(refsStart, refsCount + (refsCount & 1), end, "secondary stream references");
						p = refsStart + refsCount + (refsCount & 1);
						if (group == 5) {
							need(p, 2, end, "secondary video PiP references");
							int n = u8(p);
							need(p + 2, n + (n & 1), end, "secondary video PiP references");
							for (int j = 0; j < n; j++)
								check(u8(p + 2 + j) < counts[6], "invalid PiP reference");
							p += 2 + n + (n & 1);
						}
					}
					streams.add(new Stream(start, p, type, pid, subOffset, group, i, refsStart, refsCount, entryEnd));
				}
			}
			if (p != end || item.stnEnd != item.end)
				opaqueItemTail = true;
			Map<Integer, AudioAttributes> itemUpdates = audioUpdates(item, streams);
			List<Stream> kept = new ArrayList<>();
			Set<Integer> removed = new HashSet<>();
			int[] newCounts = counts.clone();
			int[] audioMap = new int[counts[1]];
			int audioIndex = 0;
			for (Stream s : streams) {
				boolean selectedOut = item.selected != null && s.type == 1 && !item.selected.contains(s.pid);
				if (selectedOut && (s.group == 4 || s.group == 6))
					throw fail("filtering secondary audio or PiP graphics is unsupported");
				boolean remove = selectedOut && (s.group == 1 || s.group == 2)
						|| dropDv && s.type == 4 && s.pid == 0x1015;
				if (dropDv && s.type == 4 && s.pid == 0x1015) {
					int subpath = u8(s.subpathOffset);
					check(s.group == 7 && subpath < subpathMap.length && subpathMap[subpath] < 0,
							"DV stream does not reference a base type-10 subpath");
				}
				if (s.group == 1)
					audioMap[s.index] = remove ? -1 : audioIndex++;
				if (remove) {
					newCounts[s.group]--;
					removed.add(s.pid);
				} else
					kept.add(s);
			}
			removedPids.add(removed);
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			out.writeBytes(Arrays.copyOfRange(b, stn + 2, stn + 16));
			byte[] header = out.toByteArray();
			for (int i = 0; i < 8; i++)
				header[2 + i] = (byte) newCounts[i];
			out.reset();
			out.writeBytes(header);
			for (Stream s : kept) {
				byte[] data = Arrays.copyOfRange(b, s.start, s.end);
				AudioAttributes attributes = itemUpdates.get(s.pid);
				if (attributes != null && s.group == 1 && s.type == 1) {
					data[s.attributes + 1 - s.start] = attributes.streamType();
					data[s.attributes + 2
							- s.start] = (byte) (attributes.channelLayout() << 4 | attributes.sampleRate());
				}
				if (s.subpathOffset >= 0) {
					int old = u8(s.subpathOffset);
					check(old < subpathMap.length, "invalid subpath reference");
					check(subpathMap[old] >= 0, "retained stream references a removed type-10 subpath");
					if (s.type == 2)
						check(u8(s.subpathOffset + 1) < subclipCounts[old], "invalid subclip reference");
					data[s.subpathOffset - s.start] = (byte) subpathMap[old];
				}
				for (int j = 0; j < s.refsCount; j++) {
					int old = u8(s.refsStart + j);
					if (s.group == 4) {
						check(old < audioMap.length && audioMap[old] >= 0,
								"secondary audio references removed primary audio");
						data[s.refsStart + j - s.start] = (byte) audioMap[old];
					} else
						check(old < counts[4], "invalid secondary audio reference");
				}
				out.writeBytes(data);
			}
			out.writeBytes(Arrays.copyOfRange(b, p, end));
			byte[] body = out.toByteArray();
			check(body.length <= 0xffff, "STN too large");
			ByteArrayOutputStream full = new ByteArrayOutputStream();
			full.writeBytes(shortBytes(body.length));
			full.writeBytes(body);
			byte[] result = full.toByteArray();
			if (!Arrays.equals(result, Arrays.copyOfRange(b, stn, end))) {
				check(p == end && item.stnEnd == item.end, "unhandled STN or play item trailing data");
				int itemLength = item.end - item.start - 2 + result.length - (end - stn);
				check(itemLength >= 0 && itemLength <= 0xffff, "play item too large");
				edit(item.start, item.start + 2, shortBytes(itemLength));
				edit(stn, end, result);
			}
		}

		private Map<Integer, AudioAttributes> audioUpdates(Item item, List<Stream> streams) {
			Set<Integer> requested = new HashSet<>();
			for (String clip : item.clips)
				requested.addAll(audioUpdates.getOrDefault(clip, Map.of()).keySet());
			Map<Integer, AudioAttributes> result = new HashMap<>();
			for (int pid : requested) {
				List<Stream> matches = streams.stream().filter(s -> s.pid == pid).toList();
				String context = "clip " + item.clips + " PID 0x" + Integer.toHexString(pid);
				check(matches.size() == 1, context + " is missing or ambiguous in STN");
				Stream s = matches.getFirst();
				check(s.group == 1 && s.type == 1, context + " is not primary in-mux audio");
				check(item.selected == null || item.selected.contains(pid), context + " is not retained");
				check(u8(s.attributes) >= 5, context + " has truncated audio attributes");
				AudioAttributes original;
				try {
					original = new AudioAttributes(b[s.attributes + 1], u8(s.attributes + 2) >>> 4,
							u8(s.attributes + 2) & 15);
				} catch (IllegalArgumentException ex) {
					throw fail(context + " has unsupported audio attributes");
				}
				AudioAttributes effective = null;
				Integer knownLayout = null;
				for (String clip : item.clips) {
					AudioAttributes value = audioUpdates.getOrDefault(clip, Map.of()).getOrDefault(pid, original);
					boolean dynamic = audioUpdates.getOrDefault(clip, Map.of()).containsKey(pid)
							&& dynamicLayouts.getOrDefault(clip, Set.of()).contains(pid);
					check(effective == null || effective.streamType() == value.streamType()
							&& effective.sampleRate() == value.sampleRate(),
							context + " has differing multi-angle attributes");
					if (!dynamic) {
						check(knownLayout == null || knownLayout == value.channelLayout(),
								context + " has differing multi-angle attributes");
						knownLayout = value.channelLayout();
					}
					effective = value;
				}
				result.put(pid, effective);
			}
			return result;
		}

		private void validateMarks(int mark, int limit) {
			int end = end32(mark, limit, "playlist marks");
			need(mark + 4, 2, end, "mark count");
			int n = u16(mark + 4);
			need(mark + 6, n * 14, end, "marks");
			for (int i = 0; i < n; i++) {
				int p = mark + 6 + i * 14, ref = u16(p + 2), pid = u16(p + 8);
				check(ref < items.size(), "invalid mark play item reference");
				check(!removedPids.get(ref).contains(pid), "mark references removed PID");
			}
		}

		private void validateExtensions(int ext, boolean changed) {
			if (ext == 0)
				return;
			int end = end32(ext, b.length, "extension data");
			need(ext + 4, 8, end, "extension header");
			int count = u8(ext + 11), tableEnd = ext + 12 + count * 12;
			need(ext + 12, count * 12, end, "extension directory");
			long dataStart = u32(ext + 4);
			check(dataStart >= tableEnd - ext && dataStart <= end - ext, "invalid extension data start");
			List<int[]> ranges = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				int p = ext + 12 + i * 12;
				long start = u32(p + 4), length = u32(p + 8);
				check(start >= dataStart && start + length <= end - ext, "invalid extension entry bounds");
				boolean staticMetadata = u16(p) == 3 && u16(p + 2) == 5;
				check(!changed || staticMetadata,
						"unsupported extension may contain stream or subpath references: " + u16(p) + "." + u16(p + 2));
				int a = ext + (int) start, z = a + (int) length;
				if (staticMetadata) {
					check(end32(a, z, "static metadata") == z, "invalid static metadata length");
					need(a + 4, 4, z, "static metadata header");
					need(a + 8, u8(a + 4) * 28, z, "static metadata entries");
				}
				for (int[] r : ranges)
					check(z <= r[0] || a >= r[1], "overlapping extension entries");
				ranges.add(new int[] { a, z });
			}
		}

		private byte[] apply() {
			edits.sort(Comparator.comparingInt(Edit::start));
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			int p = 0;
			for (Edit e : edits) {
				check(e.start >= p, "overlapping edits");
				out.write(b, p, e.start - p);
				out.writeBytes(e.replacement);
				p = e.end;
			}
			out.write(b, p, b.length - p);
			return out.toByteArray();
		}

		private void edit(int start, int end, byte[] replacement) {
			edits.add(new Edit(start, end, replacement));
		}

		private int u8(int p) {
			return b[p] & 0xff;
		}

		private int u16(int p) {
			return (u8(p) << 8) | u8(p + 1);
		}

		private long u32(int p) {
			return ((long) u16(p) << 16) | u16(p + 2);
		}

		private String text(int p, int n) {
			return new String(b, p, n, StandardCharsets.US_ASCII);
		}

		private int offset(int p) {
			long n = u32(p);
			check(n <= b.length, "section offset outside file");
			return (int) n;
		}

		private int end16(int p, int limit, String what) {
			need(p, 2, limit, what);
			long end = (long) p + 2 + u16(p);
			check(end <= limit, "truncated " + what);
			return (int) end;
		}

		private int end32(int p, int limit, String what) {
			need(p, 4, limit, what);
			long end = (long) p + 4 + u32(p);
			check(end <= limit, "truncated " + what);
			return (int) end;
		}

		private void need(int p, int n, int limit, String what) {
			check(p >= 0 && n >= 0 && limit <= b.length && (long) p + n <= limit, "truncated " + what);
		}

		private void check(boolean ok, String message) {
			if (!ok)
				throw fail(message);
		}

		private IllegalArgumentException fail(String message) {
			return new IllegalArgumentException("MPLS: " + message);
		}

		private byte[] shortBytes(int n) {
			return new byte[] { (byte) (n >>> 8), (byte) n };
		}

		private byte[] intBytes(long n) {
			check(n >= 0 && n <= 0xffffffffL, "offset overflow");
			return new byte[] { (byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n };
		}
	}
}
