/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/M2tsShrinkInputResolverTest.java' is part of BRTS.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.model.Timestamp;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class M2tsShrinkInputResolverTest {

	@TempDir
	Path tempDir;

	@Test
	void resolvesPairAndBuildsJoinedPidInventory() throws Exception {
		Path streamDir = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clipDir = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Path m2ts = Files.write(streamDir.resolve("00001.m2ts"), packets(0x1011, 0x1100, 0x1100));
		Path clpi = Files.writeString(clipDir.resolve("00001.clpi"), "fixture");
		M2tsShrinkInputResolver resolver = new M2tsShrinkInputResolver(path -> m2tsInfo(), path -> clipInfo(),
				new M2tsPidPacketCounter());

		var inventory = resolver.resolve(tempDir, "00001");

		assertThat(inventory.m2tsPath()).isEqualTo(m2ts);
		assertThat(inventory.clpiPath()).isEqualTo(clpi);
		assertThat(inventory.sourceBytes()).isEqualTo(3L * 192);
		assertThat(inventory.duration90k()).isEqualTo(900_000);
		assertThat(inventory.track(0x1100).sourcePacketCount()).isEqualTo(2);
	}

	@ParameterizedTest
	@MethodSource("channelCases")
	void discoversOnlyUnambiguousAudioChannels(StreamCodingType type, Integer pmtChannels, Integer layout,
			Integer expected) throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Files.write(streams.resolve("00001.m2ts"), packets(0x1011, 0x1100));
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		M2tsInfo info = m2tsInfo();
		M2tsStreamInfo audio = info.getStreams().get(1);
		audio.setCodingType(type);
		audio.setChannels(pmtChannels);
		ClipInfo clip = clipInfo();
		clip.getStreams().get(1).setCodingType(type);
		clip.getStreams().get(1).setAudioChannelLayout(layout);
		var resolver = new M2tsShrinkInputResolver(path -> info, path -> clip, new M2tsPidPacketCounter());

		var metadata = resolver.discover(tempDir, "00001");

		assertThat(metadata.inventory().track(0x1100).channels()).isEqualTo(expected);
		assertThat(metadata.info().getStreams().get(1).getChannels()).isEqualTo(expected);
	}

	private static Stream<Arguments> channelCases() {
		return Stream.of(
				// The PMT value 5 is full-bandwidth only and may represent either 5.0 or 5.1.
				Arguments.of(StreamCodingType.DOLBY_AC3, 5, 0x06, null),
				Arguments.of(StreamCodingType.DOLBY_AC3, 5, null, null),
				Arguments.of(StreamCodingType.DOLBY_AC3, 2, null, null),
				Arguments.of(StreamCodingType.DOLBY_AC3, 2, 0x03, 2),
				Arguments.of(StreamCodingType.DOLBY_AC3, 1, 0x01, 1),
				Arguments.of(StreamCodingType.DOLBY_AC3, 5, 0x03, null),
				Arguments.of(StreamCodingType.DTS_HD, null, 0x03, 2),
				Arguments.of(StreamCodingType.DTS_HD_MASTER_AUDIO, null, 0x01, 1),
				Arguments.of(StreamCodingType.DTS_HD, null, 0x06, null),
				Arguments.of(StreamCodingType.DTS_HD_MASTER_AUDIO, null, 0x0c, null),
				Arguments.of(StreamCodingType.DTS_HD_MASTER_AUDIO, null, 0x07, null),
				Arguments.of(StreamCodingType.DTS_HD, null, null, null),
				Arguments.of(StreamCodingType.LPCM, 2, null, null), Arguments.of(StreamCodingType.LPCM, 2, 0x06, null));
	}

	@ParameterizedTest
	@MethodSource("lpcmCases")
	void discoversLpcmFromBoundedPes(int assignment, int rateCode, int depthCode, int channels, int rate, int bitrate)
			throws Exception {
		byte[] source = lpcmPackets(0x1100, assignment, rateCode, depthCode);
		var metadata = discoverLpcm(source, null, null, null, null);
		var track = metadata.inventory().track(0x1100);
		assertThat(track.channels()).isEqualTo(channels);
		assertThat(track.sampleRateHz()).isEqualTo(rate);
		assertThat(track.declaredBitrateKbps()).isEqualTo(bitrate);
		assertThat(metadata.info().getStreams().get(1).getBitrateKbps()).isEqualTo(bitrate);
	}

	private static Stream<Arguments> lpcmCases() {
		return Stream.of(Arguments.of(3, 1, 1, 2, 48000, 1536), Arguments.of(3, 4, 3, 2, 96000, 4608),
				Arguments.of(9, 1, 3, 6, 48000, 6912), Arguments.of(9, 4, 1, 6, 96000, 9216),
				Arguments.of(11, 5, 3, 8, 192000, 36864), Arguments.of(11, 1, 1, 8, 48000, 6144));
	}

	@ParameterizedTest
	@MethodSource("unsupportedLpcmCases")
	void unsupportedRetentionFormatsAreUnknownRatherThanMisclassified(int assignment, int depth) throws Exception {
		assertUnknownLpcm(lpcmPackets(0x1100, assignment, 1, depth));
	}

	private static Stream<Arguments> unsupportedLpcmCases() {
		return Stream.of(Arguments.of(1, 1), Arguments.of(4, 1), Arguments.of(5, 1), Arguments.of(6, 1),
				Arguments.of(7, 1), Arguments.of(8, 1), Arguments.of(10, 1), Arguments.of(3, 2), Arguments.of(9, 2),
				Arguments.of(11, 2));
	}

	@Test
	void discoversEachPidRatherThanTheFirstAudioStream() throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		byte[] stereo = lpcmPackets(0x1100, 3, 1, 1);
		byte[] surround = lpcmPackets(0x1101, 11, 4, 3);
		ByteArrayOutputStream interleaved = new ByteArrayOutputStream();
		for (int i = 0; i < Math.max(stereo.length, surround.length); i += 192) {
			if (i < surround.length)
				interleaved.write(surround, i, 192);
			if (i < stereo.length)
				interleaved.write(stereo, i, 192);
		}
		Files.write(streams.resolve("00001.m2ts"), interleaved.toByteArray());
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		M2tsInfo info = m2tsInfo();
		info.getStreams().get(1).setCodingType(StreamCodingType.LPCM);
		M2tsStreamInfo second = new M2tsStreamInfo();
		second.setPid(0x1101);
		second.setCodingType(StreamCodingType.LPCM);
		info.setStreams(List.of(info.getStreams().get(0), info.getStreams().get(1), second));
		ClipInfo clip = clipInfo();
		clip.getStreams().get(1).setCodingType(StreamCodingType.LPCM);
		ClipStream secondClip = new ClipStream();
		secondClip.setPid(0x1101);
		secondClip.setCodingType(StreamCodingType.LPCM);
		secondClip.setAudioChannelLayout(6);
		clip.setStreams(List.of(clip.getStreams().get(0), clip.getStreams().get(1), secondClip));

		var metadata = new M2tsShrinkInputResolver(path -> info, path -> clip, new M2tsPidPacketCounter())
				.discover(tempDir, "00001");
		assertThat(metadata.inventory().track(0x1100).channels()).isEqualTo(2);
		assertThat(metadata.inventory().track(0x1101).channels()).isEqualTo(8);
		assertThat(metadata.inventory().track(0x1101).declaredBitrateKbps()).isEqualTo(18432);
	}

	@Test
	void crossChecksCoarseMetadataWithoutTrustingGuessedBitrate() throws Exception {
		byte[] source = lpcmPackets(0x1100, 9, 1, 1);
		assertThat(discoverLpcm(source, 6, 1, 5, 48000).inventory().track(0x1100).channels()).isEqualTo(6);
		assertThat(discoverLpcm(source, 3, 1, null, null).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 4, null, null).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 1, 2, null).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 1, null, 96000).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 7, 1, null, null).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 2, null, null).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 1, 0, 48000).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(source, 6, 1, 6, -1).inventory().track(0x1100).channels()).isNull();
		assertThat(discoverLpcm(lpcmPackets(0x1100, 3, 1, 1), 3, 1, 1, 48000).inventory().track(0x1100).channels())
				.isNull();
	}

	@Test
	void invalidAndTruncatedPayloadsCannotFallBackToPmtOrClpi() throws Exception {
		for (int[] header : List.of(new int[] { 0, 1, 1 }, new int[] { 3, 2, 1 }, new int[] { 3, 1, 0 })) {
			var track = discoverLpcm(lpcmPackets(0x1100, header[0], header[1], header[2]), 3, 1, 2, 48000).inventory()
					.track(0x1100);
			assertThat(track.channels()).isNull();
			assertThat(track.sampleRateHz()).isNull();
			assertThat(track.declaredBitrateKbps()).isNull();
		}
		byte[] valid = lpcmPackets(0x1100, 3, 1, 1);
		byte[] truncated = Arrays.copyOf(valid, valid.length - 192);
		assertThat(discoverLpcm(truncated, 3, 1, 2, 48000).inventory().track(0x1100).channels()).isNull();
		valid[192 + 7] = (byte) ((valid[192 + 7] & 0xf0) | 7); // continuity error
		assertThat(discoverLpcm(valid, 3, 1, 2, 48000).inventory().track(0x1100).channels()).isNull();
		valid = lpcmPackets(0x1100, 3, 1, 1);
		valid[8 + 14] = (byte) 0xff; // Declared LPCM payload exceeds PES.
		assertThat(discoverLpcm(valid, 3, 1, 2, 48000).inventory().track(0x1100).channels()).isNull();
		valid = lpcmPackets(0x1100, 3, 1, 1);
		valid[5] |= (byte) 0x80; // Transport error indicator.
		assertThat(discoverLpcm(valid, 3, 1, 2, 48000).inventory().track(0x1100).channels()).isNull();
	}

	@Test
	void invalidPmtValuesCannotBeReplacedByPlausiblePayloadMetadata() throws Exception {
		byte[] source = lpcmPackets(0x1100, 3, 1, 1);
		for (Integer[] values : List.of(new Integer[] { 0, 48000 }, new Integer[] { -1, 48000 }, new Integer[] { 2, 0 },
				new Integer[] { 2, -1 })) {
			var metadata = discoverLpcm(source, 3, 1, values[0], values[1]);
			var track = metadata.inventory().track(0x1100);
			assertThat(track.channels()).isNull();
			assertThat(track.sampleRateHz()).isNull();
			assertThat(track.declaredBitrateKbps()).isNull();
			var stream = metadata.info().getStreams().get(1);
			assertThat(stream.getChannels()).isNull();
			assertThat(stream.getSampleRateHz()).isNull();
			assertThat(stream.getBitrateKbps()).isNull();
		}
	}

	@Test
	void rejectsIncorrectLpcmLengthEvenWhenShorterAndAligned() throws Exception {
		byte[] pes = lpcmPes(3, 1, 1);
		pes[14] = 0;
		pes[15] = 4; // Aligned audio length, but most of the PES is unaccounted for.
		assertUnknownLpcm(packetize(0x1100, pes));
		pes[14] = (byte) 0xff;
		assertUnknownLpcm(packetize(0x1100, pes));
	}

	@Test
	void rejectsScrambledOrInvalidTimestampHeaders() throws Exception {
		for (int[] mutation : List.of(new int[] { 6, 0x90 }, new int[] { 7, 0x00 }, new int[] { 7, 0x40 },
				new int[] { 8, 4 }, new int[] { 9, 0x31 }, new int[] { 9, 0x20 }, new int[] { 11, 0 },
				new int[] { 13, 0 })) {
			byte[] pes = lpcmPes(3, 1, 1);
			pes[mutation[0]] = (byte) mutation[1];
			assertUnknownLpcm(packetize(0x1100, pes));
		}
	}

	@Test
	void checksBothTimestampPrefixesAndMarkersAndRejectsDistinctDts() throws Exception {
		byte[] original = lpcmPes(3, 1, 1);
		byte[] pes = new byte[original.length + 5];
		System.arraycopy(original, 0, pes, 0, 14);
		System.arraycopy(original, 14, pes, 19, original.length - 14);
		int length = pes.length - 6;
		pes[4] = (byte) (length >>> 8);
		pes[5] = (byte) length;
		pes[7] = (byte) 0xc0;
		pes[8] = 10;
		pes[9] = 0x31;
		System.arraycopy(new byte[] { 0x11, 0, 1, 0, 1 }, 0, pes, 14, 5);
		assertThat(discoverLpcm(packetize(0x1100, pes), 3, 1, 2, 48000).inventory().track(0x1100).channels())
				.isEqualTo(2);
		for (int[] mutation : List.of(new int[] { 9, 0x21 }, new int[] { 14, 0x21 }, new int[] { 14, 0x10 },
				new int[] { 16, 0 }, new int[] { 18, 0 }, new int[] { 17, 1 })) {
			byte[] invalid = pes.clone();
			invalid[mutation[0]] = (byte) mutation[1];
			assertUnknownLpcm(packetize(0x1100, invalid));
		}
	}

	@Test
	void permitsOnlyFfTransportStuffingAfterBoundedPes() throws Exception {
		byte[] pes = lpcmPes(3, 1, 1);
		byte[] withStuffing = Arrays.copyOf(pes, pes.length + 3);
		Arrays.fill(withStuffing, pes.length, withStuffing.length, (byte) 0xff);
		assertThat(discoverLpcm(packetize(0x1100, withStuffing), 3, 1, 2, 48000).inventory().track(0x1100).channels())
				.isEqualTo(2);
		withStuffing[withStuffing.length - 1] = 0;
		assertUnknownLpcm(packetize(0x1100, withStuffing));
	}

	private void assertUnknownLpcm(byte[] source) throws Exception {
		var metadata = discoverLpcm(source, null, null, null, null);
		var track = metadata.inventory().track(0x1100);
		assertThat(track.channels()).isNull();
		assertThat(track.sampleRateHz()).isNull();
		assertThat(track.declaredBitrateKbps()).isNull();
		var stream = metadata.info().getStreams().get(1);
		assertThat(stream.getChannels()).isNull();
		assertThat(stream.getSampleRateHz()).isNull();
		assertThat(stream.getBitrateKbps()).isNull();
	}

	private M2tsShrinkInputResolver.Metadata discoverLpcm(byte[] source, Integer layout, Integer clipRate,
			Integer pmtChannels, Integer pmtRate) throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Files.write(streams.resolve("00001.m2ts"), source);
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		M2tsInfo info = m2tsInfo();
		M2tsStreamInfo audio = info.getStreams().get(1);
		audio.setCodingType(StreamCodingType.LPCM);
		audio.setChannels(pmtChannels);
		audio.setSampleRateHz(pmtRate);
		audio.setBitrateKbps(123); // A PMT-derived guess is not authoritative.
		ClipInfo clip = clipInfo();
		ClipStream clipAudio = clip.getStreams().get(1);
		clipAudio.setCodingType(StreamCodingType.LPCM);
		clipAudio.setAudioChannelLayout(layout);
		clipAudio.setSampleRate(clipRate);
		return new M2tsShrinkInputResolver(path -> info, path -> clip, new M2tsPidPacketCounter()).discover(tempDir,
				"00001");
	}

	/** One complete PES, packetized across multiple 192-byte M2TS packets. */
	private static byte[] lpcmPackets(int pid, int assignment, int rateCode, int depthCode) {
		return packetize(pid, lpcmPes(assignment, rateCode, depthCode));
	}

	private static byte[] lpcmPes(int assignment, int rateCode, int depthCode) {
		int payloadSize = 2880; // divisible by every supported channel word group
		byte[] pes = new byte[14 + 4 + payloadSize];
		pes[2] = 1;
		pes[3] = (byte) 0xbd;
		int pesLength = pes.length - 6;
		pes[4] = (byte) (pesLength >>> 8);
		pes[5] = (byte) pesLength;
		pes[6] = (byte) 0x80;
		pes[7] = (byte) 0x80;
		pes[8] = 5;
		System.arraycopy(new byte[] { 0x21, 0, 1, 0, 1 }, 0, pes, 9, 5); // PTS = 0.
		pes[14] = (byte) (payloadSize >>> 8);
		pes[15] = (byte) payloadSize;
		pes[16] = (byte) (assignment << 4 | rateCode);
		pes[17] = (byte) (depthCode << 6);
		return pes;
	}

	private static byte[] packetize(int pid, byte[] pes) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (int offset = 0, cc = 0; offset < pes.length; cc++) {
			int count = Math.min(184, pes.length - offset);
			byte[] packet = new byte[192];
			Arrays.fill(packet, (byte) 0xff);
			packet[4] = 0x47;
			packet[5] = (byte) ((offset == 0 ? 0x40 : 0) | pid >>> 8);
			packet[6] = (byte) pid;
			int start = 8;
			if (count < 184) {
				packet[7] = (byte) (0x30 | (cc & 15));
				packet[8] = (byte) (183 - count);
				if (183 - count > 0)
					packet[9] = 0;
				start = 192 - count;
			} else {
				packet[7] = (byte) (0x10 | (cc & 15));
			}
			System.arraycopy(pes, offset, packet, start, count);
			out.writeBytes(packet);
			offset += count;
		}
		return out.toByteArray();
	}

	@Test
	void actualAc3PmtFiveFullBandwidthChannelsDoesNotBecomeStereoInventory() throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		byte[] pat = section("00b00d0001c100000001e10000000000");
		byte[] pmt = section("02b0180001c10000f100f00081f100f006810406480e0000000000");
		byte[] source = new byte[384];
		System.arraycopy(psiPacket(0, pat), 0, source, 0, 192);
		System.arraycopy(psiPacket(0x100, pmt), 0, source, 192, 192);
		Path m2ts = Files.write(streams.resolve("00001.m2ts"), source);
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		assertThat(new M2tsParser().parse(m2ts).getStreams()).singleElement().extracting(M2tsStreamInfo::getChannels)
				.isEqualTo(5);
		ClipInfo clip = clipInfo();
		ClipStream audio = clip.getStreams().get(1);
		audio.setAudioChannelLayout(0x06);
		clip.setStreams(List.of(audio));
		var resolver = new M2tsShrinkInputResolver(new M2tsParser()::parse, path -> clip, new M2tsPidPacketCounter());

		var inventory = resolver.resolve(tempDir, "00001");

		assertThat(inventory.track(0x1100).channels()).isNull();
		assertThat(inventory.track(0x1100).declaredBitrateKbps()).isEqualTo(640);
	}

	private static byte[] section(String hex) {
		byte[] data = HexFormat.of().parseHex(hex);
		int crc = 0xffffffff;
		for (int i = 0; i < data.length - 4; i++) {
			crc ^= (data[i] & 0xff) << 24;
			for (int bit = 0; bit < 8; bit++)
				crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
		}
		for (int i = 0; i < 4; i++)
			data[data.length - 4 + i] = (byte) (crc >>> (24 - 8 * i));
		return data;
	}

	private static byte[] psiPacket(int pid, byte[] section) {
		byte[] packet = new byte[192];
		Arrays.fill(packet, (byte) 0xff);
		Arrays.fill(packet, 0, 4, (byte) 0);
		packet[4] = 0x47;
		packet[5] = (byte) (0x40 | (pid >>> 8));
		packet[6] = (byte) pid;
		packet[7] = 0x10;
		packet[8] = 0;
		System.arraycopy(section, 0, packet, 9, section.length);
		return packet;
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void discoveryExposesClpiPreservationEligibility(boolean atcDelta) throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Files.write(streams.resolve("00001.m2ts"), packets(0x1011, 0x1100));
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		ClipInfo clip = clipInfo();
		clip.setApplicationType(
				atcDelta ? ClipInfo.APPLICATION_TYPE_MOVIE : ClipInfo.APPLICATION_TYPE_TIME_BASED_SLIDESHOW);
		clip.setAtcDelta(atcDelta);
		var resolver = new M2tsShrinkInputResolver(path -> m2tsInfo(), path -> clip, new M2tsPidPacketCounter());

		var metadata = resolver.discover(tempDir, "00001");

		assertThat(metadata.applicationType()).isEqualTo(clip.getApplicationType());
		assertThat(metadata.atcDelta()).isEqualTo(atcDelta);
		assertThat(metadata.inventory().tracks()).hasSize(2);
	}

	@Test
	void rejectsInvalidIdentifierMissingMateAndMetadataMismatch() throws Exception {
		var resolver = new M2tsShrinkInputResolver(path -> m2tsInfo(), path -> clipInfo(), new M2tsPidPacketCounter());
		assertThatThrownBy(() -> resolver.resolve(tempDir, "1001")).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("five digits");

		Path streamDir = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clipDir = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Files.write(streamDir.resolve("00001.m2ts"), packets(0x1011, 0x1100));
		Files.writeString(clipDir.resolve("00001.clpi"), "fixture");
		var mismatch = new M2tsShrinkInputResolver(path -> m2tsInfo(), path -> {
			ClipInfo clip = clipInfo();
			clip.getStreams().getFirst().setCodingType(StreamCodingType.DTS);
			return clip;
		}, new M2tsPidPacketCounter());
		assertThatThrownBy(() -> mismatch.resolve(tempDir, "00001")).isInstanceOf(IOException.class)
				.hasMessageContaining("coding type mismatch");
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(longs = { 0 })
	void discoversMenuOnlyClipWithoutPositiveDuration(Long duration) throws Exception {
		Path streams = Files.createDirectories(tempDir.resolve("BDMV/STREAM"));
		Path clips = Files.createDirectories(tempDir.resolve("BDMV/CLIPINF"));
		Files.write(streams.resolve("00001.m2ts"), packets(0x1400));
		Files.writeString(clips.resolve("00001.clpi"), "fixture");
		M2tsInfo info = new M2tsInfo();
		M2tsStreamInfo menu = new M2tsStreamInfo();
		menu.setPid(0x1400);
		menu.setCodingType(StreamCodingType.INTERACTIVE_GRAPHICS);
		info.setStreams(List.of(menu));
		ClipInfo clip = new ClipInfo();
		clip.setDuration(duration == null ? null : Timestamp.ofTicks(duration));
		ClipStream clipMenu = new ClipStream();
		clipMenu.setPid(0x1400);
		clipMenu.setCodingType(StreamCodingType.INTERACTIVE_GRAPHICS);
		clip.setStreams(List.of(clipMenu));
		var resolver = new M2tsShrinkInputResolver(path -> info, path -> clip, new M2tsPidPacketCounter());

		var metadata = resolver.discover(tempDir, "00001");

		assertThat(metadata.inventory().duration90k()).isEqualTo(duration == null ? 0 : duration);
		assertThat(metadata.inventory().tracks()).extracting(M2tsShrinkInventory.Track::codingType)
				.containsExactly(StreamCodingType.INTERACTIVE_GRAPHICS);
	}

	private static M2tsInfo m2tsInfo() {
		M2tsInfo info = new M2tsInfo();
		M2tsStreamInfo video = new M2tsStreamInfo();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H264_AVC);
		M2tsStreamInfo audio = new M2tsStreamInfo();
		audio.setPid(0x1100);
		audio.setCodingType(StreamCodingType.DOLBY_AC3);
		info.setStreams(List.of(video, audio));
		return info;
	}

	private static ClipInfo clipInfo() {
		ClipInfo info = new ClipInfo();
		info.setDuration(Timestamp.ofTicks(900_000));
		ClipStream video = new ClipStream();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H264_AVC);
		ClipStream audio = new ClipStream();
		audio.setPid(0x1100);
		audio.setCodingType(StreamCodingType.DOLBY_AC3);
		info.setStreams(List.of(video, audio));
		return info;
	}

	private static byte[] packets(int... pids) {
		byte[] bytes = new byte[pids.length * 192];
		for (int i = 0; i < pids.length; i++) {
			int offset = i * 192;
			bytes[offset + 4] = 0x47;
			bytes[offset + 5] = (byte) ((pids[i] >> 8) & 0x1F);
			bytes[offset + 6] = (byte) pids[i];
		}
		return bytes;
	}
}
