/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-middle-level/src/test/java/org/brts/middle/orchestration/MiddleLevelOrchestratorTest.java' is part of BRTS.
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

package org.brts.middle.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.menu.TextStyle;
import org.brts.common.mkv.SourceMediaInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.composition.ImageReference;
import org.brts.lowlevel.descriptor.ClipDescriptor;
import org.brts.lowlevel.descriptor.PlaylistDescriptor;
import org.brts.lowlevel.mkv.MkvToPlaylistDescriptor;
import org.brts.lowlevel.model.bdmv.MovieObjects;
import org.brts.lowlevel.pgs.PgsRenderConfig;
import org.brts.lowlevel.popupmenu.PopupMenuConfig;
import org.brts.lowlevel.popupmenu.PopupMenuConfig.BackgroundLayer;
import org.brts.lowlevel.popupmenu.PopupMenuConfig.BackgroundLayout;
import org.brts.lowlevel.popupmenu.PopupMenuConfig.BackgroundLayoutMode;
import org.brts.lowlevel.popupmenu.PopupMenuConfig.PageBackgrounds;
import org.brts.middle.api.SimpleTitleBuilder;
import org.brts.middle.descriptor.DiscDescriptor;
import org.brts.middle.descriptor.PopupMenuMode;
import org.brts.middle.descriptor.TitleDescriptor;
import org.brts.middle.orchestration.launch.BashDeferredLaunchGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

class MiddleLevelOrchestratorTest {

	@TempDir
	Path tempDir;

	private SimpleTitleBuilder titleBuilder;
	private MiddleLevelOrchestrator orchestrator;
	private ObjectMapper mapper;

	@BeforeEach
	void setUp() {
		titleBuilder = mock(SimpleTitleBuilder.class);
		orchestrator = new MiddleLevelOrchestrator(titleBuilder, new BashDeferredLaunchGenerator());
		mapper = JsonMapperFactory.get();
	}

	private SimpleTitleBuilder.TitleBuildResult createMockTitleResult(String clipName, int audioTracksCount,
			int subtitleTracksCount) {
		ClipDescriptor clipDescriptor = new ClipDescriptor();
		clipDescriptor.setClipName(clipName);
		PlaylistDescriptor playlistDescriptor = new PlaylistDescriptor();
		playlistDescriptor.setPlaylistName(clipName);

		SourceMediaInfo mediaInfo = new SourceMediaInfo();
		var trackList = new ArrayList<SourceMediaInfo.SourceTrack>();
		for (int i = 0; i < audioTracksCount; i++) {
			SourceMediaInfo.SourceTrack track = new SourceMediaInfo.SourceTrack();
			track.setTrackNumber(i + 1);
			track.setLanguage("eng");
			track.setCodingType(StreamCodingType.DOLBY_AC3);
			trackList.add(track);
		}
		for (int i = 0; i < subtitleTracksCount; i++) {
			SourceMediaInfo.SourceTrack track = new SourceMediaInfo.SourceTrack();
			track.setTrackNumber(audioTracksCount + i + 1);
			track.setLanguage("eng");
			track.setCodingType(StreamCodingType.PRESENTATION_GRAPHICS);
			trackList.add(track);
		}
		mediaInfo.setTracks(trackList);

		return new SimpleTitleBuilder.TitleBuildResult(clipDescriptor, playlistDescriptor, mediaInfo);
	}

	@Test
	void orchestrate_assignsDistinctPlaylistNamesMatchingClipsAndNavigation() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenAnswer(invocation -> {
			TitleDescriptor title = invocation.getArgument(0);
			return createMockTitleResult(String.format("%05d", title.getTitleId()), 1, 0);
		});

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());
		List<TitleDescriptor> titles = new ArrayList<>();
		for (int titleId = 1; titleId <= 5; titleId++) {
			TitleDescriptor title = new TitleDescriptor();
			title.setTitleId(titleId);
			title.setSourceMkv("/media/episode-" + titleId + ".mkv");
			titles.add(title);
		}
		disc.setTitles(titles);

		orchestrator.orchestrate(disc, tempDir);

		MovieObjects movieObjects = mapper.readValue(tempDir.resolve("descriptors/MovieObject.json").toFile(),
				MovieObjects.class);
		List<String> playlistNames = new ArrayList<>();
		for (int titleId = 1; titleId <= 5; titleId++) {
			String clipName = String.format("%05d", titleId);
			MkvToPlaylistDescriptor descriptor = mapper.readValue(
					tempDir.resolve("descriptors/" + clipName + "-mkv-descriptor.json").toFile(),
					MkvToPlaylistDescriptor.class);
			assertThat(descriptor.getClipName()).isEqualTo(clipName);
			assertThat(descriptor.getPlaylistName()).isEqualTo(clipName);
			assertThat(movieObjects.getMovieObjects().get(titleId - 1).getNavigationCommands().get(0).getOperand1())
					.isEqualTo(Integer.parseInt(descriptor.getPlaylistName()));
			playlistNames.add(descriptor.getPlaylistName());
		}
		assertThat(playlistNames).containsExactly("00001", "00002", "00003", "00004", "00005");
	}

	@Test
	void orchestrate_propagatesPgsConfigToMkvDescriptors() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenReturn(createMockTitleResult("00001", 1, 1));

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());

		PgsRenderConfig pgsConfig = new PgsRenderConfig();
		pgsConfig.setFontName("Ubuntu");
		pgsConfig.setFontSize(54);
		pgsConfig.setFontColor(0xFFFFCC00);
		disc.setPgsConfig(pgsConfig);

		TitleDescriptor title = new TitleDescriptor();
		title.setTitleId(1);
		title.setSourceMkv("/path/to/video.mkv");
		disc.setTitles(List.of(title));

		orchestrator.orchestrate(disc, tempDir);

		Path mkvDescFile = tempDir.resolve("descriptors").resolve("00001-mkv-descriptor.json");
		assertThat(Files.exists(mkvDescFile)).isTrue();

		MkvToPlaylistDescriptor descriptor = mapper.readValue(mkvDescFile.toFile(), MkvToPlaylistDescriptor.class);
		assertThat(descriptor.getPgsConfig()).isNotNull();
		assertThat(descriptor.getPgsConfig().getFontName()).isEqualTo("Ubuntu");
		assertThat(descriptor.getPgsConfig().getFontSize()).isEqualTo(54);
		assertThat(descriptor.getPgsConfig().getFontColor()).isEqualTo(0xFFFFCC00);
	}

	@Test
	void orchestrate_propagatesPopupMenuConfigToMkvDescriptors() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenReturn(createMockTitleResult("00001", 2, 2));

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());

		PopupMenuConfig popupConfig = new PopupMenuConfig();
		popupConfig.setLayout(PopupMenuConfig.Layout.HORIZONTAL_BOTTOM);
		popupConfig.setScreenWidth(1920);
		popupConfig.setScreenHeight(1080);
		ImageReference backgroundSource = new ImageReference();
		backgroundSource.setSourcePath("menu-background.png");
		BackgroundLayout backgroundLayout = new BackgroundLayout();
		backgroundLayout.setMode(BackgroundLayoutMode.FULL_WIDTH_BOTTOM);
		backgroundLayout.setHeight(200);
		BackgroundLayer backgroundLayer = new BackgroundLayer();
		backgroundLayer.setSource(backgroundSource);
		backgroundLayer.setLayout(backgroundLayout);
		PageBackgrounds backgrounds = new PageBackgrounds();
		backgrounds.setShared(List.of(backgroundLayer));
		popupConfig.setBackgrounds(backgrounds);
		TextStyle menuTextStyle = new TextStyle();
		menuTextStyle.setFontName("DejaVu Sans");
		menuTextStyle.setFontSize(28);
		popupConfig.setStyle(menuTextStyle);
		disc.setPopupMenu(popupConfig);

		TitleDescriptor title = new TitleDescriptor();
		title.setTitleId(1);
		title.setSourceMkv("/path/to/video.mkv");
		disc.setTitles(List.of(title));

		orchestrator.orchestrate(disc, tempDir);

		Path mkvDescFile = tempDir.resolve("descriptors").resolve("00001-mkv-descriptor.json");
		assertThat(Files.exists(mkvDescFile)).isTrue();

		MkvToPlaylistDescriptor descriptor = mapper.readValue(mkvDescFile.toFile(), MkvToPlaylistDescriptor.class);
		assertThat(descriptor.getPopupMenu()).isNotNull();
		assertThat(descriptor.getPopupMenu().getOutputClipName()).isEqualTo("00501");
		assertThat(descriptor.getPopupMenu().getLayout()).isEqualTo(PopupMenuConfig.Layout.HORIZONTAL_BOTTOM);
		assertThat(descriptor.getPopupMenu().getScreenWidth()).isEqualTo(1920);
		assertThat(descriptor.getPopupMenu().getScreenHeight()).isEqualTo(1080);
		assertThat(descriptor.getPopupMenu().getBackgrounds().getShared()).singleElement().satisfies(layer -> {
			assertThat(layer.getSource().getSourcePath()).isEqualTo("menu-background.png");
			assertThat(layer.getLayout().getMode()).isEqualTo(BackgroundLayoutMode.FULL_WIDTH_BOTTOM);
			assertThat(layer.getLayout().getHeight()).isEqualTo(200);
		});
		assertThat(descriptor.getPopupMenu().getStyle()).isNotNull();
		assertThat(descriptor.getPopupMenu().getStyle().getFontName()).isEqualTo("DejaVu Sans");
		assertThat(descriptor.getPopupMenu().getStyle().getFontSize()).isEqualTo(28);
	}

	@Test
	void orchestrate_populatesPopupTitleChoicesAndCurrentTitlePerClip() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenAnswer(invocation -> {
			TitleDescriptor title = invocation.getArgument(0);
			return createMockTitleResult(String.format("%05d", title.getTitleId()), 2, 2);
		});

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());
		disc.setPopupMenu(new PopupMenuConfig());

		TitleDescriptor first = new TitleDescriptor();
		first.setTitleId(1);
		first.setDisplayName("Opening Episode");
		first.setSourceMkv("/media/opening.mkv");
		TitleDescriptor second = new TitleDescriptor();
		second.setTitleId(2);
		second.setSourceMkv("/media/finale.mkv");
		disc.setTitles(List.of(first, second));

		orchestrator.orchestrate(disc, tempDir);

		MkvToPlaylistDescriptor firstDescriptor = mapper.readValue(
				tempDir.resolve("descriptors/00001-mkv-descriptor.json").toFile(), MkvToPlaylistDescriptor.class);
		MkvToPlaylistDescriptor secondDescriptor = mapper.readValue(
				tempDir.resolve("descriptors/00002-mkv-descriptor.json").toFile(), MkvToPlaylistDescriptor.class);

		assertThat(firstDescriptor.getPopupMenu().getTitles()).extracting(PopupMenuConfig.TitleEntry::getDisplayName)
				.containsExactly("Opening Episode", "finale");
		assertThat(firstDescriptor.getPopupMenu().getTitles()).extracting(PopupMenuConfig.TitleEntry::getTitleNumber)
				.containsExactly(1, 2);
		assertThat(firstDescriptor.getPopupMenu().getCurrentTitleNumber()).isEqualTo(1);
		assertThat(secondDescriptor.getPopupMenu().getCurrentTitleNumber()).isEqualTo(2);
	}

	@Test
	void orchestrate_stylePrecedence_popupMenuOverridesPopupStyleAndGlobalStyle() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenReturn(createMockTitleResult("00001", 2, 1));

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());

		TextStyle globalStyle = new TextStyle();
		globalStyle.setFontName("GlobalFont");
		globalStyle.setFontSize(20);
		globalStyle.setNormalColor("#111111");
		disc.setStyle(globalStyle);

		TextStyle popupStyle = new TextStyle();
		popupStyle.setFontSize(30);
		popupStyle.setNormalColor("#222222");
		disc.setPopupStyle(popupStyle);

		PopupMenuConfig popupConfig = new PopupMenuConfig();
		TextStyle popupMenuStyle = new TextStyle();
		popupMenuStyle.setNormalColor("#333333");
		popupConfig.setStyle(popupMenuStyle);
		disc.setPopupMenu(popupConfig);

		TitleDescriptor title = new TitleDescriptor();
		title.setTitleId(1);
		title.setSourceMkv("/path/to/video.mkv");
		disc.setTitles(List.of(title));

		orchestrator.orchestrate(disc, tempDir);

		Path mkvDescFile = tempDir.resolve("descriptors").resolve("00001-mkv-descriptor.json");
		MkvToPlaylistDescriptor descriptor = mapper.readValue(mkvDescFile.toFile(), MkvToPlaylistDescriptor.class);

		assertThat(descriptor.getPopupMenu()).isNotNull();
		TextStyle resolvedStyle = descriptor.getPopupMenu().getStyle();
		assertThat(resolvedStyle).isNotNull();
		// fontName inherited from globalStyle, fontSize from popupStyle, normalColor from popupMenu.style
		assertThat(resolvedStyle.getFontName()).isEqualTo("GlobalFont");
		assertThat(resolvedStyle.getFontSize()).isEqualTo(30);
		assertThat(resolvedStyle.getNormalColor()).isEqualTo("#333333");
	}

	@Test
	void orchestrate_whenPopupMenuForcedFalse_noPopupMenuInMkvDescriptor() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenReturn(createMockTitleResult("00001", 2, 2));

		DiscDescriptor disc = new DiscDescriptor();
		disc.setDiscName("TestDisc");
		disc.setOutputFolder(tempDir.toString());

		PopupMenuConfig popupConfig = new PopupMenuConfig();
		disc.setPopupMenu(popupConfig);

		TitleDescriptor title = new TitleDescriptor();
		title.setTitleId(1);
		title.setSourceMkv("/path/to/video.mkv");
		title.setPopupMenu(PopupMenuMode.FALSE);
		disc.setTitles(List.of(title));

		orchestrator.orchestrate(disc, tempDir);

		Path mkvDescFile = tempDir.resolve("descriptors").resolve("00001-mkv-descriptor.json");
		MkvToPlaylistDescriptor descriptor = mapper.readValue(mkvDescFile.toFile(), MkvToPlaylistDescriptor.class);
		assertThat(descriptor.getPopupMenu()).isNull();
	}

	@Test
	void orchestrate_exampleDiscDescriptorWithPopupBackgrounds_loadsAndOrchestratesSuccessfully() throws IOException {
		when(titleBuilder.build(any(TitleDescriptor.class))).thenAnswer(invocation -> {
			TitleDescriptor t = invocation.getArgument(0);
			String clipName = String.format("%05d", t.getTitleId());
			return createMockTitleResult(clipName, 2, 2);
		});

		Path exampleDescriptorPath = Path.of("src/test/resources/disc-descriptor-popup-backgrounds.json");
		DiscDescriptor disc = mapper.readValue(exampleDescriptorPath.toFile(), DiscDescriptor.class);
		disc.setOutputFolder(tempDir.toString());

		orchestrator.orchestrate(disc, tempDir);

		Path mkvDescFile = tempDir.resolve("descriptors").resolve("00001-mkv-descriptor.json");
		assertThat(Files.exists(mkvDescFile)).isTrue();

		MkvToPlaylistDescriptor descriptor = mapper.readValue(mkvDescFile.toFile(), MkvToPlaylistDescriptor.class);
		assertThat(descriptor.getPopupMenu()).isNotNull();
		assertThat(descriptor.getPopupMenu().getOutputClipName()).isEqualTo("00501");
		assertThat(descriptor.getPopupMenu().getLayout()).isEqualTo(PopupMenuConfig.Layout.HORIZONTAL_BOTTOM);
		assertThat(descriptor.getPopupMenu().getBackgrounds()).isNotNull();
		assertThat(descriptor.getPopupMenu().getBackgrounds().getShared()).hasSize(1);
		assertThat(descriptor.getPopupMenu().getBackgrounds().getAudio()).hasSize(1);
		assertThat(descriptor.getPopupMenu().getBackgrounds().getSubtitles()).hasSize(1);

		BackgroundLayer sharedLayer = descriptor.getPopupMenu().getBackgrounds().getShared().get(0);
		assertThat(sharedLayer.getSource().getSyntheticImage().getSrcPath())
				.isEqualTo("assets/styles/sci-fi/popup-menu-banner.svg");
		assertThat(sharedLayer.getLayout().getMode()).isEqualTo(BackgroundLayoutMode.FULL_WIDTH_BOTTOM);
	}
}
