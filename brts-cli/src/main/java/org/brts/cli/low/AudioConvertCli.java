/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/main/java/org/brts/cli/low/AudioConvertCli.java' is part of BRTS.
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

package org.brts.cli.low;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.function.Function;

import org.brts.cli.BaseOptions;
import org.brts.cli.FeatureRunner;
import org.brts.common.model.StreamCodingType;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.utils.AudioUtils;
import org.brts.common.utils.AudioUtils.Ac3ConversionMode;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.kohsuke.args4j.Option;

/** CLI entry point for elementary-audio conversion, without extraction, retiming or muxing. */
public class AudioConvertCli {
	/** Supported conversion targets. DTS extracts the core only from DTS-HD HRA or DTS-HD MA sources. */
	public enum ConversionMode {
		AC3_640_KBPS_5_1, AC3_192_KBPS_STEREO, TRUEHD_AC3_CORE, DTS;

		private Ac3ConversionMode ac3Mode() {
			return switch (this) {
			case AC3_640_KBPS_5_1 -> Ac3ConversionMode.AC3_640_KBPS_5_1;
			case AC3_192_KBPS_STEREO -> Ac3ConversionMode.AC3_192_KBPS_STEREO;
			case DTS, TRUEHD_AC3_CORE -> throw new IllegalStateException(this + " is not an AC-3 encoding mode");
			};
		}
	}

	/** Required input, destination and conversion target. */
	public static class ConvertOptions extends BaseOptions {
		/** Probeable audio elementary stream, not headerless PCM. */
		@Option(name = "--input", required = true, metaVar = "FILE", usage = "Input audio elementary stream, or M2TS with --input-pid (not headerless PCM)")
		File input;

		@Option(name = "--input-pid", metaVar = "PID", usage = "Exact audio PID in a 192-byte M2TS input, decimal or 0x-prefixed hexadecimal; AC-3 encoding only, LPCM disabled until sample timing is validated; no output timeline preservation guarantee")
		String inputPid;

		/** Destination must not already exist. */
		@Option(name = "--output", required = true, metaVar = "FILE", usage = "Output raw elementary stream; existing files are never overwritten")
		File output;

		/** AC-3 profiles encode at 48 kHz; core modes extract without re-encoding. */
		@Option(name = "--mode", required = true, metaVar = "MODE", usage = "AC3_640_KBPS_5_1 or AC3_192_KBPS_STEREO (encode at 48 kHz); TRUEHD_AC3_CORE extracts the embedded 48 kHz AC-3 core without re-encoding (actual channels and bitrate preserved; fails if absent or invalid); DTS extracts a DTS-HD core")
		ConversionMode mode;

		@Option(name = "--metadata-output", usage = "Write probed output audio metadata JSON to this new file")
		File metadataOutput;

		@Option(name = "--resume-generated-output", usage = "Resume a generated batch output if its audio and metadata were already published")
		boolean resumeGeneratedOutput;
	}

	@FunctionalInterface
	interface Conversion {
		void convert(Path input, Path output, ConversionMode mode) throws IOException;
	}

	@FunctionalInterface
	interface TrueHdConversion {
		void convert(Path input, Path output) throws IOException;
	}

	@FunctionalInterface
	interface DtsConversion {
		void convert(Path input, Path output) throws IOException;
	}

	@FunctionalInterface
	interface PidProbe {
		AudioInfo probe(Path input, int pid) throws IOException;
	}

	/** Converts audio using FFmpeg, with dedicated TrueHD-to-AC-3 and DTS-HD core extraction paths. */
	public static class Convert extends FeatureRunner<ConvertOptions> {
		private static final String PID_ROUTE = AudioUtils.M2TS_PID_CONVERSION_ROUTE;
		private final Function<Path, AudioInfo> probe;
		private final Conversion conversion;
		private final TrueHdConversion trueHdConversion;
		private final DtsConversion dtsConversion;
		private final PidProbe pidProbe;

		public Convert() {
			this(AudioUtils::probeAudioInfo,
					(input, output, mode) -> AudioUtils.convertToAc3(input, output, mode.ac3Mode()),
					AudioUtils::downgradeTrueHdToAc3, AudioUtils::reduceToDTSCore);
		}

		Convert(Function<Path, AudioInfo> probe, Conversion conversion, TrueHdConversion trueHdConversion,
				DtsConversion dtsConversion) {
			this(probe, conversion, trueHdConversion, dtsConversion, AudioUtils::probeM2tsAudioInfo);
		}

		Convert(Function<Path, AudioInfo> probe, Conversion conversion, TrueHdConversion trueHdConversion,
				DtsConversion dtsConversion, PidProbe pidProbe) {
			this.probe = Objects.requireNonNull(probe);
			this.conversion = Objects.requireNonNull(conversion);
			this.trueHdConversion = Objects.requireNonNull(trueHdConversion);
			this.dtsConversion = Objects.requireNonNull(dtsConversion);
			this.pidProbe = Objects.requireNonNull(pidProbe);
		}

		@Override
		public String getCommandName() {
			return "audio-convert";
		}

		@Override
		public String getDescription() {
			return "Convert elementary audio or an M2TS audio PID to AC-3, or extract an elementary-stream audio core";
		}

		@Override
		protected void execute(ConvertOptions opts) throws IOException {
			Path input = opts.input.toPath();
			Path output = opts.output.toPath();
			Integer pid = parsePid(opts.inputPid);
			if (pid != null && (opts.mode == ConversionMode.DTS || opts.mode == ConversionMode.TRUEHD_AC3_CORE))
				throw new IllegalArgumentException("--input-pid supports AC-3 encoding modes only");
			if (opts.resumeGeneratedOutput && opts.metadataOutput == null)
				throw new IllegalArgumentException("--resume-generated-output requires --metadata-output");
			Path metadataPath = opts.metadataOutput == null ? null
					: opts.metadataOutput.toPath().toAbsolutePath().normalize();
			validateDistinctPaths(input, output, "Input and output");
			if (metadataPath != null) {
				validateDistinctPaths(input, metadataPath, "Input and metadata");
				validateDistinctPaths(output, metadataPath, "Output and metadata");
				if (!Files.isDirectory(metadataPath.getParent()))
					throw new IOException(
							"Audio metadata parent directory does not exist: " + metadataPath.getParent());
				if (!opts.resumeGeneratedOutput && Files.exists(metadataPath))
					throw new IOException("Audio metadata destination already exists: " + metadataPath);
			}
			String sourcePath = metadataPath == null && pid == null ? null : input.toRealPath().toString();
			String sourceHash = sourcePath == null ? null : SourceFingerprint.sha256(input);
			AudioInfo sourceInfo = pid == null ? probe.apply(input) : pidProbe.probe(input, pid);
			try {
				if (opts.mode == ConversionMode.DTS) {
					AudioUtils.validateDtsCoreExtraction(sourceInfo);
				} else if (opts.mode == ConversionMode.TRUEHD_AC3_CORE) {
					if (sourceInfo == null
							|| sourceInfo.streamTypeByte() != StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte())
						throw new IllegalArgumentException("TrueHD AC-3 core extraction requires a TrueHD source");
				} else {
					AudioUtils.validateAc3Conversion(sourceInfo, opts.mode.ac3Mode());
				}
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Cannot convert audio '" + input + "': " + e.getMessage(), e);
			}
			// Check before resume or deletion: old metadata and matching PTS cannot establish sample alignment.
			if (pid != null && sourceInfo.streamTypeByte() == StreamCodingType.LPCM.getCodingTypeByte())
				AudioUtils.rejectUnprovenLpcmConversionTiming();
			if (opts.resumeGeneratedOutput && (Files.exists(output) || Files.exists(metadataPath))) {
				if (Files.isRegularFile(output) && Files.isRegularFile(metadataPath)) {
					if (resumeMatches(input, output, metadataPath, opts.mode, pid, sourcePath, sourceHash,
							sourceInfo)) {
						System.out.println("Audio conversion already complete → " + output + " (" + opts.mode + ")");
						return;
					}
				}
				verifySource(input, sourcePath, sourceHash);
				Files.deleteIfExists(metadataPath);
				Files.deleteIfExists(output);
			}
			if (opts.mode == ConversionMode.DTS) {
				dtsConversion.convert(input, output);
			} else if (opts.mode == ConversionMode.TRUEHD_AC3_CORE) {
				trueHdConversion.convert(input, output);
			} else if (pid != null) {
				Path parent = output.toAbsolutePath().getParent();
				Path staged = Files.createTempFile(parent, ".audio-pid-", ".ac3");
				try {
					Files.delete(staged);
					AudioUtils.convertM2tsAudioToAc3(input, pid, staged, opts.mode.ac3Mode());
					verifySource(input, sourcePath, sourceHash);
					Files.move(staged, output);
				} finally {
					Files.deleteIfExists(staged);
				}
			} else {
				conversion.convert(input, output, opts.mode);
			}
			if (opts.metadataOutput != null) {
				try {
					verifySource(input, sourcePath, sourceHash);
				} catch (IOException e) {
					Files.deleteIfExists(output);
					throw e;
				}
				AudioInfo outputInfo = probe.apply(output);
				if (outputInfo == null || !matchesMode(outputInfo, opts.mode))
					throw new IOException("Converted audio output does not match " + opts.mode + ": " + outputInfo);
				Path temporaryMetadata = Files.createTempFile(metadataPath.getParent(), ".audio-metadata-", ".json");
				try {
					try (var writer = Files.newBufferedWriter(temporaryMetadata, StandardCharsets.UTF_8,
							StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
						com.fasterxml.jackson.databind.node.ObjectNode metadata = JsonMapperFactory.get()
								.valueToTree(outputInfo);
						metadata.put("conversionMode", opts.mode.name());
						metadata.put("identityVersion", 1);
						metadata.put("sourcePath", sourcePath);
						metadata.put("sourceSha256", sourceHash);
						if (pid == null)
							metadata.putNull("inputPid");
						else {
							metadata.put("inputPid", pid);
							metadata.put("inputRoute", PID_ROUTE);
							metadata.set("sourceAudio", JsonMapperFactory.get().valueToTree(sourceInfo));
						}
						metadata.put("outputSha256", SourceFingerprint.sha256(output));
						JsonMapperFactory.get().writeValue(writer, metadata);
					}
					Files.move(temporaryMetadata, metadataPath);
				} finally {
					Files.deleteIfExists(temporaryMetadata);
				}
			}
			System.out.println("Audio conversion complete → " + output + " (" + opts.mode + ")");
		}

		private static Integer parsePid(String value) {
			if (value == null)
				return null;
			try {
				if (!value.matches("(?:[0-9]+|0[xX][0-9a-fA-F]+)"))
					throw new NumberFormatException();
				int pid = value.startsWith("0x") || value.startsWith("0X") ? Integer.parseInt(value.substring(2), 16)
						: Integer.parseInt(value, 10);
				if (pid <= 0 || pid >= 0x1fff)
					throw new NumberFormatException();
				return pid;
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("Invalid --input-pid: " + value, e);
			}
		}

		private boolean resumeMatches(Path input, Path output, Path metadata, ConversionMode mode, Integer pid,
				String sourcePath, String sourceHash, AudioInfo sourceInfo) throws IOException {
			try {
				var recorded = JsonMapperFactory.get().readTree(metadata.toFile());
				if (recorded == null || !recorded.isObject())
					return false;
				AudioInfo recordedInfo = JsonMapperFactory.get().treeToValue(recorded, AudioInfo.class);
				AudioInfo outputInfo = probe.apply(output);
				boolean matches = recorded.path("identityVersion").asInt() == 1
						&& sourcePath.equals(recorded.path("sourcePath").asText())
						&& sourceHash.equals(recorded.path("sourceSha256").asText())
						&& (pid == null
								|| PID_ROUTE.equals(recorded.path("inputRoute").asText()) && sameAudioInfo(sourceInfo,
										JsonMapperFactory.get().treeToValue(recorded.path("sourceAudio"),
												AudioInfo.class)))
						&& (pid == null ? recorded.path("inputPid").isNull()
								: recorded.path("inputPid").isIntegralNumber()
										&& recorded.path("inputPid").canConvertToInt()
										&& recorded.path("inputPid").asInt() == pid)
						&& SourceFingerprint.sha256(output).equals(recorded.path("outputSha256").asText())
						&& mode.name().equals(recorded.path("conversionMode").asText())
						&& sameAudioInfo(outputInfo, recordedInfo) && matchesMode(outputInfo, mode);
				if (matches)
					verifySource(input, sourcePath, sourceHash);
				return matches;
			} catch (com.fasterxml.jackson.core.JsonProcessingException e) {
				return false;
			}
		}

		private static void verifySource(Path input, String sourcePath, String sourceHash) throws IOException {
			if (!sourcePath.equals(input.toRealPath().toString())
					|| !sourceHash.equals(SourceFingerprint.sha256(input)))
				throw new IOException("Audio source changed during conversion: " + input);
		}

		private static void validateDistinctPaths(Path first, Path second, String description) throws IOException {
			Path absoluteFirst = first.toAbsolutePath();
			Path absoluteSecond = second.toAbsolutePath();
			if (absoluteFirst.normalize().equals(absoluteSecond.normalize())
					|| resolvedParentPath(absoluteFirst).equals(resolvedParentPath(absoluteSecond))
					|| Files.exists(absoluteFirst) && Files.exists(absoluteSecond)
							&& Files.isSameFile(absoluteFirst, absoluteSecond))
				throw new IllegalArgumentException(
						description + " paths must be different: '" + first + "' and '" + second + "'");
		}

		private static Path resolvedParentPath(Path path) throws IOException {
			Path parent = path.getParent();
			return parent != null && Files.isDirectory(parent) ? parent.toRealPath().resolve(path.getFileName()) : path;
		}

		private static boolean sameAudioInfo(AudioInfo actual, AudioInfo recorded) {
			return actual != null && recorded != null && actual.streamTypeByte() == recorded.streamTypeByte()
					&& actual.channels() == recorded.channels() && actual.sampleRateHz() == recorded.sampleRateHz()
					&& actual.bitrateKbps() == recorded.bitrateKbps()
					&& Math.abs(actual.durationSeconds() - recorded.durationSeconds()) <= 0.001;
		}

		private static boolean matchesMode(AudioInfo info, ConversionMode mode) {
			return switch (mode) {
			case TRUEHD_AC3_CORE -> info.streamTypeByte() == StreamCodingType.DOLBY_AC3.getCodingTypeByte()
					&& info.channels() > 0 && info.sampleRateHz() == 48_000 && info.bitrateKbps() > 0;
			case AC3_640_KBPS_5_1 -> info.streamTypeByte() == 0x81 && info.channels() == 6
					&& info.sampleRateHz() == 48_000 && info.bitrateKbps() == 640;
			case AC3_192_KBPS_STEREO -> info.streamTypeByte() == 0x81 && info.channels() == 2
					&& info.sampleRateHz() == 48_000 && info.bitrateKbps() == 192;
			case DTS -> info.streamTypeByte() == 0x82 && info.channels() > 0 && info.sampleRateHz() > 0
					&& info.bitrateKbps() > 0 && info.bitrateKbps() <= 1536;
			};
		}
	}
}
