/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/mkv/TsMuxerDemuxer.java' is part of BRTS.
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

package org.brts.common.mkv;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.BrtsFileConfig;
import org.brts.common.utils.FileUtils;
import org.brts.common.utils.ProcessUtils;
import org.brts.common.utils.TsMuxerUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * MKV demuxer backed by tsMuxeR 4 or later. Text subtitles are kept in their original text format instead of being
 * rendered to PGS.
 */
@Slf4j
public class TsMuxerDemuxer implements EsDemuxer {

	private static final String TSMUXER_TIMEOUT_MS = "brts.mkv.tsmuxer.timeout.ms";

	private static final long DEFAULT_TIMEOUT_MS = 120_000L;

	private static final Pattern TRACK_TOKEN = Pattern.compile("(?i)(?:^|[^a-z0-9])track[_-]?(\\d+)(?=[^0-9]|$)");

	@Override
	public Map<Integer, Path> demux(Path sourcePath, Path outputDir) throws IOException {
		return demux(sourcePath, outputDir, null);
	}

	@Override
	public Map<Integer, Path> demux(Path sourcePath, Path outputDir, Set<Integer> trackFilter) throws IOException {
		Files.createDirectories(outputDir);

		SourceMediaInfo info = new MkvSourceMediaParser().parse(sourcePath);
		Map<Integer, SourceMediaInfo.SourceTrack> tracksByNumber = info.getTracks().stream()
				.filter(track -> trackFilter == null || trackFilter.contains(track.getTrackNumber())).collect(Collectors
						.toMap(SourceMediaInfo.SourceTrack::getTrackNumber, t -> t, (a, b) -> a, LinkedHashMap::new));

		if (tracksByNumber.isEmpty()) {
			return Map.of();
		}

		Path workDir = Files.createTempDirectory(outputDir, ".tsmuxer_demux_");
		try {
			String tsmuxerBinary = TsMuxerUtils.resolveTsMuxeRBinary();
			TsMuxerUtils.requireVersion4OrLater(tsmuxerBinary);
			long timeoutMs = resolveTimeoutMs();

			Path rawOutputDir = Files.createDirectories(workDir.resolve("raw_demux"));
			Path metaFile = workDir.resolve("demux.meta");
			Files.writeString(metaFile, buildDemuxMeta(sourcePath, tracksByNumber.values()));

			runTsMuxerDemux(tsmuxerBinary, metaFile, rawOutputDir, timeoutMs);
			Map<Integer, Path> mappedRaw = mapRawOutputsToTracks(rawOutputDir, metaFile, tracksByNumber, tsmuxerBinary);

			Map<Integer, Path> demuxed = new LinkedHashMap<>();
			for (Map.Entry<Integer, SourceMediaInfo.SourceTrack> entry : tracksByNumber.entrySet()) {
				Integer trackNo = entry.getKey();
				SourceMediaInfo.SourceTrack track = entry.getValue();
				Path rawOutput = mappedRaw.get(trackNo);
				if (rawOutput == null) {
					throw new IOException("tsMuxeR demux produced no output for requested track " + trackNo);
				}
				Path normalized = outputDir.resolve("track_" + trackNo + "." + extensionForTrack(track));
				FileUtils.move(rawOutput, normalized);
				demuxed.put(trackNo, normalized);
			}

			// Preserve input order by track number map insertion order.
			Map<Integer, Path> ordered = new LinkedHashMap<>();
			for (Integer trackNo : tracksByNumber.keySet()) {
				Path path = demuxed.get(trackNo);
				if (path != null) {
					ordered.put(trackNo, path);
				}
			}
			return ordered;
		} finally {
			FileUtils.deleteDir(workDir);
		}
	}

	private static void runTsMuxerDemux(String tsmuxerBinary, Path metaFile, Path outputDir, long timeoutMs)
			throws IOException {
		Process process = new ProcessBuilder(tsmuxerBinary, metaFile.toString(), outputDir.toString()).start();
		ProcessUtils.StringStreamGobbler outputGobbler = new ProcessUtils.StringStreamGobbler(process.getInputStream());
		ProcessUtils.StringStreamGobbler errorGobbler = new ProcessUtils.StringStreamGobbler(process.getErrorStream());
		outputGobbler.start();
		errorGobbler.start();

		try {
			boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
			if (!finished) {
				process.destroyForcibly();
				throw new IOException("tsMuxeR demux timeout");
			}
			int exit = process.exitValue();
			outputGobbler.join(2_000L);
			errorGobbler.join(2_000L);

			if (exit != 0) {
				throw new IOException("tsMuxeR demux failed (exit=" + exit + ").\nstdout: " + outputGobbler.getOutput()
						+ "\nstderr: " + errorGobbler.getOutput());
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			process.destroyForcibly();
			throw new IOException("tsMuxeR demux interrupted", e);
		}
	}

	private static List<Path> listDemuxedOutputs(Path outputDir, Path metaFile) throws IOException {
		try (Stream<Path> stream = Files.walk(outputDir)) {
			List<Path> candidates = stream.filter(Files::isRegularFile).filter(p -> !p.equals(metaFile))
					.filter(p -> !p.getFileName().toString().endsWith(".txt"))
					.filter(p -> !p.getFileName().toString().endsWith(".meta")).collect(Collectors.toList());
			candidates.sort(Comparator.comparing(Path::toString));
			return candidates;
		}
	}

	static Map<Integer, Path> mapRawOutputsToTracks(Path rawOutputDir, Path metaFile,
			Map<Integer, SourceMediaInfo.SourceTrack> tracksByNumber, String binary) throws IOException {
		List<Path> available = new ArrayList<>(listDemuxedOutputs(rawOutputDir, metaFile));
		if (available.isEmpty()) {
			throw new IOException(
					"tsMuxeR demux produced no output files for requested tracks " + tracksByNumber.keySet());
		}

		Map<Integer, Path> mapped = new LinkedHashMap<>();
		Set<Path> used = new HashSet<>();

		for (Map.Entry<Integer, SourceMediaInfo.SourceTrack> entry : tracksByNumber.entrySet()) {
			int trackNo = entry.getKey();
			boolean text = entry.getValue().getCodingType() == StreamCodingType.TEXT_SUBTITLE;
			if (text && !isSupportedTextFormat(entry.getValue().getSubtitleFormat())) {
				throw new IOException("Unsupported text subtitle format for track " + trackNo + ": "
						+ entry.getValue().getSubtitleFormat() + " (tsMuxeR: " + binary + ")");
			}
			List<Path> matches = available.stream().filter(p -> !used.contains(p))
					.filter(p -> fileNameContainsTrackNumberToken(p.getFileName().toString(), trackNo))
					.collect(Collectors.toList());
			if (text && matches.size() > 1) {
				throw new IOException("Ambiguous tsMuxeR outputs for text track " + trackNo + ": " + matches
						+ " (tsMuxeR: " + binary + ")");
			}
			if (!matches.isEmpty()) {
				Path match = matches.get(0);
				if (text && !extensionOf(match).equalsIgnoreCase(extensionForTrack(entry.getValue()))) {
					throw new IOException("Unexpected tsMuxeR output for text track " + trackNo + ": expected ."
							+ extensionForTrack(entry.getValue()) + " but found " + match.getFileName() + " (tsMuxeR: "
							+ binary + ")");
				}
				mapped.put(trackNo, match);
				used.add(match);
			}
		}

		Map<String, List<Integer>> tracksByExt = new LinkedHashMap<>();
		for (Map.Entry<Integer, SourceMediaInfo.SourceTrack> entry : tracksByNumber.entrySet()) {
			if (mapped.containsKey(entry.getKey())) {
				continue;
			}
			String ext = extensionForTrack(entry.getValue()).toLowerCase(Locale.ROOT);
			tracksByExt.computeIfAbsent(ext, k -> new ArrayList<>()).add(entry.getKey());
		}

		for (Map.Entry<String, List<Integer>> entry : tracksByExt.entrySet()) {
			String ext = entry.getKey();
			List<Integer> trackNos = entry.getValue();
			List<Path> candidates = available.stream().filter(p -> !used.contains(p))
					.filter(p -> extensionOf(p).equalsIgnoreCase(ext)).sorted(Comparator.comparing(Path::toString))
					.collect(Collectors.toList());

			boolean hasText = trackNos.stream()
					.anyMatch(n -> tracksByNumber.get(n).getCodingType() == StreamCodingType.TEXT_SUBTITLE);
			if (candidates.size() != trackNos.size() || (hasText && trackNos.size() != 1)) {
				throw new IOException("Cannot map tsMuxeR outputs for extension '" + ext + "': expected "
						+ trackNos.size() + " file(s) for tracks " + trackNos + " but found " + candidates.size()
						+ " candidate(s): " + candidates.stream().map(Path::getFileName).collect(Collectors.toList())
						+ (hasText ? "; text outputs must be unambiguous (tsMuxeR: " + binary + ")" : ""));
			}

			for (int i = 0; i < trackNos.size(); i++) {
				Path candidate = candidates.get(i);
				mapped.put(trackNos.get(i), candidate);
				used.add(candidate);
			}
		}

		if (mapped.size() != tracksByNumber.size()) {
			Set<Integer> missing = new HashSet<>(tracksByNumber.keySet());
			missing.removeAll(mapped.keySet());
			throw new IOException("Cannot map demux output(s) for track(s): " + missing + ". Available files: "
					+ available.stream().map(Path::getFileName).collect(Collectors.toList()));
		}

		return mapped;
	}

	static String buildDemuxMeta(Path sourcePath, Collection<SourceMediaInfo.SourceTrack> tracks) {
		StringBuilder meta = new StringBuilder(
				"MUXOPT --no-pcr-on-video-pid --new-audio-pes --demux --vbr --vbv-len=500");
		for (SourceMediaInfo.SourceTrack track : tracks) {
			meta.append('\n');
			meta.append(buildMetaTrackLine(sourcePath, track));
		}
		String metaContent = meta.toString();
		log.debug("tsMuxeR demux meta file content:\n{}", metaContent);
		return metaContent;
	}

	private static String buildMetaTrackLine(Path sourcePath, SourceMediaInfo.SourceTrack track) {
		StringBuilder line = new StringBuilder();
		line.append(track.getCodingType() == StreamCodingType.TEXT_SUBTITLE ? "S_TEXT/UTF8"
				: TsMuxerUtils.tsmuxerCodecFor(track));
		line.append(", \"").append(sourcePath.toAbsolutePath()).append("\"");

		if (track.getCodingType() == StreamCodingType.TEXT_SUBTITLE) {
			line.append(", keep-text");
		} else if (track.getCodingType() == StreamCodingType.PRESENTATION_GRAPHICS) {
			line.append(", no-forced-track");
		}

		line.append(", track=").append(track.getTrackNumber());
		line.append(", lang=")
				.append(track.getLanguage() == null || track.getLanguage().isBlank() ? "und" : track.getLanguage());
		return line.toString();
	}

	private static boolean fileNameContainsTrackNumberToken(String fileName, int trackNo) {
		Matcher matcher = TRACK_TOKEN.matcher(fileName);
		String lastTrack = null;
		while (matcher.find()) {
			lastTrack = matcher.group(1);
		}
		return Integer.toString(trackNo).equals(lastTrack);
	}

	private static String extensionOf(Path path) {
		String name = path.getFileName().toString();
		int idx = name.lastIndexOf('.');
		return idx >= 0 ? name.substring(idx + 1) : "";
	}

	private static boolean isSupportedTextFormat(String format) {
		return format != null
				&& (format.equalsIgnoreCase("srt") || format.equalsIgnoreCase("ass") || format.equalsIgnoreCase("ssa"));
	}

	private static String extensionForTrack(SourceMediaInfo.SourceTrack track) {
		if (track == null || track.getCodingType() == null) {
			return "bin";
		}
		if (track.getCodingType() == StreamCodingType.TEXT_SUBTITLE && track.getSubtitleFormat() != null) {
			String format = track.getSubtitleFormat().toLowerCase(Locale.ROOT);
			if ("ass".equals(format) || "ssa".equals(format) || "srt".equals(format)) {
				return format;
			}
		}
		return TRACK_EXTENSION_MAP.getOrDefault(track.getCodingType(), "bin");
	}

	// static map for track coding type to file extension, default to "bin" if unknown
	private static final Map<StreamCodingType, String> TRACK_EXTENSION_MAP = Map.ofEntries(
			Map.entry(StreamCodingType.H264_AVC, "h264"), Map.entry(StreamCodingType.H265_HEVC, "h265"),
			Map.entry(StreamCodingType.MPEG2_VIDEO, "m2v"), Map.entry(StreamCodingType.VC1, "vc1"),
			Map.entry(StreamCodingType.DOLBY_AC3, "ac3"), Map.entry(StreamCodingType.DOLBY_AC3_PLUS, "eac3"),
			Map.entry(StreamCodingType.DOLBY_TRUEHD, "thd"), Map.entry(StreamCodingType.DTS, "dts"),
			Map.entry(StreamCodingType.DTS_HD, "dtshd"), Map.entry(StreamCodingType.DTS_HD_MASTER_AUDIO, "dtsma"),
			Map.entry(StreamCodingType.LPCM, "lpcm"), Map.entry(StreamCodingType.PRESENTATION_GRAPHICS, "pgs"),
			Map.entry(StreamCodingType.TEXT_SUBTITLE, "srt"));

	private static long resolveTimeoutMs() {
		String value = BrtsFileConfig.getInstance().getProperty(TSMUXER_TIMEOUT_MS);
		if (value == null || value.isBlank()) {
			return DEFAULT_TIMEOUT_MS;
		}
		try {
			long parsed = Long.parseLong(value);
			return parsed > 0 ? parsed : DEFAULT_TIMEOUT_MS;
		} catch (NumberFormatException e) {
			log.warn("Invalid timeout '{}' for {}, using default {} ms", value, TSMUXER_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
			return DEFAULT_TIMEOUT_MS;
		}
	}
}
