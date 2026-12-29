/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/low/AudioConvertCliTest.java' is part of BRTS.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.brts.cli.LowLevelDispatcher;
import org.brts.common.json.JsonMapperFactory;
import org.brts.cli.low.AudioConvertCli.Convert;
import org.brts.cli.low.AudioConvertCli.ConversionMode;
import org.brts.cli.low.AudioConvertCli.ConvertOptions;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.brts.common.utils.AudioUtils;
import org.brts.common.utils.ProcessUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.CmdLineParser;

/** CLI routing tests and optional real-media integration tests. */
class AudioConvertCliTest {
	@TempDir
	Path temp;

	private static ConvertOptions options(ConversionMode mode) throws CmdLineException {
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", "source audio.thd", "--output", "converted audio.ac3",
				"--mode", mode.name(), "--no-banner", "--error-details", "--no-exit-on-failure");
		return options;
	}

	@Test
	void registeredWithDiscoverableOptions() {
		assertThat(LowLevelDispatcher.getLevelDispatcher().getRunners())
				.anyMatch(runner -> runner instanceof Convert && runner.getCommandName().equals("audio-convert"));
		assertThat(new Convert().getOptionsType()).isEqualTo(ConvertOptions.class);
	}

	@ParameterizedTest
	@EnumSource(ConversionMode.class)
	void parsesTypedProfilesAndInheritedFlags(ConversionMode mode) throws Exception {
		ConvertOptions options = options(mode);
		assertThat(options.mode).isEqualTo(mode);
		assertThat(options.input.toPath()).isEqualTo(Path.of("source audio.thd"));
		assertThat(options.output.toPath()).isEqualTo(Path.of("converted audio.ac3"));
		assertThat(options.isNoBanner()).isTrue();
		assertThat(options.isErrorDetails()).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "--input", "--output", "--mode" })
	void requiresAllThreeOptions(String missing) {
		List<String> args = new ArrayList<>();
		if (!missing.equals("--input"))
			args.addAll(List.of("--input", "source.ac3"));
		if (!missing.equals("--output"))
			args.addAll(List.of("--output", "out.ac3"));
		if (!missing.equals("--mode"))
			args.addAll(List.of("--mode", "AC3_192_KBPS_STEREO"));
		assertThatThrownBy(() -> new CmdLineParser(new ConvertOptions()).parseArgument(args))
				.isInstanceOf(CmdLineException.class).hasMessageContaining(missing);
	}

	@Test
	void rejectsUnsupportedMode() {
		assertThatThrownBy(() -> new CmdLineParser(new ConvertOptions()).parseArgument("--input", "in.ac3", "--output",
				"out.ac3", "--mode", "UNKNOWN")).isInstanceOf(CmdLineException.class).hasMessageContaining("--mode");
	}

	@ParameterizedTest
	@ValueSource(strings = { "0", "0x0", "0x1fff", "8192", "+4352", "0x+1100", " 4352", "0x", "-1" })
	void rejectsMalformedOrReservedInputPidsBeforeProbing(String pid) throws Exception {
		ConvertOptions options = options(ConversionMode.AC3_192_KBPS_STEREO);
		options.inputPid = pid;
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Invalid --input-pid");
	}

	@Test
	void rejectsLpcmCachedAndFreshOutputsBeforeResumeAtAllRates() throws Exception {
		Path input = Files.writeString(temp.resolve("source.m2ts"), "source");
		Path output = temp.resolve("output.ac3"), metadata = temp.resolve("metadata.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--input-pid", "0x1100", "--output",
				output.toString(), "--mode", "AC3_192_KBPS_STEREO", "--metadata-output", metadata.toString(),
				"--resume-generated-output");
		for (int rate : new int[] { 48_000, 96_000, 192_000 }) {
			AudioInfo source = new AudioInfo(1, 0x80, 2, rate, 0);
			AudioInfo encoded = new AudioInfo(1, 0x81, 2, 48_000, 192);
			Convert runner = new Convert(path -> encoded, (a, b, mode) -> {
				throw new AssertionError();
			}, (a, b) -> {
				throw new AssertionError();
			}, (a, b) -> {
				throw new AssertionError();
			}, (path, pid) -> source);
			Files.deleteIfExists(output);
			Files.deleteIfExists(metadata);
			assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
					.hasMessageContaining("sample delay");
			assertThat(output).doesNotExist();
			assertThat(metadata).doesNotExist();
			Files.writeString(output, "cached");
			var cached = (com.fasterxml.jackson.databind.node.ObjectNode) JsonMapperFactory.get().valueToTree(encoded);
			cached.put("identityVersion", 1).put("inputRoute", AudioUtils.M2TS_PID_CONVERSION_ROUTE)
					.put("inputPid", 0x1100).put("sourcePath", input.toRealPath().toString())
					.put("sourceSha256", org.brts.common.m2ts.SourceFingerprint.sha256(input))
					.put("outputSha256", org.brts.common.m2ts.SourceFingerprint.sha256(output))
					.put("conversionMode", "AC3_192_KBPS_STEREO");
			cached.set("sourceAudio", JsonMapperFactory.get().valueToTree(source));
			JsonMapperFactory.get().writeValue(metadata.toFile(), cached);
			byte[] savedMetadata = Files.readAllBytes(metadata);
			assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
					.hasMessageContaining("sample delay");
			assertThat(Files.readString(output)).isEqualTo("cached");
			assertThat(Files.readAllBytes(metadata)).isEqualTo(savedMetadata);
		}
	}

	@Test
	void resumeRebuildsOnMalformedSidecarAndChangedSourceOrOutput() throws Exception {
		Path input = Files.writeString(temp.resolve("source.dts"), "source");
		Path output = temp.resolve("core.dts");
		Path metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"DTS", "--metadata-output", metadata.toString(), "--resume-generated-output");
		AtomicInteger conversions = new AtomicInteger();
		Convert runner = new Convert(path -> path.equals(input) ? new AudioInfo(10, 0x86, 6, 48_000, 4000)
				: new AudioInfo(10, 0x82, 6, 48_000, 1509), (source, destination, mode) -> {
					throw new AssertionError("not AC-3");
				}, (source, destination) -> {
					throw new AssertionError("not TrueHD");
				}, (source, destination) -> Files.writeString(destination, "core" + conversions.incrementAndGet()));
		runner.execute(options);
		runner.execute(options);
		assertThat(conversions).hasValue(1);
		Files.writeString(metadata, "{");
		runner.execute(options);
		assertThat(conversions).hasValue(2);
		Files.writeString(output, "tampered");
		runner.execute(options);
		assertThat(conversions).hasValue(3);
		Files.writeString(input, "different source");
		runner.execute(options);
		assertThat(conversions).hasValue(4);
	}

	@Test
	void rejectsSourceMutationDuringConversionWithoutPublishingMetadata() throws Exception {
		Path input = Files.writeString(temp.resolve("source.dts"), "source");
		Path output = temp.resolve("core.dts"), metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"DTS", "--metadata-output", metadata.toString());
		Convert runner = new Convert(path -> new AudioInfo(10, 0x86, 6, 48_000, 4000), (source, destination, mode) -> {
			throw new AssertionError("not AC-3");
		}, (source, destination) -> {
			throw new AssertionError("not TrueHD");
		}, (source, destination) -> {
			Files.writeString(destination, "core");
			Files.writeString(source, "changed");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("source changed");
		assertThat(output).doesNotExist();
		assertThat(metadata).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(strings = { "input-output", "input-metadata", "output-metadata" })
	void resumeRejectsCollidingNormalizedPathsBeforeProbingOrDeleting(String collision) throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		Path output = Files.writeString(temp.resolve("output.ac3"), "output");
		Path metadata = Files.writeString(temp.resolve("metadata.json"), "metadata");
		Path aliasInput = temp.resolve("unused").resolve("..").resolve("source.thd");
		Path aliasOutput = temp.resolve("unused").resolve("..").resolve("output.ac3");
		ConvertOptions options = new ConvertOptions();
		options.input = input.toFile();
		options.output = (collision.equals("input-output") ? aliasInput : output).toFile();
		options.metadataOutput = (collision.equals("input-metadata") ? aliasInput
				: collision.equals("output-metadata") ? aliasOutput : metadata).toFile();
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		options.resumeGeneratedOutput = true;
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("paths must be different");
		assertThat(Files.readString(input)).isEqualTo("source");
		assertThat(Files.readString(output)).isEqualTo("output");
		assertThat(Files.readString(metadata)).isEqualTo("metadata");
	}

	@Test
	void resumeRejectsExistingFileAliasesAndAliasedOutputParents() throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		Path hardLink = Files.createLink(temp.resolve("hardlink.thd"), input);
		Path symlink = Files.createSymbolicLink(temp.resolve("symlink.thd"), input);
		Path directoryAlias = Files.createSymbolicLink(temp.resolve("alias"), temp);
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		for (Path alias : List.of(hardLink, symlink)) {
			ConvertOptions options = new ConvertOptions();
			options.input = input.toFile();
			options.output = alias.toFile();
			options.metadataOutput = temp.resolve("metadata.json").toFile();
			options.mode = ConversionMode.TRUEHD_AC3_CORE;
			options.resumeGeneratedOutput = true;
			assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Input and output");
			options.output = temp.resolve("output.ac3").toFile();
			options.metadataOutput = alias.toFile();
			assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Input and metadata");
		}
		ConvertOptions options = new ConvertOptions();
		options.input = input.toFile();
		options.output = temp.resolve("new-output.ac3").toFile();
		options.metadataOutput = directoryAlias.resolve("new-output.ac3").toFile();
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		options.resumeGeneratedOutput = true;
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Output and metadata");
		assertThat(Files.readString(input)).isEqualTo("source");
		assertThat(Files.readString(hardLink)).isEqualTo("source");
		assertThat(Files.readString(symlink)).isEqualTo("source");
	}

	@Test
	void resumeRejectsAliasThroughSymlinkAndParentTraversal() throws Exception {
		Path realDirectory = Files.createDirectory(temp.resolve("real"));
		Path nested = Files.createDirectory(realDirectory.resolve("nested"));
		Path input = Files.writeString(realDirectory.resolve("source.thd"), "source");
		Path alias = Files.createSymbolicLink(temp.resolve("nested-link"), nested);
		ConvertOptions options = new ConvertOptions();
		options.input = input.toFile();
		options.output = alias.resolve("..").resolve("source.thd").toFile();
		options.metadataOutput = temp.resolve("metadata.json").toFile();
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		options.resumeGeneratedOutput = true;
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Input and output");
		assertThat(Files.readString(input)).isEqualTo("source");
	}

	@Test
	void rejectsMetadataCollisionWithoutResume() throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		ConvertOptions options = new ConvertOptions();
		options.input = input.toFile();
		options.output = temp.resolve("core.ac3").toFile();
		options.metadataOutput = input.toFile();
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Input and metadata");
		assertThat(Files.readString(input)).isEqualTo("source");
	}

	@Test
	void resumeRejectsMissingMetadataParentBeforeDeletingOutput() throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		Path output = Files.writeString(temp.resolve("output.ac3"), "output");
		ConvertOptions options = new ConvertOptions();
		options.input = input.toFile();
		options.output = output.toFile();
		options.metadataOutput = temp.resolve("missing").resolve("metadata.json").toFile();
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		options.resumeGeneratedOutput = true;
		Convert runner = new Convert(path -> {
			throw new AssertionError("must not probe");
		}, (source, destination, mode) -> {
			throw new AssertionError("must not convert");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		}, (source, destination) -> {
			throw new AssertionError("must not extract");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("metadata parent directory does not exist");
		assertThat(Files.readString(input)).isEqualTo("source");
		assertThat(Files.readString(output)).isEqualTo("output");
	}

	@ParameterizedTest
	@EnumSource(value = ConversionMode.class, names = { "AC3_640_KBPS_5_1", "AC3_192_KBPS_STEREO", "TRUEHD_AC3_CORE" })
	void routesTrueHdByTargetAndForwardsPaths(ConversionMode mode) throws Exception {
		List<String> calls = new ArrayList<>();
		Convert runner = new Convert(input -> {
			assertThat(input).isEqualTo(Path.of("source audio.thd"));
			return new AudioInfo(10, 0x83, 8, 96_000, 4000);
		}, (input, output, target) -> {
			assertThat(input).isEqualTo(Path.of("source audio.thd"));
			assertThat(output).isEqualTo(Path.of("converted audio.ac3"));
			assertThat(target).isEqualTo(mode);
			calls.add("generic");
		}, (input, output) -> {
			assertThat(input).isEqualTo(Path.of("source audio.thd"));
			assertThat(output).isEqualTo(Path.of("converted audio.ac3"));
			calls.add("truehd");
		}, (input, output) -> calls.add("dts"));
		runner.execute(options(mode));
		assertThat(calls).containsExactly(mode == ConversionMode.TRUEHD_AC3_CORE ? "truehd" : "generic");
	}

	@ParameterizedTest
	@ValueSource(ints = { 0x81, 0x82, 0x80, 0 })
	void otherReadableCodecsUseGenericConversion(int streamType) throws Exception {
		List<ConversionMode> calls = new ArrayList<>();
		Convert runner = new Convert(input -> new AudioInfo(10, streamType, 6, 48_000, 448),
				(input, output, mode) -> calls.add(mode), (input, output) -> {
					throw new AssertionError("Not TrueHD");
				}, (input, output) -> {
					throw new AssertionError("Not DTS");
				});
		runner.execute(options(ConversionMode.AC3_640_KBPS_5_1));
		assertThat(calls).containsExactly(ConversionMode.AC3_640_KBPS_5_1);
	}

	@Test
	void rejectsInvalidTasksBeforeEitherConverterRuns() throws Exception {
		for (AudioInfo info : new AudioInfo[] { null, new AudioInfo(-1, 0, 0, 0, 0),
				new AudioInfo(10, 0x82, 2, 48_000, 2000), new AudioInfo(10, 0x81, 6, 48_000, 640) }) {
			Convert runner = new Convert(input -> info, (input, output, mode) -> {
				throw new AssertionError("Generic conversion must not run");
			}, (input, output) -> {
				throw new AssertionError("TrueHD conversion must not run");
			}, (input, output) -> {
				throw new AssertionError("DTS conversion must not run");
			});
			assertThatThrownBy(() -> runner.execute(options(ConversionMode.AC3_640_KBPS_5_1)))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("source audio.thd");
		}
	}

	@ParameterizedTest
	@EnumSource(value = ConversionMode.class, names = { "AC3_640_KBPS_5_1", "AC3_192_KBPS_STEREO", "TRUEHD_AC3_CORE" })
	void reportsSuccessOnlyAfterSuccessfulConversion(ConversionMode mode) throws Exception {
		IOException failure = new IOException("encoder failed");
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		PrintStream original = System.out;
		try (PrintStream captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
			System.setOut(captured);
			Convert runner = new Convert(input -> new AudioInfo(10, 0x83, 8, 96_000, 4000),
					(input, destination, target) -> {
						throw failure;
					}, (input, destination) -> {
						throw failure;
					}, (input, destination) -> {
						throw failure;
					});
			assertThatThrownBy(() -> runner.execute(options(mode))).isSameAs(failure);
			assertThat(output.toString(StandardCharsets.UTF_8)).isEmpty();
			new Convert(input -> new AudioInfo(10, 0x83, 8, 96_000, 4000), (input, destination, target) -> {
			}, (input, destination) -> {
			}, (input, destination) -> {
			}).execute(options(mode));
			assertThat(output.toString(StandardCharsets.UTF_8)).contains("Audio conversion complete",
					"converted audio.ac3", mode.name());
		} finally {
			System.setOut(original);
		}
	}

	@Test
	void routesDtsHdToCoreExtractionOnly() throws Exception {
		List<String> calls = new ArrayList<>();
		Convert runner = new Convert(input -> new AudioInfo(10, 0x86, 6, 96_000, 4000),
				(input, output, mode) -> calls.add("generic"), (input, output) -> calls.add("truehd"),
				(input, output) -> calls.add("dts"));
		runner.execute(options(ConversionMode.DTS));
		assertThat(calls).containsExactly("dts");
	}

	@Test
	void extractsRealDtsHdCoreThroughCli() throws Exception {
		String sourceProperty = System.getProperty("brts.dts.test.source");
		assumeTrue(sourceProperty != null && !sourceProperty.isBlank(),
				"Set brts.dts.test.source to a DTS-HD HRA or MA elementary stream");
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is required for DTS core extraction");
		Path input = Path.of(sourceProperty);
		AudioInfo sourceInfo = AudioUtils.probeAudioInfo(input);
		assertThat(sourceInfo.streamTypeByte()).isIn(0x85, 0x86);
		Path output = temp.resolve("core.dts");
		Path reference = temp.resolve("reference.dts");
		Path metadata = temp.resolve("core.json");
		ProcessUtils.run(
				List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-i", input.toString(), "-map",
						"0:a:0", "-vn", "-c:a", "copy", "-bsf:a", "dca_core", "-f", "dts", reference.toString()),
				"ffmpeg", "generating DTS core reference");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"DTS", "--metadata-output", metadata.toString(), "--resume-generated-output");
		Convert runner = new Convert();
		runner.execute(options);
		runner.execute(options);
		assertThat(Files.size(output)).isPositive();
		assertThat(Files.mismatch(output, reference)).isEqualTo(-1);
		AudioInfo outputInfo = AudioUtils.probeAudioInfo(output);
		assertThat(outputInfo.streamTypeByte()).isEqualTo(0x82);
		assertThat(outputInfo.channels()).isPositive();
		assertThat(JsonMapperFactory.get().readValue(metadata.toFile(), AudioInfo.class)).isEqualTo(outputInfo);
	}

	@ParameterizedTest
	@ValueSource(ints = { 1509, 1536 })
	void writesProbedConvertedAudioMetadataWhenRequested(int bitrateKbps) throws Exception {
		Path input = Files.writeString(temp.resolve("source.dts"), "source");
		Path output = temp.resolve("core.dts");
		Path metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"DTS", "--metadata-output", metadata.toString(), "--resume-generated-output", "--no-banner",
				"--no-exit-on-failure");
		List<AudioInfo> probes = new ArrayList<>();
		AtomicInteger conversions = new AtomicInteger();
		Convert runner = new Convert(path -> {
			AudioInfo info = path.equals(input) ? new AudioInfo(10, 0x86, 6, 96_000, 4000)
					: new AudioInfo(10, 0x82, 6, 48_000, bitrateKbps);
			probes.add(info);
			return info;
		}, (source, destination, mode) -> {
			throw new AssertionError("DTS mode must use core extraction");
		}, (source, destination) -> {
			throw new AssertionError("DTS mode must not use TrueHD conversion");
		}, (source, destination) -> {
			conversions.incrementAndGet();
			Files.writeString(destination, "core");
		});

		runner.execute(options);
		runner.execute(options);

		assertThat(probes).hasSize(4);
		assertThat(conversions).hasValue(1);
		assertThat(JsonMapperFactory.get().readValue(metadata.toFile(), AudioInfo.class))
				.isEqualTo(new AudioInfo(10, 0x82, 6, 48_000, bitrateKbps));
	}

	@Test
	void rejectsDtsCoreAboveBitrateLimit() throws Exception {
		Path input = Files.writeString(temp.resolve("source.dts"), "source");
		Path output = temp.resolve("core.dts");
		Path metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"DTS", "--metadata-output", metadata.toString());
		Convert runner = new Convert(path -> path.equals(input) ? new AudioInfo(10, 0x86, 6, 96_000, 4000)
				: new AudioInfo(10, 0x82, 6, 48_000, 1537), (source, destination, mode) -> {
					throw new AssertionError("Not AC-3");
				}, (source, destination) -> {
					throw new AssertionError("Not TrueHD");
				}, (source, destination) -> {
				});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("Converted audio output does not match DTS");
		assertThat(metadata).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(ints = { 1, 2, 6 })
	void acceptsAndResumesTrueHdCoreWithActualProperties(int channels) throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		Path output = temp.resolve("core.ac3");
		Path metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"TRUEHD_AC3_CORE", "--metadata-output", metadata.toString(), "--resume-generated-output");
		AudioInfo core = new AudioInfo(10, 0x81, channels, 48_000, 448);
		AtomicInteger conversions = new AtomicInteger();
		Convert runner = new Convert(path -> path.equals(input) ? new AudioInfo(10, 0x83, 0, 48_000, 0) : core,
				(source, destination, mode) -> {
					throw new AssertionError("must not re-encode");
				}, (source, destination) -> {
					conversions.incrementAndGet();
					Files.writeString(destination, "core");
				}, (source, destination) -> {
					throw new AssertionError("not DTS");
				});
		runner.execute(options);
		runner.execute(options);
		assertThat(conversions).hasValue(1);
		assertThat(JsonMapperFactory.get().readValue(metadata.toFile(), AudioInfo.class)).isEqualTo(core);
		JsonMapperFactory.get().writeValue(metadata.toFile(), new AudioInfo(10, 0x81, channels, 48_000, 640));
		runner.execute(options);
		assertThat(conversions).hasValue(2);
	}

	@Test
	void resumedTrueHdCoreIsNotAcceptedAsFixedProfileEncoding() throws Exception {
		Path input = Files.writeString(temp.resolve("source.thd"), "source");
		Path output = temp.resolve("output.ac3");
		Path metadata = temp.resolve("output.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"TRUEHD_AC3_CORE", "--metadata-output", metadata.toString(), "--resume-generated-output");
		AudioInfo core = new AudioInfo(10, 0x81, 6, 48_000, 640);
		AudioInfo encoded = new AudioInfo(10, 0x81, 6, 48_000, 640);
		var current = new java.util.concurrent.atomic.AtomicReference<>(core);
		AtomicInteger extractions = new AtomicInteger();
		AtomicInteger encodes = new AtomicInteger();
		Convert runner = new Convert(
				path -> path.equals(input) ? new AudioInfo(10, 0x83, 8, 48_000, 4000) : current.get(),
				(source, destination, mode) -> {
					assertThat(mode).isEqualTo(ConversionMode.AC3_640_KBPS_5_1);
					encodes.incrementAndGet();
					current.set(encoded);
					Files.writeString(destination, "encoded");
				}, (source, destination) -> {
					extractions.incrementAndGet();
					Files.writeString(destination, "core");
				}, (source, destination) -> {
					throw new AssertionError("not DTS");
				});
		runner.execute(options);
		runner.execute(options);
		options.mode = ConversionMode.AC3_640_KBPS_5_1;
		runner.execute(options);
		runner.execute(options);
		assertThat(extractions).hasValue(1);
		assertThat(encodes).hasValue(1);
		assertThat(JsonMapperFactory.get().readValue(metadata.toFile(), AudioInfo.class)).isEqualTo(encoded);
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		runner.execute(options);
		runner.execute(options);
		assertThat(extractions).hasValue(2);
		assertThat(encodes).hasValue(1);
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 0x81, 0x82, 0x86, 0x87 })
	void rejectsTrueHdCoreForOtherCodecs(int streamType) throws Exception {
		Convert runner = new Convert(input -> new AudioInfo(10, streamType, 6, 48_000, 640), (input, output, mode) -> {
			throw new AssertionError("not encoding");
		}, (input, output) -> {
			throw new AssertionError("not TrueHD");
		}, (input, output) -> {
			throw new AssertionError("not DTS");
		});
		assertThatThrownBy(() -> runner.execute(options(ConversionMode.TRUEHD_AC3_CORE)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires a TrueHD source");
	}

	@Test
	void trueHdCoreStillRejectsInvalidOutputAndOtherSourcesRemainStrict() throws Exception {
		Files.writeString(temp.resolve("source.thd"), "source");
		Files.writeString(temp.resolve("source.dts"), "source");
		for (AudioInfo core : List.of(new AudioInfo(10, 0x82, 2, 48_000, 448), new AudioInfo(10, 0x81, 2, 44_100, 448),
				new AudioInfo(10, 0x81, 0, 48_000, 448), new AudioInfo(10, 0x81, 2, 48_000, 0))) {
			Path input = temp.resolve("source.thd");
			Path output = temp.resolve("core.ac3");
			ConvertOptions options = new ConvertOptions();
			new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(),
					"--mode", "TRUEHD_AC3_CORE", "--metadata-output", temp.resolve("core.json").toString());
			Convert runner = new Convert(path -> path.equals(input) ? new AudioInfo(10, 0x83, 2, 48_000, 0) : core,
					(source, destination, mode) -> {
					}, (source, destination) -> {
					}, (source, destination) -> {
					});
			assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
					.hasMessageContaining("does not match");
		}
		Path input = temp.resolve("source.dts");
		Path output = temp.resolve("encoded.ac3");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"AC3_640_KBPS_5_1", "--metadata-output", temp.resolve("encoded.json").toString());
		Convert runner = new Convert(path -> path.equals(input) ? new AudioInfo(10, 0x82, 6, 48_000, 1509)
				: new AudioInfo(10, 0x81, 6, 48_000, 448), (source, destination, mode) -> {
				}, (source, destination) -> {
				}, (source, destination) -> {
				});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("does not match");
	}

	@Test
	void extractsAndProbesReal448KbpsCoreWithoutReencoding() throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is needed to generate AC-3 test frames");
		Path reference = temp.resolve("reference.ac3");
		ProcessUtils.run(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"anullsrc=channel_layout=5.1:sample_rate=48000", "-t", "0.2", "-c:a", "ac3", "-b:a", "448k", "-f",
				"ac3", reference.toString()), "ffmpeg", "generating AC-3 test frames");
		byte[] core = Files.readAllBytes(reference);
		byte[] mixed = new byte[10 + core.length];
		mixed[0] = (byte) 0x80;
		mixed[1] = 5;
		System.arraycopy(core, 0, mixed, 10, core.length);
		Path input = Files.write(temp.resolve("source.thd"), mixed);
		Path output = temp.resolve("core.ac3");
		Path metadata = temp.resolve("core.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--output", output.toString(), "--mode",
				"TRUEHD_AC3_CORE", "--metadata-output", metadata.toString(), "--resume-generated-output");
		Convert runner = new Convert(
				path -> path.equals(input) ? new AudioInfo(0.2, 0x83, 6, 48_000, 0) : AudioUtils.probeAudioInfo(path),
				(source, destination, mode) -> {
					throw new AssertionError("must not re-encode");
				}, AudioUtils::downgradeTrueHdToAc3, (source, destination) -> {
					throw new AssertionError("not DTS");
				});
		runner.execute(options);
		runner.execute(options);
		assertThat(Files.mismatch(output, reference)).isEqualTo(-1);
		AudioInfo info = JsonMapperFactory.get().readValue(metadata.toFile(), AudioInfo.class);
		assertThat(info.channels()).isEqualTo(6);
		assertThat(info.bitrateKbps()).isEqualTo(448);
	}

	@ParameterizedTest
	@ValueSource(ints = { 0x82, 0x87, 0x81, 0x83, 0 })
	void rejectsDtsTargetUnlessSourceIsDtsHd(int streamType) throws Exception {
		Convert runner = new Convert(input -> new AudioInfo(10, streamType, 6, 48_000, 1500), (input, output, mode) -> {
			throw new AssertionError("Generic conversion must not run");
		}, (input, output) -> {
			throw new AssertionError("TrueHD conversion must not run");
		}, (input, output) -> {
			throw new AssertionError("DTS core extraction must not run");
		});
		assertThatThrownBy(() -> runner.execute(options(ConversionMode.DTS)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DTS-HD");
	}

	@Test
	void rejectsLpcmConversionBeforeResumingOrDeletingCachedOutput() throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		String muxer = System.getProperty("brts.test.tsmuxer", ProcessUtils.findFullPath("tsMuxeR"));
		assumeTrue(ffmpeg != null && muxer != null && Files.isExecutable(Path.of(muxer)),
				"FFmpeg and tsMuxeR are required; set brts.test.tsmuxer if necessary");
		Path first = temp.resolve("first.wav");
		Path second = temp.resolve("second.wav");
		for (var fixture : List.of(first, second)) {
			String frequency = fixture.equals(first) ? "440" : "880";
			ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-f", "lavfi", "-i",
					"sine=frequency=" + frequency + ":sample_rate=48000:duration=2", "-ac", "2", "-c:a", "pcm_s16le",
					fixture.toString()), "ffmpeg", "generating LPCM fixture");
		}
		Path meta = temp.resolve("fixture.meta");
		Files.writeString(meta, "MUXOPT --no-pcr-on-video-pid --new-audio-pes\nA_LPCM, \"" + first + "\"\nA_LPCM, \""
				+ second + "\"\n");
		Path input = temp.resolve("fixture.m2ts");
		ProcessUtils.run(List.of(muxer, meta.toString(), input.toString()), "tsMuxeR", "muxing LPCM fixture");
		Path output = temp.resolve("converted.ac3");
		Path metadata = temp.resolve("converted.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--input-pid", "0x1100", "--output",
				output.toString(), "--mode", "AC3_192_KBPS_STEREO", "--metadata-output", metadata.toString(),
				"--resume-generated-output");
		Convert runner = new Convert();
		ProcessUtils.run(
				List.of(ffmpeg, "-v", "error", "-i", input.toString(), "-map", "0:i:0x1100", "-ac", "2", "-ar", "48000",
						"-c:a", "ac3", "-b:a", "192k", "-f", "ac3", output.toString()),
				"ffmpeg", "creating an old cached conversion");
		var old = JsonMapperFactory.get().valueToTree(AudioUtils.probeAudioInfo(output));
		var oldMetadata = (com.fasterxml.jackson.databind.node.ObjectNode) old;
		oldMetadata.put("identityVersion", 1).put("inputRoute", AudioUtils.M2TS_PID_CONVERSION_ROUTE)
				.put("inputPid", 0x1100).put("sourcePath", input.toRealPath().toString())
				.put("sourceSha256", org.brts.common.m2ts.SourceFingerprint.sha256(input))
				.put("outputSha256", org.brts.common.m2ts.SourceFingerprint.sha256(output))
				.put("conversionMode", "AC3_192_KBPS_STEREO");
		oldMetadata.set("sourceAudio",
				JsonMapperFactory.get().valueToTree(AudioUtils.probeM2tsAudioInfo(input, 0x1100)));
		JsonMapperFactory.get().writeValue(metadata.toFile(), oldMetadata);
		byte[] firstOutput = Files.readAllBytes(output);
		byte[] firstMetadata = Files.readAllBytes(metadata);
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThat(Files.readAllBytes(output)).isEqualTo(firstOutput);
		assertThat(Files.readAllBytes(metadata)).isEqualTo(firstMetadata);
		options.inputPid = "4353";
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThat(Files.readAllBytes(output)).isEqualTo(firstOutput);
		options.inputPid = "0x1fff";
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("--input-pid");
		options.inputPid = "0x1100";
		options.mode = ConversionMode.TRUEHD_AC3_CORE;
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("encoding modes only");
	}

	@Test
	void selectsAndResumesExactPidWithoutExternalMuxer() throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is required");
		Path input = temp.resolve("two-audio.m2ts");
		ProcessUtils.run(
				List.of(ffmpeg, "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
						"-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000:duration=1", "-map", "0:a", "-map",
						"1:a", "-ac", "2", "-c:a", "ac3", "-b:a", "128k", "-streamid", "0:4352", "-streamid", "1:4353",
						"-mpegts_m2ts_mode", "1", "-f", "mpegts", input.toString()),
				"ffmpeg", "generating two PIDs");
		Path output = temp.resolve("converted.ac3"), metadata = temp.resolve("converted.json");
		ConvertOptions options = new ConvertOptions();
		new CmdLineParser(options).parseArgument("--input", input.toString(), "--input-pid", "0x1100", "--output",
				output.toString(), "--mode", "AC3_192_KBPS_STEREO", "--metadata-output", metadata.toString(),
				"--resume-generated-output");
		Convert runner = new Convert();
		runner.execute(options);
		byte[] first = Files.readAllBytes(output);
		var firstMetadata = JsonMapperFactory.get().readTree(metadata.toFile());
		assertThat(firstMetadata.path("inputPid").asInt()).isEqualTo(0x1100);
		assertThat(firstMetadata.path("inputRoute").asText()).isEqualTo("m2ts-ffmpeg-pid-inspected-v2");
		runner.execute(options);
		assertThat(Files.readAllBytes(output)).isEqualTo(first);
		options.inputPid = "4353";
		runner.execute(options);
		assertThat(Files.readAllBytes(output)).isNotEqualTo(first);
		assertThat(JsonMapperFactory.get().readTree(metadata.toFile()).path("inputPid").asInt()).isEqualTo(0x1101);
		var stale = (com.fasterxml.jackson.databind.node.ObjectNode) JsonMapperFactory.get()
				.readTree(metadata.toFile());
		stale.put("inputRoute", "m2ts-ffmpeg-pid-v1");
		JsonMapperFactory.get().writeValue(metadata.toFile(), stale);
		runner.execute(options);
		assertThat(JsonMapperFactory.get().readTree(metadata.toFile()).path("inputRoute").asText())
				.isEqualTo("m2ts-ffmpeg-pid-inspected-v2");
	}

}
