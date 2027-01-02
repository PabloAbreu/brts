/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/high/HighBuildJsonCliTest.java' is part of BRTS.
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

package org.brts.cli.high;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.brts.cli.BaseOptions;
import org.brts.cli.FeatureRunner;
import org.brts.cli.LevelDispatcher;
import org.brts.cli.OrchestratorOptions.OutputType;
import org.brts.cli.low.BatchRunCli;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.mkv.SourceMediaInfo;
import org.brts.common.mkv.SourceMediaParser;
import org.brts.common.model.StreamCodingType;
import org.brts.common.validation.DescriptorValidationException;
import org.brts.highlevel.descriptor.HighLevelDiscDescriptor;
import org.brts.highlevel.orchestration.HighLevelOrchestrator;
import org.brts.lowlevel.batch.BatchRunDescriptor;
import org.brts.lowlevel.batch.BatchStep;
import org.brts.middle.api.SimpleTitleBuilder;
import org.brts.middle.orchestration.MiddleLevelOrchestrator;
import org.brts.middle.orchestration.launch.BashDeferredLaunchGenerator;
import org.brts.middle.orchestration.launch.JsonDeferredLaunchGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kohsuke.args4j.CmdLineException;
import org.kohsuke.args4j.Option;

class HighBuildJsonCliTest {

	@TempDir
	Path tempDir;

	private static class CapturingBuild extends HighLevelCli.Build {
		HighLevelCli.BuildOptions captured;

		@Override
		protected void execute(HighLevelCli.BuildOptions opts) {
			captured = opts;
		}
	}

	private Path descriptor(boolean dryRun) throws Exception {
		Path path = tempDir.resolve("movie.json");
		Files.writeString(path, """
				{"templateType":"MOVIE","discTitle":"Test Movie",
				 "mainFeature":{"sourceMkv":"movie.mkv"},"dryRun":%s}
				""".formatted(dryRun));
		return path;
	}

	@Test
	void parsesDefaultBashAndExplicitJson() throws Exception {
		Path descriptor = descriptor(false);
		Path output = tempDir.resolve("output with spaces");
		CapturingBuild bash = new CapturingBuild();
		bash.run(new String[] { "--descriptor", descriptor.toString(), "--output", output.toString(),
				"--no-exit-on-failure" });
		assertThat(bash.captured.outputType).isEqualTo(OutputType.BASH);
		assertThat(bash.captured.outputDir).isEqualTo(output);
		assertThat(bash.captured.descriptor.getTemplateType()).isEqualTo("MOVIE");
		assertThat(bash.captured.getLaunchGenerator(null)).isInstanceOf(BashDeferredLaunchGenerator.class);

		CapturingBuild json = new CapturingBuild();
		json.run(new String[] { "--descriptor", descriptor.toString(), "--output", output.toString(), "--output-type",
				"JSON", "--no-exit-on-failure" });
		assertThat(json.captured.outputType).isEqualTo(OutputType.JSON);
		assertThat(json.captured.outputDir).isEqualTo(output);
		assertThat(json.captured.getLaunchGenerator(null)).isInstanceOf(JsonDeferredLaunchGenerator.class);
	}

	@Test
	void rejectsMissingOutputForDefaultBashAndJsonBeforeExecution() throws Exception {
		Path descriptor = descriptor(false);
		for (String[] extra : List.of(new String[0], new String[] { "--output-type", "JSON" })) {
			CapturingBuild runner = new CapturingBuild();
			List<String> args = new ArrayList<>(List.of("--descriptor", descriptor.toString(), "--no-exit-on-failure"));
			args.addAll(List.of(extra));
			assertThatThrownBy(() -> runner.run(args.toArray(String[]::new)))
					.isInstanceOf(DescriptorValidationException.class).hasMessageContaining("--output is required");
			assertThat(runner.captured).isNull();
		}
	}

	@Test
	void rejectsImmediateWithOrWithoutOutputBeforeExecution() throws Exception {
		Path descriptor = descriptor(false);
		for (boolean withOutput : List.of(false, true)) {
			CapturingBuild runner = new CapturingBuild();
			List<String> args = new ArrayList<>(List.of("--descriptor", descriptor.toString(), "--output-type",
					"IMMEDIATE", "--no-exit-on-failure"));
			if (withOutput) {
				args.addAll(List.of("--output", tempDir.resolve("output").toString()));
			}
			assertThatThrownBy(() -> runner.run(args.toArray(String[]::new)))
					.isInstanceOf(DescriptorValidationException.class)
					.hasMessageContaining("--output-type IMMEDIATE is not supported for high-level builds");
			assertThat(runner.captured).isNull();
		}
	}

	@Test
	void rejectsUnknownOutputTypeAndMissingDescriptor() throws Exception {
		Path descriptor = descriptor(false);
		CapturingBuild invalidType = new CapturingBuild();
		assertThatThrownBy(() -> invalidType.run(new String[] { "--descriptor", descriptor.toString(), "--output",
				tempDir.resolve("output").toString(), "--output-type", "INVALID", "--no-exit-on-failure" }))
				.isInstanceOf(CmdLineException.class);
		assertThat(invalidType.captured).isNull();
		CapturingBuild missingDescriptor = new CapturingBuild();
		assertThatThrownBy(() -> missingDescriptor.run(new String[] { "--output", tempDir.resolve("output").toString(),
				"--output-type", "JSON", "--no-exit-on-failure" })).isInstanceOf(CmdLineException.class)
				.hasMessageContaining("--descriptor");
		assertThat(missingDescriptor.captured).isNull();
	}

	@Test
	void actualCliJsonDryRunWritesOnlyExpandedDescriptor() throws Exception {
		Path output = tempDir.resolve("dry output");
		new HighLevelCli.Build().run(new String[] { "--descriptor", descriptor(true).toString(), "--output",
				output.toString(), "--output-type", "JSON", "--no-exit-on-failure" });
		assertThat(output.resolve("middle-level/disc.json")).isRegularFile();
		assertThat(output.resolve("orchestrate.json")).doesNotExist();
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
	}

	@Test
	void actualCliJsonBuildPublishesFlatBatchAtRoot() throws Exception {
		// An empty MOVIE descriptor exercises the real CLI wiring without parsing media.
		Path input = tempDir.resolve("empty-movie.json");
		Files.writeString(input, """
				{"templateType":"MOVIE","discTitle":"Empty Test Disc"}
				""");
		Path output = tempDir.resolve("cli output");
		new HighLevelCli.Build().run(new String[] { "--descriptor", input.toString(), "--output", output.toString(),
				"--output-type", "JSON", "--no-exit-on-failure" });
		Path rootBatch = output.resolve("orchestrate.json");
		assertThat(rootBatch).isRegularFile().hasSameTextualContentAs(output.resolve("middle-level/orchestrate.json"));
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
		BatchRunDescriptor batch = JsonMapperFactory.get().readValue(rootBatch.toFile(), BatchRunDescriptor.class);
		List<BatchStep> invocations = batch.getSteps().stream().filter(BatchStep::isInvocation).toList();
		assertThat(invocations).extracting(BatchStep::getLevel).containsOnly("low");
		assertThat(invocations).extracting(BatchStep::getCommand).containsExactly("index-write", "mobj-write");
	}

	public static class FakeOptions extends BaseOptions {
		@Option(name = "--descriptor")
		public String descriptor;
		@Option(name = "--input")
		public String input;
		@Option(name = "--output")
		public String output;
	}

	private static class FakeCommand extends FeatureRunner<FakeOptions> {
		private final String name;
		private final List<String> calls;
		private final boolean[] failIndex;

		FakeCommand(String name, List<String> calls, boolean[] failIndex) {
			this.name = name;
			this.calls = calls;
			this.failIndex = failIndex;
		}

		@Override
		public String getCommandName() {
			return name;
		}

		@Override
		public String getDescription() {
			return "Fake batch command";
		}

		@Override
		protected void execute(FakeOptions opts) {
			assertThat(opts.output).isNotBlank();
			assertThat(opts.descriptor != null ? opts.descriptor : opts.input).isNotBlank();
			calls.add(name);
			if (name.equals("index-write") && failIndex[0]) {
				throw new IllegalStateException("simulated index failure");
			}
		}
	}

	@Test
	void generatedFlatBatchCanFailAndResumeThroughCliWithFakeDispatchers() throws Exception {
		Path source = Files.createFile(tempDir.resolve("movie.mkv"));
		Path input = descriptor(false);
		HighLevelDiscDescriptor disc = JsonMapperFactory.get().readValue(input.toFile(), HighLevelDiscDescriptor.class);
		((org.brts.highlevel.descriptor.MovieDiscDescriptor) disc).getMainFeature().setSourceMkv(source.toString());
		SourceMediaParser parser = new SourceMediaParser() {
			@Override
			public SourceMediaInfo parse(Path path) {
				assertThat(path).isEqualTo(source);
				SourceMediaInfo info = new SourceMediaInfo();
				SourceMediaInfo.SourceTrack video = new SourceMediaInfo.SourceTrack();
				video.setTrackNumber(1);
				video.setCodingType(StreamCodingType.H264_AVC);
				info.setTracks(List.of(video));
				info.setDurationMs(1000);
				return info;
			}

			@Override
			public String[] supportedExtensions() {
				return new String[] { "mkv" };
			}
		};
		Path output = tempDir.resolve("generated output");
		var middle = new MiddleLevelOrchestrator(new SimpleTitleBuilder(parser), new JsonDeferredLaunchGenerator());
		new HighLevelOrchestrator(middle).orchestrate(disc, output, HighLevelOrchestrator.OutputFormat.JSON);
		Path rootBatch = output.resolve("orchestrate.json");
		Path middleBatch = output.resolve("middle-level/orchestrate.json");
		assertThat(rootBatch).isRegularFile().hasSameTextualContentAs(middleBatch);
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
		BatchRunDescriptor batch = JsonMapperFactory.get().readValue(rootBatch.toFile(), BatchRunDescriptor.class);
		List<BatchStep> invocations = batch.getSteps().stream().filter(BatchStep::isInvocation).toList();
		assertThat(invocations).extracting(BatchStep::getLevel).containsOnly("low");
		assertThat(invocations).extracting(BatchStep::getCommand).containsExactly("mkv-to-playlist", "index-write",
				"mobj-write");
		assertThat(invocations.getFirst().toCommandTokens()).contains("--descriptor",
				output.resolve("middle-level/descriptors/00001-mkv-descriptor.json").toString());

		List<String> calls = new ArrayList<>();
		boolean[] failIndex = { true };
		LevelDispatcher fake = new LevelDispatcher("low");
		for (String command : List.of("mkv-to-playlist", "index-write", "mobj-write")) {
			fake.register(new FakeCommand(command, calls, failIndex));
		}
		Path stateDir = tempDir.resolve("state");
		BatchRunCli.Run batchRunner = new BatchRunCli.Run(() -> Map.of("low", fake), stateDir);
		assertThatThrownBy(
				() -> batchRunner.run(new String[] { "--descriptor", rootBatch.toString(), "--no-exit-on-failure" }))
				.hasMessageContaining("simulated index failure").hasMessageContaining("--resume");
		assertThat(calls).containsExactly("mkv-to-playlist", "index-write");
		try (var files = Files.list(stateDir)) {
			assertThat(files.toList()).hasSize(1);
		}
		failIndex[0] = false;
		batchRunner.run(new String[] { "--descriptor", rootBatch.toString(), "--resume", "--no-exit-on-failure" });
		assertThat(calls).containsExactly("mkv-to-playlist", "index-write", "index-write", "mobj-write");
		try (var files = Files.list(stateDir)) {
			assertThat(files.toList()).isEmpty();
		}
	}
}
