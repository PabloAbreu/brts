/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/utils/AudioUtils.java' is part of BRTS.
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

package org.brts.common.utils;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.brts.common.m2ts.BlurayLpcmInspector;
import org.brts.common.m2ts.M2tsExtractor;
import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.model.StreamCodingType;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVInputFormat;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avutil.AVDictionary;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Utilities for probing audio elementary-stream files via FFmpeg.
 */
@Slf4j
public class AudioUtils {
	/** Identity of the inspected M2TS PID conversion route; it is not a timing guarantee. */
	public static final String M2TS_PID_CONVERSION_ROUTE = "m2ts-ffmpeg-pid-inspected-v2";

	/** Blu-ray audio sample rate in hertz: 48 kHz. */
	public static final int SAMPLE_RATE_48000_HZ = 48_000;

	/** Blu-ray audio sample rate in hertz: 96 kHz. */
	public static final int SAMPLE_RATE_96000_HZ = 96_000;

	/** Blu-ray audio sample rate in hertz: 192 kHz. */
	public static final int SAMPLE_RATE_192000_HZ = 192_000;

	/** CLPI {@code audio_sample_rate} code for 48 kHz. */
	public static final int BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ = 0x01;

	/** CLPI {@code audio_sample_rate} code for 96 kHz. */
	public static final int BLURAY_AUDIO_SAMPLE_RATE_CODE_96000_HZ = 0x04;

	/** CLPI {@code audio_sample_rate} code for 192 kHz. */
	public static final int BLURAY_AUDIO_SAMPLE_RATE_CODE_192000_HZ = 0x05;

	/**
	 * Result of probing an audio file.
	 *
	 * <ul>
	 * <li>{@link #durationSeconds} — total duration; {@code -1.0} if it could not be determined.</li>
	 * <li>{@link #streamTypeByte} — ISO 13818-1 / Blu-ray stream_type byte; {@code 0} if the codec is unknown or
	 * unmapped.</li>
	 * <li>{@link #channels} — number of audio channels; {@code 0} if unknown.</li>
	 * <li>{@link #sampleRateHz} — sample rate in Hz; {@code 0} if unknown.</li>
	 * <li>{@link #bitrateKbps} — bitrate in kbps; {@code 0} if unknown.</li>
	 * </ul>
	 */
	public record AudioInfo(double durationSeconds, int streamTypeByte, int channels, int sampleRateHz,
			int bitrateKbps) {
	}

	/** Supported AC-3 output profiles for {@link #convertToAc3(Path, Path, Ac3ConversionMode)}. */
	@RequiredArgsConstructor
	public enum Ac3ConversionMode {
		/** 640 kbps, 48 kHz, six-channel AC-3 output. */
		AC3_640_KBPS_5_1(6, 640),
		/** 192 kbps, 48 kHz, stereo AC-3 output. */
		AC3_192_KBPS_STEREO(2, 192);

		private final int channels;
		private final int bitrateKbps;
	}

	/** Sentinel returned when the probe fails completely. */
	private static final AudioInfo PROBE_FAILED = new AudioInfo(-1.0, 0, 0, 0, 0);

	static record ProbedAudio(AudioInfo info, boolean forcedTrueHd) {
	}

	private record M2tsAudioProbe(AudioInfo info, int codecId, String layout) {
	}

	/**
	 * Validates a conversion that must neither expand channels nor re-encode an already matching AC-3 profile. Unknown
	 * bitrate or sample rate does not establish a profile match. Readable codecs without a mapped Blu-ray stream type
	 * are accepted. This policy is opt-in; the existing conversion methods still permit channel expansion.
	 *
	 * @param sourceInfo probed source information
	 * @param mode       requested AC-3 output profile
	 * @throws IllegalArgumentException if the source has no known channels, requires expansion, or already matches
	 */
	public static void validateAc3Conversion(AudioInfo sourceInfo, Ac3ConversionMode mode) {
		Objects.requireNonNull(mode, "mode");
		illegalArg(sourceInfo == null || sourceInfo.channels() < 1,
				"Source is not a readable audio stream with a known channel count: " + sourceInfo);
		illegalArg(sourceInfo.channels() < mode.channels, "Cannot expand " + sourceInfo.channels()
				+ " source channels to " + mode.channels + " channels for " + mode);
		illegalArg(
				sourceInfo.streamTypeByte() == StreamCodingType.DOLBY_AC3.getCodingTypeByte()
						&& sourceInfo.channels() == mode.channels && sourceInfo.sampleRateHz() == SAMPLE_RATE_48000_HZ
						&& sourceInfo.bitrateKbps() == mode.bitrateKbps,
				"Source already matches the requested AC-3 profile " + mode + ": " + sourceInfo);
	}

	/**
	 * Validates DTS core extraction from a DTS-HD HRA or DTS-HD Master Audio source. Regular DTS is already a core and
	 * is not a valid downgrade target for the audio-convert workflow.
	 *
	 * @param sourceInfo probed source information
	 * @throws IllegalArgumentException if the source is not DTS-HD HRA or DTS-HD Master Audio
	 */
	public static void validateDtsCoreExtraction(AudioInfo sourceInfo) {
		illegalArg(
				sourceInfo == null || (sourceInfo.streamTypeByte() != StreamCodingType.DTS_HD.getCodingTypeByte()
						&& sourceInfo.streamTypeByte() != StreamCodingType.DTS_HD_MASTER_AUDIO.getCodingTypeByte()),
				"DTS core extraction requires a readable DTS-HD HRA or DTS-HD Master Audio source: " + sourceInfo);
	}

	/**
	 * Maps a sample rate in hertz to the Blu-ray {@code audio_sample_rate} code used in CLPI. Unrecognised or absent
	 * sample rates default to the 48 kHz code.
	 *
	 * @param sampleRateHz sample rate in hertz, or {@code null} if unknown
	 * @return the Blu-ray audio sample-rate code
	 */
	public static int sampleRateHzToBlurayAudioSampleRateCode(Integer sampleRateHz) {
		if (sampleRateHz == null)
			return BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ;
		return switch (sampleRateHz) {
		case SAMPLE_RATE_48000_HZ -> BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ;
		case SAMPLE_RATE_96000_HZ -> BLURAY_AUDIO_SAMPLE_RATE_CODE_96000_HZ;
		case SAMPLE_RATE_192000_HZ -> BLURAY_AUDIO_SAMPLE_RATE_CODE_192000_HZ;
		default -> BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ;
		};
	}

	/**
	 * Probes an audio file and returns format/codec information.
	 *
	 * <p>
	 * Uses FFmpeg's {@code avformat_open_input} / {@code avformat_find_stream_info} to inspect the first audio stream
	 * in the file. All fields are filled with best-effort values; absent information is represented as {@code -1.0}
	 * (duration) or {@code 0} (integer fields). If autodetection cannot determine channels or the TrueHD sample rate
	 * for a {@code .thd} file, or if its detected codec is not TrueHD, retries with the raw TrueHD demuxer. A TrueHD
	 * demuxer guess without usable channels and sample rate is treated as a failed probe. This method never throws.
	 *
	 * @param audioPath path to the audio file (elementary stream or container)
	 * @return probed audio info, or a sentinel with {@code durationSeconds=-1.0} and all-zero integer fields on failure
	 */
	public static AudioInfo probeAudioInfo(Path audioPath) {
		return probeAudio(audioPath).info();
	}

	/**
	 * Probes exactly one audio PID in a 192-byte-packet M2TS file. Unknown, duplicate or non-audio PIDs and streams
	 * without a usable channel count and sample rate are rejected.
	 *
	 * @param sourcePath source M2TS file
	 * @param pid        transport PID, from 1 to 0x1ffe
	 * @return the selected stream's audio properties
	 * @throws IOException              if the file cannot be read or probed
	 * @throws IllegalArgumentException if the PID or stream is invalid
	 */
	public static AudioInfo probeM2tsAudioInfo(Path sourcePath, int pid) throws IOException {
		return probeM2tsAudio(sourcePath, pid).info();
	}

	private static M2tsAudioProbe probeM2tsAudio(Path sourcePath, int pid) throws IOException {
		validateM2ts(sourcePath, pid);
		AVFormatContext context = new AVFormatContext(null);
		AVInputFormat format = av_find_input_format("mpegts");
		if (format == null || format.isNull() || avformat_open_input(context, sourcePath.toString(), format, null) < 0)
			throw new IOException("Cannot open M2TS source: " + sourcePath);
		try {
			if (avformat_find_stream_info(context, (AVDictionary) null) < 0)
				throw new IOException("Cannot probe M2TS source: " + sourcePath);
			AVStream selected = null;
			for (int i = 0; i < context.nb_streams(); i++) {
				AVStream stream = context.streams(i);
				if (stream.id() == pid) {
					illegalArg(selected != null, "Duplicate M2TS PID: " + pid);
					selected = stream;
				}
			}
			illegalArg(selected == null || selected.codecpar().codec_type() != AVMEDIA_TYPE_AUDIO,
					"M2TS PID is missing or not audio: " + pid);
			var codec = selected.codecpar();
			int channels = codec.ch_layout().nb_channels();
			int rate = codec.sample_rate();
			illegalArg(channels <= 0 || rate <= 0, "M2TS audio PID has unknown channels or sample rate: " + pid);
			double duration = selected.duration() > 0 ? selected.duration() * av_q2d(selected.time_base())
					: context.duration() > 0 ? context.duration() / 1_000_000.0 : -1.0;
			byte[] layoutBytes = new byte[128];
			int layoutLength = av_channel_layout_describe(codec.ch_layout(), layoutBytes, layoutBytes.length);
			if (layoutLength > 0 && layoutLength <= layoutBytes.length && layoutBytes[layoutLength - 1] == 0)
				layoutLength--;
			String layout = layoutLength < 0 || layoutLength >= layoutBytes.length ? ""
					: new String(layoutBytes, 0, layoutLength, StandardCharsets.UTF_8);
			return new M2tsAudioProbe(
					new AudioInfo(duration, codecIdToStreamTypeByte(codec.codec_id(), codec.profile()), channels, rate,
							codec.bit_rate() > 0 ? (int) (codec.bit_rate() / 1000) : 0),
					codec.codec_id(), layout);
		} finally {
			avformat_close_input(context);
		}
	}

	private static void validateM2ts(Path sourcePath, int pid) throws IOException {
		illegalArg(pid <= 0 || pid >= 0x1fff, "Invalid transport PID: " + pid);
		illegalArg(sourcePath == null || !Files.isRegularFile(sourcePath) || !Files.isReadable(sourcePath),
				"M2TS source is not a readable file: " + sourcePath);
		long size = Files.size(sourcePath);
		illegalArg(size < 192 * 3 || size % 192 != 0, "Source is not a 192-byte-packet M2TS: " + sourcePath);
		try (InputStream input = Files.newInputStream(sourcePath)) {
			byte[] packets = input.readNBytes(192 * 3);
			illegalArg(packets.length != 192 * 3 || packets[4] != 0x47 || packets[196] != 0x47 || packets[388] != 0x47,
					"Source is not a 192-byte-packet M2TS: " + sourcePath);
		}
	}

	private static ProbedAudio probeAudio(Path audioPath) {
		return probeAudio(audioPath, forceTrueHd -> probeAudioInfo(audioPath, forceTrueHd));
	}

	static ProbedAudio probeAudio(Path audioPath, Function<Boolean, AudioInfo> probe) {
		AudioInfo info = probe.apply(false);
		boolean usable = info.channels() > 0
				&& (info.streamTypeByte() != StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte()
						|| info.sampleRateHz() > 0);
		if (!isTrueHdElementaryStream(audioPath)
				|| usable && info.streamTypeByte() == StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte()) {
			return new ProbedAudio(info, false);
		}
		log.debug("probeAudioInfo: retrying '{}' with the raw TrueHD demuxer", audioPath);
		AudioInfo forced = probe.apply(true);
		if (forced.streamTypeByte() != StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte() || forced.channels() <= 0
				|| forced.sampleRateHz() <= 0) {
			return new ProbedAudio(info, false);
		}
		return new ProbedAudio(forced, true);
	}

	private static boolean isTrueHdElementaryStream(Path path) {
		return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".thd");
	}

	private static AudioInfo probeAudioInfo(Path audioPath, boolean requireTrueHd) {
		AVInputFormat inputFormat = null;
		if (requireTrueHd) {
			inputFormat = av_find_input_format("truehd");
			if (inputFormat == null || inputFormat.isNull()) {
				log.debug("probeAudioInfo: raw TrueHD demuxer unavailable for '{}'", audioPath);
				return PROBE_FAILED;
			}
		}
		AVFormatContext fmtCtx = new AVFormatContext(null);
		int ret = avformat_open_input(fmtCtx, audioPath.toString(), inputFormat, null);
		if (ret < 0) {
			log.debug("probeAudioInfo: avformat_open_input failed for '{}': {}", audioPath, ret);
			return PROBE_FAILED;
		}
		try {
			ret = avformat_find_stream_info(fmtCtx, (AVDictionary) null);
			if (ret < 0) {
				log.debug("probeAudioInfo: avformat_find_stream_info failed for '{}': {}", audioPath, ret);
				return PROBE_FAILED;
			}

			for (int i = 0; i < fmtCtx.nb_streams(); i++) {
				AVStream stream = fmtCtx.streams(i);
				if (stream.codecpar().codec_type() == AVMEDIA_TYPE_AUDIO) {
					double duration = -1.0;
					if (stream.duration() > 0) {
						duration = stream.duration() * av_q2d(stream.time_base());
					} else if (fmtCtx.duration() > 0) {
						duration = fmtCtx.duration() / 1_000_000.0;
					}

					int codecId = stream.codecpar().codec_id();
					int streamTypeByte = codecIdToStreamTypeByte(codecId, stream.codecpar().profile());
					int channels = stream.codecpar().ch_layout().nb_channels();
					int sampleRate = stream.codecpar().sample_rate();
					long bitRate = stream.codecpar().bit_rate();
					int bitrateKbps = bitRate > 0 ? (int) (bitRate / 1000) : 0;
					// Selecting the raw demuxer can set codec_id even when no valid TrueHD header was found.
					if ((requireTrueHd && codecId != AV_CODEC_ID_TRUEHD)
							|| (codecId == AV_CODEC_ID_TRUEHD && (channels <= 0 || sampleRate <= 0))) {
						log.debug("probeAudioInfo: TrueHD probe did not identify usable audio in '{}'", audioPath);
						return PROBE_FAILED;
					}

					log.debug("probeAudioInfo: '{}' codecId={} -> streamType=0x{} ch={} sampleRate={} bitrateKbps={}",
							audioPath, codecId, Integer.toHexString(streamTypeByte), channels, sampleRate, bitrateKbps);

					return new AudioInfo(duration, streamTypeByte, channels, sampleRate, bitrateKbps);
				}
			}

			// No audio stream found — try container-level duration as a fallback
			if (requireTrueHd)
				return PROBE_FAILED;
			double duration = fmtCtx.duration() > 0 ? fmtCtx.duration() / 1_000_000.0 : -1.0;
			log.debug("probeAudioInfo: no audio stream found in '{}', container duration={}s", audioPath, duration);
			return new AudioInfo(duration, 0, 0, 0, 0);
		} finally {
			avformat_close_input(fmtCtx);
		}
	}

	/**
	 * Extracts the embedded AC-3 frames from a Blu-ray TrueHD/AC-3 elementary stream without decoding or re-encoding.
	 * The core's original bitrate, sample rate, channel layout and encoded bytes are preserved.
	 *
	 * <p>
	 * The destination must not already exist. The output is first written to a temporary file beside the destination
	 * and published only after the entire mixed stream has been parsed and the core has been probed as usable 48 kHz
	 * AC-3 with known channels and bitrate.
	 *
	 * @param sourcePath      readable Blu-ray TrueHD/AC-3 elementary-stream file
	 * @param destinationPath destination for the raw {@code .ac3} elementary stream; must not exist
	 * @throws IllegalArgumentException if the paths are unusable
	 * @throws IOException              if the stream is malformed, truncated or lacks an AC-3 core, or I/O fails
	 */
	public static void downgradeTrueHdToAc3(Path sourcePath, Path destinationPath) throws IOException {
		downgradeTrueHdToAc3(sourcePath, destinationPath, AudioUtils::probeAudioInfo);
	}

	static void downgradeTrueHdToAc3(Path sourcePath, Path destinationPath, AudioInfoProbe outputProbe)
			throws IOException {
		validatePaths(sourcePath, destinationPath);
		Path temporary = Files.createTempFile(destinationPath.toAbsolutePath().getParent(), ".truehd-to-ac3-", ".ac3");
		try {
			TrueHdAc3Extractor.extract(sourcePath, temporary);
			AudioInfo info = outputProbe.probe(temporary);
			if (info == null || info.streamTypeByte() != StreamCodingType.DOLBY_AC3.getCodingTypeByte()
					|| info.channels() <= 0 || info.sampleRateHz() != SAMPLE_RATE_48000_HZ || info.bitrateKbps() <= 0)
				throw new IOException("Extracted TrueHD AC-3 core is not usable 48 kHz AC-3: " + info);
			Files.move(temporary, destinationPath);
			log.debug("downgradeTrueHdToAc3: extracted '{}' to '{}'", sourcePath, destinationPath);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static String ffmpeg() {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		illegalState(ffmpeg == null, "Cannot find ffmpeg executable on PATH");
		return ffmpeg;
	}

	private static void illegalArg(boolean condition, String message) {
		if (condition)
			throw new IllegalArgumentException(message);
	}

	private static void illegalState(boolean condition, String message) {
		if (condition)
			throw new IllegalStateException(message);
	}

	/**
	 * Extracts the lossy DTS core from a DTS-HD elementary stream without re-encoding. An ordinary DTS stream is also
	 * accepted and copied through the core filter. DTS-HD streams without a usable core cannot be converted.
	 *
	 * <p>
	 * The destination must not already exist. Output is written to a temporary file beside the destination, probed for
	 * a DTS core profile, and published only after FFmpeg exits successfully.
	 *
	 * @param sourcePath      readable DTS or DTS-HD elementary-stream file
	 * @param destinationPath destination for the raw {@code .dts} elementary stream; must not exist
	 * @throws IllegalArgumentException if the paths are unusable or the source is not a readable DTS stream
	 * @throws IllegalStateException    if FFmpeg is unavailable or produces an invalid output
	 * @throws IOException              if process execution or file operations fail
	 */
	public static void reduceToDTSCore(Path sourcePath, Path destinationPath) throws IOException {
		validatePaths(sourcePath, destinationPath);
		AudioInfo sourceInfo = probeAudioInfo(sourcePath);
		validateDtsSource(sourcePath, sourceInfo);
		reduceToDTSCoreUsingProcessRunner(sourcePath, destinationPath, sourceInfo, ffmpeg(), ProcessUtils::run,
				AudioUtils::isDtsCore);
	}

	static void reduceToDTSCoreUsingProcessRunner(Path sourcePath, Path destinationPath, AudioInfo sourceInfo,
			String ffmpeg, ProcessUtils.ProcessRunner processRunner, DtsCoreProbe outputProbe) throws IOException {
		validatePaths(sourcePath, destinationPath);
		validateDtsSource(sourcePath, sourceInfo);

		Path temporary = Files.createTempFile(destinationPath.toAbsolutePath().getParent(), ".dts-core-", ".dts");
		try {
			List<String> command = buildDtsCoreCommand(ffmpeg, sourcePath, temporary);
			processRunner.run(command, "ffmpeg", "extracting DTS core");
			illegalState(!Files.isRegularFile(temporary) || Files.size(temporary) == 0,
					"FFmpeg completed without producing a non-empty DTS core for '" + sourcePath + "'");
			illegalState(!outputProbe.isDtsCore(temporary),
					"FFmpeg output is not a readable DTS core stream: '" + temporary + "'");
			Files.move(temporary, destinationPath);
			log.debug("reduceToDTSCore: extracted '{}' to '{}'", sourcePath, destinationPath);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static void validateDtsSource(Path sourcePath, AudioInfo sourceInfo) {
		illegalArg(
				sourceInfo == null || (sourceInfo.streamTypeByte() != StreamCodingType.DTS.getCodingTypeByte()
						&& sourceInfo.streamTypeByte() != StreamCodingType.DTS_HD.getCodingTypeByte()
						&& sourceInfo.streamTypeByte() != StreamCodingType.DTS_HD_MASTER_AUDIO.getCodingTypeByte()),
				"Source is not a readable DTS or DTS-HD audio stream: '" + sourcePath + "'");
	}

	static List<String> buildDtsCoreCommand(String ffmpeg, Path sourcePath, Path destinationPath) {
		return List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", sourcePath.toString(),
				"-map", "0:a:0", "-vn", "-c:a", "copy", "-bsf:a", "dca_core", "-f", "dts", destinationPath.toString());
	}

	@FunctionalInterface
	interface DtsCoreProbe {
		boolean isDtsCore(Path path);
	}

	private static boolean isDtsCore(Path path) {
		AVFormatContext fmtCtx = new AVFormatContext(null);
		if (avformat_open_input(fmtCtx, path.toString(), null, null) < 0) {
			return false;
		}
		try {
			if (avformat_find_stream_info(fmtCtx, (AVDictionary) null) < 0) {
				return false;
			}
			for (int i = 0; i < fmtCtx.nb_streams(); i++) {
				var codec = fmtCtx.streams(i).codecpar();
				if (codec.codec_type() == AVMEDIA_TYPE_AUDIO) {
					return codec.codec_id() == AV_CODEC_ID_DTS && codec.ch_layout().nb_channels() > 0
							&& isDtsCoreProfile(codec.profile());
				}
			}
			return false;
		} finally {
			avformat_close_input(fmtCtx);
		}
	}

	static boolean isDtsCoreProfile(int profile) {
		return profile == AV_PROFILE_DTS || profile == AV_PROFILE_DTS_ES || profile == AV_PROFILE_DTS_96_24;
	}

	/**
	 * Converts an audio elementary stream to raw AC-3 using the requested output profile. Both profiles use a 48 kHz
	 * sample rate; FFmpeg downmixes or expands the source channel layout to the target channel count as needed.
	 *
	 * <p>
	 * The destination must not already exist. Output is written to a temporary file beside the destination, verified,
	 * and published only after FFmpeg exits successfully.
	 *
	 * @param sourcePath      readable audio elementary-stream file
	 * @param destinationPath destination for the raw {@code .ac3} elementary stream; must not exist
	 * @param mode            requested AC-3 profile
	 * @throws IllegalArgumentException if the paths are unusable or the source is not a readable audio stream
	 * @throws IllegalStateException    if FFmpeg is unavailable or produces an invalid output
	 * @throws IOException              if process execution or file operations fail
	 */
	public static void convertToAc3(Path sourcePath, Path destinationPath, Ac3ConversionMode mode) throws IOException {
		validatePaths(sourcePath, destinationPath);
		Objects.requireNonNull(mode, "mode");
		ProbedAudio probe = probeAudio(sourcePath);
		AudioInfo sourceInfo = probe.info();
		illegalArg(sourceInfo.channels() < 1, "Source is not a readable audio stream: '" + sourcePath + "'");
		convertToAc3UsingProcessRunner(sourcePath, destinationPath, mode, probe.forcedTrueHd(), ffmpeg(),
				ProcessUtils::run, AudioUtils::probeAudioInfo);
	}

	/**
	 * Converts the exact audio PID of an M2TS file to a verified raw AC-3 profile. The source must have known channels
	 * and sample rate; channel expansion is rejected. Blu-ray LPCM is inspected but conversion is rejected because the
	 * AC-3 encoder and resampler delay is not proven or corrected. The destination must not exist and is published only
	 * after the output has been verified and the source fingerprint rechecked. LPCM inspection requires temporary disk
	 * space for the selected stream.
	 *
	 * @param sourcePath      M2TS source
	 * @param pid             exact transport PID
	 * @param destinationPath new raw AC-3 destination
	 * @param mode            target profile
	 * @throws IOException if probing, conversion or publication fails
	 */
	public static void convertM2tsAudioToAc3(Path sourcePath, int pid, Path destinationPath, Ac3ConversionMode mode)
			throws IOException {
		validatePaths(sourcePath, destinationPath);
		String fingerprint = SourceFingerprint.sha256(sourcePath);
		M2tsAudioProbe probe = probeM2tsAudio(sourcePath, pid);
		validateAc3Conversion(probe.info(), mode);
		if (probe.info().streamTypeByte() == StreamCodingType.LPCM.getCodingTypeByte()) {
			if (probe.codecId() != AV_CODEC_ID_PCM_BLURAY)
				throw new IOException("PID " + pid + " is not FFmpeg Blu-ray LPCM");
			inspectLpcmSource(sourcePath, pid, fingerprint, probe);
			rejectUnprovenLpcmConversionTiming();
		}
		Path staged = Files.createTempFile(destinationPath.toAbsolutePath().getParent(), ".audio-pid-", ".ac3");
		try {
			Files.delete(staged);
			convertToAc3UsingProcessRunner(sourcePath, staged, mode, false, pid, ffmpeg(), ProcessUtils::run,
					AudioUtils::probeAudioInfo);
			SourceFingerprint.verify(sourcePath, fingerprint);
			Files.move(staged, destinationPath);
		} finally {
			Files.deleteIfExists(staged);
		}
	}

	/** Rejects LPCM conversion until decoded sample alignment is independently proved, not inferred from PTS. */
	public static void rejectUnprovenLpcmConversionTiming() throws IOException {
		throw new IOException("LPCM-to-AC-3 conversion is disabled: encoder/resampler sample delay is not "
				+ "validated or corrected; matching PTS and duration do not prove sample alignment");
	}

	private static void inspectLpcmSource(Path source, int pid, String fingerprint, M2tsAudioProbe probe)
			throws IOException {
		var info = new M2tsParser().parse(source);
		var matches = info.getStreams() == null ? List.<org.brts.common.m2ts.model.M2tsStreamInfo>of()
				: info.getStreams().stream().filter(stream -> stream.getPid() == pid).toList();
		if (matches.size() != 1 || matches.getFirst().getCodingType() != StreamCodingType.LPCM
				|| matches.getFirst().getStreamTypeByte() != 0x80)
			throw new IOException("PMT does not identify exactly one LPCM PID " + pid + " in " + source);
		Path directory = Files.createTempDirectory("brts-lpcm-inspect-");
		try {
			var manifest = new M2tsExtractor().extractTiming(source, info, directory, Set.of(pid), fingerprint);
			var timing = manifest.streams().getFirst();
			var inspection = BlurayLpcmInspector.inspect(directory.resolve(timing.fileName()), timing);
			validateLpcmFormat(pid, inspection.format(), probe.info(), probe.layout());
		} finally {
			try (var paths = Files.walk(directory)) {
				for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
					Files.deleteIfExists(path);
			}
		}
	}

	static void validateLpcmFormat(int pid, BlurayLpcmInspector.Format format, AudioInfo info, String layout)
			throws IOException {
		String expected = switch (format.layout()) {
		case STEREO -> "stereo";
		case FIVE_ONE -> "5.1(side)";
		case SEVEN_ONE -> "7.1";
		default -> "";
		};
		if (expected.isEmpty() || format.bitsPerSample() != 16 && format.bitsPerSample() != 24
				|| !expected.equals(layout) || format.channels() != info.channels()
				|| format.sampleRateHz() != info.sampleRateHz())
			throw new IOException("Unsupported or mismatched LPCM format for PID " + pid + ": " + format
					+ ", FFmpeg layout=" + layout + ", audio=" + info);
	}

	static void convertToAc3UsingProcessRunner(Path sourcePath, Path destinationPath, Ac3ConversionMode mode,
			boolean forceTrueHd, String ffmpeg, ProcessUtils.ProcessRunner processRunner, AudioInfoProbe outputProbe)
			throws IOException {
		convertToAc3UsingProcessRunner(sourcePath, destinationPath, mode, forceTrueHd, null, ffmpeg, processRunner,
				outputProbe);
	}

	private static void convertToAc3UsingProcessRunner(Path sourcePath, Path destinationPath, Ac3ConversionMode mode,
			boolean forceTrueHd, Integer pid, String ffmpeg, ProcessUtils.ProcessRunner processRunner,
			AudioInfoProbe outputProbe) throws IOException {
		validatePaths(sourcePath, destinationPath);

		Path parent = destinationPath.toAbsolutePath().getParent();
		Path temporary = Files.createTempFile(parent, ".audio-to-ac3-", ".ac3");
		try {
			List<String> command = buildAc3ConversionCommand(ffmpeg, sourcePath, temporary, mode, forceTrueHd, pid);
			processRunner.run(command, "ffmpeg", "converting audio to AC-3");
			illegalState(!Files.isRegularFile(temporary) || Files.size(temporary) == 0,
					"FFmpeg completed without producing a non-empty AC-3 stream for '" + sourcePath + "'");
			AudioInfo outputInfo = outputProbe.probe(temporary);
			illegalState(outputInfo.streamTypeByte() != StreamCodingType.DOLBY_AC3.getCodingTypeByte()
					|| outputInfo.channels() != mode.channels || outputInfo.sampleRateHz() != SAMPLE_RATE_48000_HZ
					|| outputInfo.bitrateKbps() != mode.bitrateKbps,
					"FFmpeg output does not match the requested AC-3 profile " + mode + ": '" + temporary + "'");
			Files.move(temporary, destinationPath);
			log.debug("convertToAc3: converted '{}' to '{}' using {}", sourcePath, destinationPath, mode);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	static List<String> buildAc3ConversionCommand(String ffmpeg, Path sourcePath, Path destinationPath,
			Ac3ConversionMode mode, boolean forceTrueHd) {
		return buildAc3ConversionCommand(ffmpeg, sourcePath, destinationPath, mode, forceTrueHd, null);
	}

	static List<String> buildAc3ConversionCommand(String ffmpeg, Path sourcePath, Path destinationPath,
			Ac3ConversionMode mode, boolean forceTrueHd, Integer pid) {
		List<String> command = new ArrayList<>();
		command.add(ffmpeg);
		command.addAll(List.of("-nostdin", "-hide_banner", "-loglevel", "error", "-y"));
		if (forceTrueHd)
			command.addAll(List.of("-f", "truehd"));
		if (pid != null)
			command.addAll(List.of("-xerror", "-err_detect", "explode", "-f", "mpegts"));
		command.addAll(List.of("-i", sourcePath.toString(), "-map",
				pid == null ? "0:a:0" : "0:i:0x" + Integer.toHexString(pid), "-vn"));
		if (pid != null)
			command.addAll(List.of("-sn", "-dn", "-channel_layout", mode.channels == 2 ? "stereo" : "5.1"));
		command.addAll(List.of("-ac", Integer.toString(mode.channels), "-ar", Integer.toString(SAMPLE_RATE_48000_HZ),
				"-c:a", "ac3", "-b:a", mode.bitrateKbps + "k", "-f", "ac3", destinationPath.toString()));
		return List.copyOf(command);
	}

	@FunctionalInterface
	interface AudioInfoProbe {
		AudioInfo probe(Path path);
	}

	private static void validatePaths(Path sourcePath, Path destinationPath) {
		illegalArg(sourcePath == null || destinationPath == null, "Source and destination paths must not be null");
		Path source = sourcePath.toAbsolutePath().normalize();
		Path destination = destinationPath.toAbsolutePath().normalize();
		illegalArg(source.equals(destination), "Source and destination paths must be different");
		illegalArg(!Files.isRegularFile(source) || !Files.isReadable(source),
				"Source file does not exist or is not readable: '" + sourcePath + "'");
		illegalArg(Files.exists(destination),
				"Destination already exists; refusing to overwrite: '" + destinationPath + "'");
		Path parent = destination.getParent();
		illegalArg(parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent),
				"Destination parent directory does not exist or is not writable: '" + parent + "'");
	}

	/**
	 * Copies the first audio stream of {@code sourceEs} into {@code destEs}, stopping once the packet timestamp reaches
	 * {@code maxDurationSeconds}. No re-encoding is performed (raw packet copy), so the cut lands on the nearest packet
	 * boundary rather than an exact sample.
	 *
	 * @param sourceEs           path to the source audio elementary-stream file
	 * @param destEs             path to write the trimmed elementary-stream file to
	 * @param maxDurationSeconds maximum duration to keep, in seconds; must be {@code > 0}
	 * @throws IllegalArgumentException if paths are null/equal, the duration is not positive, or the source has no
	 *                                  audio
	 * @throws IOException              if the source cannot be read or the destination cannot be written
	 */
	public static void trimToDuration(Path sourceEs, Path destEs, double maxDurationSeconds) throws IOException {
		illegalArg(sourceEs == null || destEs == null, "Source and destination paths must not be null");
		illegalArg(sourceEs.toAbsolutePath().normalize().equals(destEs.toAbsolutePath().normalize()),
				"Source and destination paths must be different");
		illegalArg(!Double.isFinite(maxDurationSeconds) || maxDurationSeconds <= 0,
				"Maximum duration must be finite and greater than zero: " + maxDurationSeconds);
		AVFormatContext fmtCtx = new AVFormatContext(null);
		int ret = avformat_open_input(fmtCtx, sourceEs.toString(), null, null);
		illegalArg(ret < 0, "Cannot read audio input '" + sourceEs + "': " + ret);
		try {
			ret = avformat_find_stream_info(fmtCtx, (AVDictionary) null);
			illegalArg(ret < 0, "Cannot read audio stream information from '" + sourceEs + "': " + ret);

			int audioStreamIndex = -1;
			for (int i = 0; i < fmtCtx.nb_streams(); i++) {
				if (fmtCtx.streams(i).codecpar().codec_type() == AVMEDIA_TYPE_AUDIO) {
					audioStreamIndex = i;
					break;
				}
			}
			illegalArg(audioStreamIndex < 0, "No audio stream found in '" + sourceEs + "'");

			AVStream stream = fmtCtx.streams(audioStreamIndex);
			double timeBase = av_q2d(stream.time_base());

			AVPacket packet = av_packet_alloc();
			try (OutputStream out = Files.newOutputStream(destEs)) {
				while (av_read_frame(fmtCtx, packet) >= 0) {
					if (packet.stream_index() == audioStreamIndex) {
						double ptsSeconds = packet.pts() * timeBase;
						if (ptsSeconds >= maxDurationSeconds) {
							av_packet_unref(packet);
							break;
						}
						int size = packet.size();
						if (size > 0) {
							byte[] data = new byte[size];
							packet.data().position(0).get(data);
							out.write(data);
						}
					}
					av_packet_unref(packet);
				}
			} finally {
				av_packet_free(packet);
			}
			log.debug("trimToDuration: wrote '{}' truncated to {}s from '{}'", destEs, maxDurationSeconds, sourceEs);
		} finally {
			avformat_close_input(fmtCtx);
		}
	}

	/**
	 * Maps an FFmpeg {@code AVCodecID} to the corresponding Blu-ray / ISO 13818-1 stream_type byte.
	 *
	 * @param codecId FFmpeg codec identifier
	 * @return the stream_type byte, or {@code 0} if the codec is not mapped
	 */
	static int codecIdToStreamTypeByte(int codecId) {
		return codecIdToStreamTypeByte(codecId, 0);
	}

	static int codecIdToStreamTypeByte(int codecId, int profile) {
		return switch (codecId) {
		case AV_CODEC_ID_AC3 -> StreamCodingType.DOLBY_AC3.getCodingTypeByte();
		case AV_CODEC_ID_EAC3 -> StreamCodingType.DOLBY_AC3_PLUS.getCodingTypeByte();
		case AV_CODEC_ID_TRUEHD -> StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte();
		case AV_CODEC_ID_DTS -> switch (profile) {
		case AV_PROFILE_DTS_HD_HRA -> StreamCodingType.DTS_HD.getCodingTypeByte();
		case AV_PROFILE_DTS_HD_MA -> StreamCodingType.DTS_HD_MASTER_AUDIO.getCodingTypeByte();
		default -> StreamCodingType.DTS.getCodingTypeByte();
		};
		case AV_CODEC_ID_PCM_BLURAY, AV_CODEC_ID_PCM_S16BE, AV_CODEC_ID_PCM_S24BE ->
			StreamCodingType.LPCM.getCodingTypeByte();
		case AV_CODEC_ID_MP2 -> 0x04; // MPEG-2 Audio Layer II
		default -> 0;
		};
	}

}
