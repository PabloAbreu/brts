/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/test/java/org/brts/highlevel/orchestration/HighLevelOrchestratorTest.java' is part of BRTS.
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

package org.brts.highlevel.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.mkv.SourceMediaInfo;
import org.brts.common.validation.DescriptorValidator;
import org.brts.highlevel.descriptor.TvSeriesDiscDescriptor;
import org.brts.highlevel.orchestration.HighLevelOrchestrator.OutputFormat;
import org.brts.lowlevel.batch.BatchArgument;
import org.brts.lowlevel.batch.BatchRunDescriptor;
import org.brts.lowlevel.batch.BatchStep;
import org.brts.lowlevel.descriptor.ClipDescriptor;
import org.brts.lowlevel.descriptor.PlaylistDescriptor;
import org.brts.lowlevel.titlemenu.descriptor.BackgroundSource;
import org.brts.middle.api.SimpleTitleBuilder;
import org.brts.middle.descriptor.TitleDescriptor;
import org.brts.middle.orchestration.MiddleLevelOrchestrator;
import org.brts.middle.orchestration.launch.BashDeferredLaunchGenerator;
import org.brts.middle.orchestration.launch.JsonDeferredLaunchGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HighLevelOrchestratorTest {

	@TempDir
	Path tempDir;

	@Test
	void jsonCopiesValidMiddleBatchWithOrderedAbsoluteArguments() throws Exception {
		Path output = tempDir.resolve("orchestration output");
		Files.createDirectories(output);
		Path rootBatch = output.resolve("orchestrate.json");
		Files.writeString(rootBatch, "stale root batch");
		TvSeriesDiscDescriptor descriptor = descriptor();
		SimpleTitleBuilder builder = mockTitleBuilder();
		HighLevelOrchestrator orchestrator = new HighLevelOrchestrator(
				new MiddleLevelOrchestrator(builder, new JsonDeferredLaunchGenerator()));

		orchestrator.orchestrate(descriptor, output, OutputFormat.JSON);

		Path middle = output.resolve("middle-level");
		Path middleBatch = middle.resolve("orchestrate.json");
		assertThat(rootBatch).hasSameBinaryContentAs(middleBatch);
		assertThat(middle.resolve("disc.json")).exists();
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
		assertThat(middle.resolve("orchestrate.sh")).doesNotExist();

		BatchRunDescriptor batch = JsonMapperFactory.get().readValue(rootBatch.toFile(), BatchRunDescriptor.class);
		DescriptorValidator.validateOrThrow(batch, "high-level batch");
		Path descriptors = middle.resolve("descriptors").toAbsolutePath();
		Path disc = output.toAbsolutePath().resolve("Series Disc");
		Path bdmv = disc.resolve("BDMV");
		Path backgroundDir = tempDir.resolve("menu assets").toAbsolutePath();
		assertThat(batch.getSteps()).filteredOn(BatchStep::isInvocation).containsExactly(
				invocation("mkv-to-playlist", "--descriptor", descriptors.resolve("00001-mkv-descriptor.json"),
						"--output", bdmv),
				invocation("mkv-to-playlist", "--descriptor", descriptors.resolve("00002-mkv-descriptor.json"),
						"--output", bdmv),
				invocation("create-title-menu", "--descriptor", descriptors.resolve("title-menu-descriptor.json"),
						"--output", disc, "--base-dir", backgroundDir),
				invocation("index-write", "--input", descriptors.resolve("index.json"), "--output", bdmv),
				invocation("mobj-write", "--input", descriptors.resolve("MovieObject.json"), "--output", bdmv));
	}

	@Test
	void twoArgumentOverloadRetainsBashOutput() throws Exception {
		Path output = tempDir.resolve("bash output");
		HighLevelOrchestrator orchestrator = new HighLevelOrchestrator(
				new MiddleLevelOrchestrator(mockTitleBuilder(), new BashDeferredLaunchGenerator()));

		orchestrator.orchestrate(descriptor(), output);

		Path script = output.resolve("orchestrate.sh");
		assertThat(script).exists();
		assertThat(Files.isExecutable(script)).isTrue();
		assertThat(Files.readString(script)).startsWith("#!/usr/bin/env bash\n").contains("set -euo pipefail",
				"cd middle-level && bash orchestrate.sh && cd ..", "High-level orchestration complete.");
		assertThat(output.resolve("middle-level/orchestrate.sh")).exists();
		assertThat(output.resolve("orchestrate.json")).doesNotExist();
		assertThat(output.resolve("middle-level/orchestrate.json")).doesNotExist();

		Path explicitOutput = tempDir.resolve("explicit bash output");
		HighLevelOrchestrator explicit = new HighLevelOrchestrator(
				new MiddleLevelOrchestrator(mockTitleBuilder(), new BashDeferredLaunchGenerator()));
		explicit.orchestrate(descriptor(), explicitOutput, OutputFormat.BASH);
		assertThat(Files.readString(explicitOutput.resolve("orchestrate.sh"))).isEqualTo(Files.readString(script));
		assertThat(explicitOutput.resolve("middle-level/orchestrate.sh")).exists();
	}

	@Test
	void jsonDryRunDoesNotCopyStaleMiddleBatchOrOverwriteRoot() throws Exception {
		Path output = tempDir.resolve("dry run");
		Path middle = output.resolve("middle-level");
		Files.createDirectories(middle);
		Path staleBatch = middle.resolve("orchestrate.json");
		Files.writeString(staleBatch, "stale middle batch");
		TvSeriesDiscDescriptor descriptor = descriptor();
		descriptor.setDryRun(true);
		MiddleLevelOrchestrator middleOrchestrator = mock(MiddleLevelOrchestrator.class);
		HighLevelOrchestrator orchestrator = new HighLevelOrchestrator(middleOrchestrator);

		orchestrator.orchestrate(descriptor, output, OutputFormat.JSON);

		Path rootBatch = output.resolve("orchestrate.json");
		assertThat(rootBatch).doesNotExist();
		assertThat(middle.resolve("disc.json")).exists();
		assertThat(Files.readString(staleBatch)).isEqualTo("stale middle batch");
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
		Files.writeString(rootBatch, "existing root batch");
		orchestrator.orchestrate(descriptor, output, OutputFormat.JSON);
		assertThat(Files.readString(rootBatch)).isEqualTo("existing root batch");
		verifyNoInteractions(middleOrchestrator);
	}

	@Test
	void jsonPropagatesMiddleOrchestrationFailureWithoutPublishingBatch() throws Exception {
		Path output = tempDir.resolve("failed build");
		Path middleBatch = output.resolve("middle-level/orchestrate.json");
		Files.createDirectories(middleBatch.getParent());
		Files.writeString(middleBatch, "stale middle batch");
		SimpleTitleBuilder builder = mock(SimpleTitleBuilder.class);
		IOException failure = new IOException("middle-level failure");
		doThrow(failure).when(builder).build(any(TitleDescriptor.class));
		HighLevelOrchestrator orchestrator = new HighLevelOrchestrator(
				new MiddleLevelOrchestrator(builder, new JsonDeferredLaunchGenerator()));

		assertThatThrownBy(() -> orchestrator.orchestrate(descriptor(), output, OutputFormat.JSON)).isSameAs(failure);
		assertThat(output.resolve("middle-level/disc.json")).exists();
		assertThat(Files.readString(middleBatch)).isEqualTo("stale middle batch");
		assertThat(output.resolve("orchestrate.json")).doesNotExist();
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
	}

	@Test
	void jsonPropagatesMissingMiddleBatchCopyFailure() throws Exception {
		Path output = tempDir.resolve("missing batch");
		HighLevelOrchestrator orchestrator = new HighLevelOrchestrator(mock(MiddleLevelOrchestrator.class));

		assertThatThrownBy(() -> orchestrator.orchestrate(descriptor(), output, OutputFormat.JSON))
				.isInstanceOf(NoSuchFileException.class).hasMessageContaining("middle-level/orchestrate.json");
		assertThat(output.resolve("orchestrate.json")).doesNotExist();
		assertThat(output.resolve("orchestrate.sh")).doesNotExist();
	}

	private TvSeriesDiscDescriptor descriptor() {
		TvSeriesDiscDescriptor descriptor = new TvSeriesDiscDescriptor();
		descriptor.setTemplateType("TV_SERIES");
		descriptor.setDiscTitle("Series Disc");
		descriptor.setEpisodeFiles(List.of(tempDir.resolve("source videos/episode one.mkv").toString(),
				tempDir.resolve("source videos/episode two.mkv").toString()));
		BackgroundSource background = new BackgroundSource();
		background.setVideoPath(tempDir.resolve("menu assets/background video.mkv").toString());
		descriptor.setMenuBackgroundSource(background);
		return descriptor;
	}

	private SimpleTitleBuilder mockTitleBuilder() throws IOException {
		SimpleTitleBuilder builder = mock(SimpleTitleBuilder.class);
		when(builder.build(any(TitleDescriptor.class))).thenAnswer(invocation -> {
			TitleDescriptor title = invocation.getArgument(0);
			String clipName = String.format("%05d", title.getTitleId());
			ClipDescriptor clip = new ClipDescriptor();
			clip.setClipName(clipName);
			PlaylistDescriptor playlist = new PlaylistDescriptor();
			playlist.setPlaylistName(clipName);
			SourceMediaInfo media = new SourceMediaInfo();
			media.setTracks(List.of());
			return new SimpleTitleBuilder.TitleBuildResult(clip, playlist, media);
		});
		return builder;
	}

	private static BatchStep invocation(String command, String flag1, Path path1, String flag2, Path path2) {
		return BatchStep.invocation("low", command,
				List.of(new BatchArgument(flag1, path1.toString()), new BatchArgument(flag2, path2.toString())));
	}

	private static BatchStep invocation(String command, String flag1, Path path1, String flag2, Path path2,
			String flag3, Path path3) {
		return BatchStep.invocation("low", command, List.of(new BatchArgument(flag1, path1.toString()),
				new BatchArgument(flag2, path2.toString()), new BatchArgument(flag3, path3.toString())));
	}
}
