/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/test/java/org/brts/highlevel/shrink/AudioDowngradeRuleResolverTest.java' is part of BRTS.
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

package org.brts.highlevel.shrink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.brts.common.model.StreamCodingType.*;
import static org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO;
import static org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.model.StreamCodingType;
import org.brts.highlevel.shrink.DiscShrinkPlanner.Clip;
import org.brts.highlevel.shrink.DiscShrinkPlanner.Playlist;
import org.brts.highlevel.shrink.DiscShrinkPlanner.Stream;
import org.brts.highlevel.shrink.DiscShrinkPlanner.StreamKind;
import org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion;
import org.brts.lowlevel.shrink.M2tsShrinkInventory.Track;
import org.junit.jupiter.api.Test;

class AudioDowngradeRuleResolverTest {
	private static final String DTS_TARGET = "CORE";
	private static final String AC3_640 = "AC3_5_1";
	private static final String AC3_192 = "AC3_STEREO";

	@Test
	void legacyNullEmptyAndJsonRoundTrip() throws Exception {
		for (String json : List.of("{}", "{\"audioDowngradeRules\":null}", "{\"audioDowngradeRules\":[]}")) {
			assertThat(plan(descriptor(json), audio(0x1100, DTS_HD, "eng", 6, 2000)).audioDownconversions()).isEmpty();
		}
		DiscShrinkDescriptor parsed = descriptor("{\"audioDowngradeRules\":[{\"audioType\":\"dTs-hD\","
				+ "\"languages\":\"ENG\",\"target\":\"CORE\"},{\"audioType\":\"TrueHD\","
				+ "\"languages\":[\"fra\",\"spa\"],\"target\":\"AC3_5_1\"}]}");
		assertThat(parsed.getAudioDowngradeRules().get(0).getLanguages()).containsExactly("ENG");
		assertThat(parsed.getAudioDowngradeRules().get(1).getLanguages()).containsExactly("fra", "spa");
		String serialized = JsonMapperFactory.get().writeValueAsString(parsed);
		assertThat(resolver(descriptor(serialized)).resolve("00001", audio(0x1100, DTS_HD, "Eng", 6, 2000)))
				.isEqualTo(AudioDownconversion.DTS);
	}

	@Test
	void matchesTypesLanguagesAndInventoryMetadata() throws Exception {
		var resolver = resolver(descriptor(
				rules("{\"audioType\":\"dTs-Hd\",\"languages\":[\"ENG\",\"fRa\"]," + "\"target\":\"CORE\"}")));
		for (StreamCodingType type : List.of(DTS_HD, DTS_HD_MASTER_AUDIO)) {
			assertThat(resolver.resolve("00001", audio(0x1100, type, "eNg", null, null)))
					.isEqualTo(AudioDownconversion.DTS);
		}
		for (StreamCodingType type : List.of(DTS, DTS_EXPRESS, DOLBY_TRUEHD)) {
			assertThat(resolver.resolve("00001", audio(0x1100, type, "eng", 6, 1000))).isNull();
		}
		assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, "spa", 6, 1000))).isNull();
		Stream fromTrack = new Stream(new Track(0x1100, DTS_HD_MASTER_AUDIO, "fra", 1500, 42, 8, 48000));
		assertThat(fromTrack.codingType()).isEqualTo(DTS_HD_MASTER_AUDIO);
		assertThat(fromTrack.channels()).isEqualTo(8);
		assertThat(fromTrack.declaredBitrateKbps()).isEqualTo(1500);
		assertThat(resolver.resolve("00001", fromTrack)).isEqualTo(AudioDownconversion.DTS);
		assertThat(new Stream(new Track(0x1200, PRESENTATION_GRAPHICS, "eng", null, 0)).kind())
				.isEqualTo(StreamKind.SUBTITLE);
	}

	@Test
	void wildcardAndExplicitUndMatchUnknownButOtherLanguagesDoNot() throws Exception {
		for (String languages : List.of("null", "\"*\"", "\"AlL\"", "[\"und\"]")) {
			var resolver = resolver(descriptor(rules("{\"languages\":" + languages + ",\"target\":\"CORE\"}")));
			for (String language : new String[] { null, "", "  ", "UND", " und " }) {
				assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, language, null, null)))
						.isEqualTo(AudioDownconversion.DTS);
			}
		}
		var eng = resolver(descriptor(rules("{\"languages\":\"eng\",\"target\":\"CORE\"}")));
		assertThat(eng.resolve("00001", audio(0x1100, DTS_HD, null, 6, 1000))).isNull();
	}

	@Test
	void checksEachExplicitTypeAndDistinguishesCoreDtsFromExpress() throws Exception {
		List<String> names = List.of("DTS", "TrueHD", "E-AC-3", "AC-3", "LPCM");
		List<StreamCodingType> types = List.of(DTS, DOLBY_TRUEHD, DOLBY_AC3_PLUS, DOLBY_AC3, LPCM);
		for (int i = 0; i < names.size(); i++) {
			var resolver = resolver(
					descriptor(rules("{\"audioType\":\"" + names.get(i) + "\",\"target\":\"" + AC3_192 + "\"}")));
			for (StreamCodingType type : types) {
				assertThat(resolver.resolve("00001", audio(0x1100, type, "eng", 6, 640)))
						.isEqualTo(type == types.get(i) ? AC3_192_KBPS_STEREO : null);
			}
			assertThat(resolver.resolve("00001", audio(0x1100, DTS_EXPRESS, "eng", 6, 640))).isNull();
		}
		var wildcard = resolver(descriptor(rules("{\"audioType\":\"all\",\"target\":\"" + AC3_192 + "\"}")));
		assertThat(wildcard.resolve("00001", audio(0x1100, DTS_EXPRESS, "eng", 2, null)))
				.isEqualTo(AC3_192_KBPS_STEREO);
		assertThat(wildcard.resolve("00001", audio(0x1100, LPCM, "eng", 2, null))).isEqualTo(AC3_192_KBPS_STEREO);
		assertThat(wildcard.resolve("00001", audio(0x1100, null, "eng", 2, null))).isNull();
	}

	@Test
	void appliesChannelAndAc3BitrateGatesAndFirstCompatibleFallback() throws Exception {
		var resolver = resolver(descriptor(rules("{\"audioType\":\"DTS-HD\",\"languages\":\"eng\"," + "\"target\":\""
				+ AC3_640 + "\"},{\"languages\":\"eng\",\"target\":\"" + AC3_192 + "\"}")));
		assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, "eng", 6, null))).isEqualTo(AC3_640_KBPS_5_1);
		assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, "eng", 2, null))).isEqualTo(AC3_192_KBPS_STEREO);
		assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, "eng", 1, null))).isNull();
		assertThat(resolver.resolve("00001", audio(0x1100, DTS_HD, "eng", null, null))).isNull();
		var ac3 = resolver(descriptor(rules("{\"target\":\"" + AC3_192 + "\"}")));
		for (Integer bitrate : new Integer[] { null, 0, 192, 191 }) {
			assertThat(ac3.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 6, bitrate))).isNull();
		}
		assertThat(ac3.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 2, 193))).isEqualTo(AC3_192_KBPS_STEREO);
		var high = resolver(descriptor(rules("{\"target\":\"" + AC3_640 + "\"}")));
		assertThat(high.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 8, 1000))).isEqualTo(AC3_640_KBPS_5_1);
		assertThat(high.resolve("00001", audio(0x1100, DOLBY_TRUEHD, "eng", 5, 1000))).isNull();
		assertThat(high.resolve("00001", audio(0x1100, DOLBY_TRUEHD, "eng", 4, 1000))).isNull();
		assertThat(high.resolve("00001", audio(0x1100, DOLBY_TRUEHD, "eng", null, 1000))).isNull();
		assertThat(high.resolve("00001", audio(0x1100, DTS_HD, "eng", 5, 1000))).isNull();
		assertThat(high.resolve("00001", audio(0x1100, DOLBY_TRUEHD, "eng", 6, null))).isEqualTo(AC3_640_KBPS_5_1);
		var impossible = resolver(descriptor(rules("{\"audioType\":\"AC-3\",\"target\":\"CORE\"}")));
		assertThat(impossible.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 6, 1000))).isNull();
	}

	@Test
	void automaticIntentMapsChannelsAndCodecsWithoutUpsampling() throws Exception {
		var auto = resolver(descriptor(rules("{\"target\":\"AC3\"}")));
		for (StreamCodingType type : List.of(LPCM, DTS, DTS_EXPRESS, DTS_HD, DTS_HD_MASTER_AUDIO, DOLBY_AC3,
				DOLBY_AC3_PLUS)) {
			for (Integer channels : new Integer[] { null, 0, 1 }) {
				assertThat(auto.resolve("00001", audio(0x1100, type, "eng", channels, 2000)))
						.as("%s channels=%s", type, channels).isNull();
			}
			for (int channels : new int[] { 2, 3, 4, 5, 6, 8 }) {
				assertThat(auto.resolve("00001", audio(0x1100, type, "eng", channels, 2000)))
						.as("%s channels=%s", type, channels)
						.isEqualTo(channels < 6 ? AC3_192_KBPS_STEREO : AC3_640_KBPS_5_1);
			}
		}
		for (Integer channels : new Integer[] { null, 0, 1, 2, 6, 8 }) {
			for (Integer bitrate : new Integer[] { null, 0, 192, 640, 2000 }) {
				assertThat(auto.resolve("00001", audio(0x1100, DOLBY_TRUEHD, "eng", channels, bitrate)))
						.isEqualTo(AudioDownconversion.TRUEHD_AC3_CORE);
			}
		}
		assertThat(auto.resolve("00001", audio(0x1100, PRESENTATION_GRAPHICS, "eng", 6, 2000))).isNull();
		assertThat(auto.resolve("00001", audio(0x1100, null, "eng", 6, 2000))).isNull();
	}

	@Test
	void explicitProfilesAndAutomaticEncodingApplyBitrateGateToEveryCodec() throws Exception {
		for (StreamCodingType type : List.of(LPCM, DTS, DTS_HD, DOLBY_TRUEHD, DOLBY_AC3, DOLBY_AC3_PLUS)) {
			for (String intent : List.of("AC3_STEREO", "AC3_5_1", "AC3")) {
				// Automatic TrueHD is extraction, tested separately.
				if (type == DOLBY_TRUEHD && intent.equals("AC3")) {
					continue;
				}
				int channels = intent.equals("AC3_STEREO") ? 2 : 6;
				int targetBitrate = channels == 2 ? 192 : 640;
				AudioDownconversion expected = channels == 2 ? AC3_192_KBPS_STEREO : AC3_640_KBPS_5_1;
				var rule = resolver(descriptor(rules("{\"target\":\"" + intent + "\"}")));
				for (int bitrate : new int[] { 0, targetBitrate - 1, targetBitrate }) {
					assertThat(rule.resolve("00001", audio(0x1100, type, "eng", channels, bitrate)))
							.as("%s %s bitrate=%s", type, intent, bitrate).isNull();
				}
				assertThat(rule.resolve("00001", audio(0x1100, type, "eng", channels, targetBitrate + 1)))
						.as("%s %s above target", type, intent).isEqualTo(expected);
				assertThat(rule.resolve("00001", audio(0x1100, type, "eng", channels, null)))
						.as("%s %s unknown bitrate", type, intent).isEqualTo(type == DOLBY_AC3 ? null : expected);
			}
		}
		var auto = resolver(descriptor(rules("{\"target\":\"AC3\"}")));
		for (StreamCodingType type : List.of(LPCM, DTS_HD, DOLBY_AC3, DOLBY_AC3_PLUS)) {
			assertThat(auto.resolve("00001", audio(0x1100, type, "eng", 5, 192))).isNull();
			assertThat(auto.resolve("00001", audio(0x1100, type, "eng", 5, 193))).isEqualTo(AC3_192_KBPS_STEREO);
			assertThat(auto.resolve("00001", audio(0x1100, type, "eng", 5, null)))
					.isEqualTo(type == DOLBY_AC3 ? null : AC3_192_KBPS_STEREO);
		}
		assertThat(auto.resolve("00001", audio(0x1100, LPCM, "eng", 2, 193))).isEqualTo(AC3_192_KBPS_STEREO);
		assertThat(auto.resolve("00001", audio(0x1100, LPCM, "eng", 6, 641))).isEqualTo(AC3_640_KBPS_5_1);
		assertThat(auto.resolve("00001", audio(0x1100, LPCM, "eng", 8, 641))).isEqualTo(AC3_640_KBPS_5_1);
		// Auto does not silently choose stereo when a 5.1 source fails the 640 kbps gate.
		assertThat(auto.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 6, 448))).isNull();
	}

	@Test
	void explicitProfilesRequireSufficientChannelsEvenForTrueHd() throws Exception {
		for (StreamCodingType type : List.of(LPCM, DOLBY_TRUEHD, DOLBY_AC3)) {
			for (String intent : List.of("AC3_STEREO", "AC3_5_1")) {
				int minimum = intent.equals("AC3_STEREO") ? 2 : 6;
				var rule = resolver(descriptor(rules("{\"target\":\"" + intent + "\"}")));
				for (Integer channels : new Integer[] { null, 0, 1, minimum - 1 }) {
					assertThat(rule.resolve("00001", audio(0x1100, type, "eng", channels, 2000)))
							.as("%s %s channels=%s", type, intent, channels).isNull();
				}
				assertThat(rule.resolve("00001", audio(0x1100, type, "eng", minimum, 2000)))
						.isEqualTo(minimum == 2 ? AC3_192_KBPS_STEREO : AC3_640_KBPS_5_1);
			}
		}
	}

	@Test
	void coreIntentIsCodecSpecificAndIndependentOfChannelCountAndBitrate() throws Exception {
		var core = resolver(descriptor(rules("{\"target\":\"CORE\"}")));
		for (StreamCodingType type : List.of(DTS_HD, DTS_HD_MASTER_AUDIO, DOLBY_TRUEHD)) {
			for (Integer channels : new Integer[] { null, 1, 2, 6, 8 }) {
				for (Integer bitrate : new Integer[] { null, 0, 192, 640 }) {
					assertThat(core.resolve("00001", audio(0x1100, type, "eng", channels, bitrate))).isEqualTo(
							type == DOLBY_TRUEHD ? AudioDownconversion.TRUEHD_AC3_CORE : AudioDownconversion.DTS);
				}
			}
		}
		for (StreamCodingType type : List.of(DTS, DTS_EXPRESS, LPCM, DOLBY_AC3, DOLBY_AC3_PLUS,
				PRESENTATION_GRAPHICS)) {
			assertThat(core.resolve("00001", audio(0x1100, type, "eng", 8, 2000))).isNull();
		}
		assertThat(core.resolve("00001", audio(0x1100, null, "eng", 8, 2000))).isNull();
	}

	@Test
	void bitrateFailureFallsThroughOnlyToStructurallyAllowedRules() throws Exception {
		var fallback = resolver(
				descriptor(rules("{\"audioType\":\"LPCM\",\"target\":\"AC3_5_1\"}," + "{\"target\":\"AC3_STEREO\"}")));
		assertThat(fallback.resolve("00001", audio(0x1100, LPCM, "eng", 6, 640))).isEqualTo(AC3_192_KBPS_STEREO);
		assertThat(fallback.resolve("00001", audio(0x1100, LPCM, "eng", 6, 192))).isNull();
		assertThat(fallback.resolve("00001", audio(0x1100, LPCM, "eng", 6, 641))).isEqualTo(AC3_640_KBPS_5_1);
		assertThatThrownBy(() -> resolver(
				descriptor(rules("{\"target\":\"AC3_5_1\"}," + "{\"audioType\":\"LPCM\",\"target\":\"AC3_STEREO\"}"))))
				.hasMessageContaining("audioDowngradeRules[1]").hasMessageContaining("shadowed");
	}

	@Test
	void rejectsStructuralShadowRegardlessOfTargetAndAllowsPartialOverlap() throws Exception {
		for (String earlier : List.of("{\"target\":\"CORE\"}",
				"{\"audioType\":\"dts-hd\",\"languages\":[\"ENG\",\"fra\"],\"target\":\"CORE\"}")) {
			String later = "{\"audioType\":\"DTS-HD\",\"languages\":\"eng\",\"target\":\"" + AC3_192 + "\"}";
			assertThatThrownBy(() -> resolver(descriptor(rules(earlier + "," + later))))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("audioDowngradeRules[0]")
					.hasMessageContaining("audioDowngradeRules[1]").hasMessageContaining("audioType=")
					.hasMessageContaining("languages=").hasMessageContaining("shadowed");
		}
		var partial = resolver(descriptor(rules("{\"audioType\":\"DTS-HD\",\"languages\":[\"eng\",\"fra\"],"
				+ "\"target\":\"CORE\"},{\"audioType\":\"DTS-HD\",\"languages\":[\"fra\",\"spa\"]," + "\"target\":\""
				+ AC3_192 + "\"}")));
		assertThat(partial.resolve("00001", audio(0x1100, DTS_HD, "fra", 6, 1000))).isEqualTo(AudioDownconversion.DTS);
		assertThat(partial.resolve("00001", audio(0x1100, DTS_HD, "spa", 6, 1000))).isEqualTo(AC3_192_KBPS_STEREO);
		// A narrow predicate before a broad one is legal, even if the earlier target cannot apply.
		var fallback = resolver(descriptor(
				rules("{\"audioType\":\"AC-3\",\"target\":\"CORE\"}," + "{\"target\":\"" + AC3_192 + "\"}")));
		assertThat(fallback.resolve("00001", audio(0x1100, DOLBY_AC3, "eng", 2, 320))).isEqualTo(AC3_192_KBPS_STEREO);
	}

	@Test
	void rejectsInvalidRuleValuesWithIndexedFields() throws Exception {
		for (String rule : List.of("null", "{}", "{\"target\":null}", "{\"target\":\"bogus\"}", "{\"target\":\"core\"}",
				"{\"target\":\"DTS\"}", "{\"target\":\"AC3_640_KBPS_5_1\"}", "{\"target\":\"AC3_192_KBPS_STEREO\"}",
				"{\"target\":\"TRUEHD_AC3_CORE\"}", "{\"audioType\":\"DTS Express\",\"target\":\"CORE\"}",
				"{\"languages\":[],\"target\":\"CORE\"}", "{\"languages\":\"en\",\"target\":\"CORE\"}",
				"{\"languages\":[\"*\",\"eng\"],\"target\":\"CORE\"}",
				"{\"languages\":[\"ALL\",\"eng\"],\"target\":\"CORE\"}")) {
			DiscShrinkDescriptor descriptor = descriptor(rules(rule));
			assertThatThrownBy(() -> resolver(descriptor)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("audioDowngradeRules[0]");
		}
		assertThatThrownBy(() -> resolver(descriptor(rules("{\"languages\":[],\"target\":\"CORE\"}"))))
				.hasMessageContaining(".languages");
		assertThatThrownBy(() -> resolver(descriptor(rules("{\"audioType\":\"bad\",\"target\":\"CORE\"}"))))
				.hasMessageContaining(".audioType");
		assertThatThrownBy(() -> resolver(descriptor(rules("{}")))).hasMessageContaining(".target");
		assertThatThrownBy(() -> resolver(
				descriptor(rules("{\"audioType\":\"LPCM\",\"target\":\"AC3\"}," + "{\"target\":\"invalid\"}"))))
				.hasMessageContaining("audioDowngradeRules[1].target");
	}

	@Test
	void plannerResolvesAutomaticLpcmConversionByChannelCount() throws Exception {
		DiscShrinkDescriptor descriptor = descriptor(rules("{\"target\":\"AC3\"}"));
		descriptor.setAudioLanguages(List.of("eng"));
		List<Stream> streams = List.of(audio(0x1100, LPCM, "eng", 2, 1536), audio(0x1101, LPCM, "eng", 6, 4608),
				audio(0x1102, LPCM, "eng", 8, 6144), audio(0x1103, DOLBY_TRUEHD, "eng", null, null),
				audio(0x1104, DTS_HD, "eng", 6, 1500), audio(0x1105, LPCM, "fra", 8, 6144));
		var result = new DiscShrinkPlanner()
				.plan(descriptor, List.of(), List.of(new Clip("00001", 100, streams, false, true)), 0, 100).clips()
				.get("00001");
		assertThat(result.reducible()).isTrue();
		assertThat(result.audioDownconversions()).containsEntry(0x1100,
				org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO)
				.containsEntry(0x1101,
						org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1)
				.containsEntry(0x1102,
						org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1);
		assertThat(result.audioDownconversions()).containsKey(0x1103).containsKey(0x1104).doesNotContainKey(0x1105);
		assertThat(result.retainedAudioPids()).containsExactly(0x1100, 0x1101, 0x1102, 0x1103, 0x1104);
	}

	@Test
	void plansOnlyRetainedAudioAfterOverridesAndSharedClipSelection() throws Exception {
		DiscShrinkDescriptor descriptor = descriptor(rules("{\"target\":\"CORE\"}"));
		descriptor.setAudioLanguages(List.of("fra"));
		var override = new DiscShrinkDescriptor.PlaylistPreferences();
		override.setAudioLanguages(List.of("eng"));
		descriptor.setPlaylists(Map.of("00010", override, "00011", override));
		List<Stream> streams = List.of(audio(0x1100, DTS_HD, "eng", 6, 1000), audio(0x1101, DTS_HD, "fra", 6, 1000),
				audio(0x1102, DTS_HD, null, 6, 1000), new Stream(0x1200, StreamKind.SUBTITLE, "eng", DTS_HD, 6, 1000));
		var planner = new DiscShrinkPlanner();
		var clips = List.of(new Clip("00001", 100, streams, false, true), new Clip("00002", 100, streams, true, true),
				new Clip("00003", 100, streams, false, false));
		var playlists = List.of(new Playlist("00010", List.of("00001", "00002", "00003")),
				new Playlist("00011", List.of("00001", "00002", "00003")));
		var result = planner.plan(descriptor, playlists, clips, 0, 250);
		var selected = result.clips().get("00001");
		assertThat(selected.retainedAudioPids()).containsExactly(0x1100, 0x1102);
		assertThat(selected.audioDownconversions()).containsExactlyInAnyOrderEntriesOf(
				Map.of(0x1100, AudioDownconversion.DTS, 0x1102, AudioDownconversion.DTS));
		assertThatThrownBy(() -> selected.audioDownconversions().put(0x1101, AudioDownconversion.DTS))
				.isInstanceOf(UnsupportedOperationException.class);
		assertThat(result.clips().get("00002").audioDownconversions()).isEmpty();
		assertThat(result.clips().get("00003").audioDownconversions()).isEmpty();
		var different = new DiscShrinkDescriptor.PlaylistPreferences();
		different.setAudioLanguages(List.of("fra"));
		descriptor.setPlaylists(Map.of("00010", override, "00011", different));
		assertThatThrownBy(() -> planner.plan(descriptor, playlists, clips, 0, 250))
				.hasMessageContaining("shared clip 00001");
	}

	@Test
	void absentPlaylistsAndEmptyFilteringAreHandled() throws Exception {
		DiscShrinkDescriptor descriptor = descriptor(rules("{\"target\":\"CORE\"}"));
		descriptor.setAudioLanguages(List.of("jpn"));
		assertThat(plan(descriptor, audio(0x1100, DTS_HD, "eng", 6, 1000)).audioDownconversions()).isEmpty();
		descriptor.setAudioLanguages(null);
		assertThat(plan(descriptor, audio(0x1100, DTS_HD, "eng", 6, 1000)).audioDownconversions()).containsEntry(0x1100,
				AudioDownconversion.DTS);
	}

	@Test
	void programmaticNullsAndLegacyConstructorsAreSafe() throws Exception {
		var descriptor = new DiscShrinkDescriptor();
		var rules = new ArrayList<DiscShrinkDescriptor.AudioDowngradeRule>();
		rules.add(null);
		descriptor.setAudioDowngradeRules(rules);
		assertThatThrownBy(() -> new DiscShrinkPlanner().plan(descriptor, List.of(), List.of(), 0, 1))
				.hasMessageContaining("audioDowngradeRules[0]");
		var rule = new DiscShrinkDescriptor.AudioDowngradeRule();
		rule.setTarget(DTS_TARGET);
		var languages = new ArrayList<String>();
		languages.add(null);
		rule.setLanguages(languages);
		descriptor.setAudioDowngradeRules(List.of(rule));
		assertThatThrownBy(() -> resolver(descriptor)).hasMessageContaining(".languages");
		var oldPlan = new DiscShrinkPlanner.ClipPlan("00001", 1, 1, List.of(), List.of(), List.of(), true, null);
		assertThat(oldPlan.audioDownconversions()).isEmpty();
		assertThat(new Stream(0x1100, StreamKind.AUDIO, "eng").codingType()).isNull();
	}

	private static DiscShrinkDescriptor descriptor(String json) throws Exception {
		return JsonMapperFactory.get().readValue(json, DiscShrinkDescriptor.class);
	}

	private static String rules(String content) {
		return "{\"audioDowngradeRules\":[" + content + "]}";
	}

	private static AudioDowngradeRuleResolver resolver(DiscShrinkDescriptor descriptor) {
		return new AudioDowngradeRuleResolver(descriptor.getAudioDowngradeRules());
	}

	private static Stream audio(int pid, StreamCodingType type, String language, Integer channels, Integer bitrate) {
		return new Stream(pid, StreamKind.AUDIO, language, type, channels, bitrate);
	}

	private static DiscShrinkPlanner.ClipPlan plan(DiscShrinkDescriptor descriptor, Stream stream) {
		return new DiscShrinkPlanner()
				.plan(descriptor, List.of(), List.of(new Clip("00001", 100, List.of(stream), false, true)), 0, 100)
				.clips().get("00001");
	}
}
