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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVStream;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Utilities for probing audio elementary-stream files via FFmpeg.
 */
@Slf4j
public class AudioUtils {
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
		if (sourceInfo == null || sourceInfo.channels() < 1) {
			throw new IllegalArgumentException(
					"Source is not a readable audio stream with a known channel count: " + sourceInfo);
		}
		if (sourceInfo.channels() < mode.channels) {
			throw new IllegalArgumentException("Cannot expand " + sourceInfo.channels() + " source channels to "
					+ mode.channels + " channels for " + mode);
		}
		if (sourceInfo.streamTypeByte() == 0x81 && sourceInfo.channels() == mode.channels
				&& sourceInfo.sampleRateHz() == SAMPLE_RATE_48000_HZ && sourceInfo.bitrateKbps() == mode.bitrateKbps) {
			throw new IllegalArgumentException(
					"Source already matches the requested AC-3 profile " + mode + ": " + sourceInfo);
		}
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
	 * (duration) or {@code 0} (integer fields). This method never throws.
	 *
	 * @param audioPath path to the audio file (elementary stream or container)
	 * @return probed audio info, or a sentinel with {@code durationSeconds=-1.0} and all-zero integer fields on failure
	 */
	public static AudioInfo probeAudioInfo(Path audioPath) {
		AVFormatContext fmtCtx = new AVFormatContext(null);
		int ret = avformat_open_input(fmtCtx, audioPath.toString(), null, null);
		if (ret < 0) {
			log.debug("probeAudioInfo: avformat_open_input failed for '{}': {}", audioPath, ret);
			return PROBE_FAILED;
		}
		try {
			ret = avformat_find_stream_info(fmtCtx, (org.bytedeco.ffmpeg.avutil.AVDictionary) null);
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
					int streamTypeByte = codecIdToStreamTypeByte(codecId);
					int channels = stream.codecpar().ch_layout().nb_channels();
					int sampleRate = stream.codecpar().sample_rate();
					long bitRate = stream.codecpar().bit_rate();
					int bitrateKbps = bitRate > 0 ? (int) (bitRate / 1000) : 0;

					log.debug("probeAudioInfo: '{}' codecId={} -> streamType=0x{} ch={} sampleRate={} bitrateKbps={}",
							audioPath, codecId, Integer.toHexString(streamTypeByte), channels, sampleRate, bitrateKbps);

					return new AudioInfo(duration, streamTypeByte, channels, sampleRate, bitrateKbps);
				}
			}

			// No audio stream found — try container-level duration as a fallback
			double duration = fmtCtx.duration() > 0 ? fmtCtx.duration() / 1_000_000.0 : -1.0;
			log.debug("probeAudioInfo: no audio stream found in '{}', container duration={}s", audioPath, duration);
			return new AudioInfo(duration, 0, 0, 0, 0);
		} finally {
			avformat_close_input(fmtCtx);
		}
	}

	/**
	 * Converts a Dolby TrueHD elementary stream to a raw Dolby Digital AC-3 elementary stream at 640 kbps, 48 kHz, and
	 * six channels. Sources with more than six channels are downmixed by FFmpeg; other channel layouts are mapped to
	 * the six-channel output requested from the encoder.
	 *
	 * <p>
	 * The destination must not already exist. The output is first written to a temporary file beside the destination
	 * and published only after FFmpeg exits successfully and the resulting stream is verified.
	 *
	 * @param sourcePath      readable Dolby TrueHD elementary-stream file
	 * @param destinationPath destination for the raw {@code .ac3} elementary stream; must not exist
	 * @throws IOException if the source is invalid, FFmpeg is unavailable or fails, or the output cannot be published
	 */
	public static void downgradeTrueHdToAc3(Path sourcePath, Path destinationPath) throws IOException {
		validatePaths(sourcePath, destinationPath);
		AudioInfo sourceInfo = probeAudioInfo(sourcePath);
		if (sourceInfo.streamTypeByte() != 0x83) {
			throw new IOException("Source is not a readable Dolby TrueHD audio stream: '" + sourcePath + "'");
		}

		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		if (ffmpeg == null) {
			throw new IOException("Cannot convert TrueHD audio: ffmpeg executable was not found on PATH");
		}
		downgradeTrueHdToAc3(sourcePath, destinationPath, sourceInfo, ffmpeg, AudioUtils::probeAudioInfo);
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
	 * @throws IOException if the source is invalid, FFmpeg is unavailable or fails, or the output cannot be published
	 */
	public static void convertToAc3(Path sourcePath, Path destinationPath, Ac3ConversionMode mode) throws IOException {
		validatePaths(sourcePath, destinationPath);
		Objects.requireNonNull(mode, "mode");
		AudioInfo sourceInfo = probeAudioInfo(sourcePath);
		if (sourceInfo.channels() < 1) {
			throw new IOException("Source is not a readable audio stream: '" + sourcePath + "'");
		}

		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		if (ffmpeg == null) {
			throw new IOException("Cannot convert audio to AC-3: ffmpeg executable was not found on PATH");
		}
		convertToAc3UsingProcessRunner(sourcePath, destinationPath, mode, ffmpeg, ProcessUtils::run,
				AudioUtils::probeAudioInfo);
	}

	static void convertToAc3UsingProcessRunner(Path sourcePath, Path destinationPath, Ac3ConversionMode mode,
			String ffmpeg, ProcessUtils.ProcessRunner processRunner, AudioInfoProbe outputProbe) throws IOException {
		validatePaths(sourcePath, destinationPath);
		Objects.requireNonNull(mode, "mode");
		if (ffmpeg == null || ffmpeg.isBlank()) {
			throw new IOException("Cannot convert audio to AC-3: ffmpeg executable was not found on PATH");
		}
		Objects.requireNonNull(processRunner, "processRunner");
		Objects.requireNonNull(outputProbe, "outputProbe");

		Path parent = destinationPath.toAbsolutePath().getParent();
		Path temporary = Files.createTempFile(parent, ".audio-to-ac3-", ".ac3");
		try {
			List<String> command = buildAc3ConversionCommand(ffmpeg, sourcePath, temporary, mode);
			processRunner.run(command, "ffmpeg", "converting audio to AC-3");
			if (!Files.isRegularFile(temporary) || Files.size(temporary) == 0) {
				throw new IOException(
						"FFmpeg completed without producing a non-empty AC-3 stream for '" + sourcePath + "'");
			}
			AudioInfo outputInfo = outputProbe.probe(temporary);
			if (outputInfo == null || outputInfo.streamTypeByte() != 0x81 || outputInfo.channels() != mode.channels
					|| outputInfo.sampleRateHz() != SAMPLE_RATE_48000_HZ
					|| outputInfo.bitrateKbps() != mode.bitrateKbps) {
				throw new IOException(
						"FFmpeg output does not match the requested AC-3 profile " + mode + ": '" + temporary + "'");
			}
			Files.move(temporary, destinationPath);
			log.debug("convertToAc3: converted '{}' to '{}' using {}", sourcePath, destinationPath, mode);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	static List<String> buildAc3ConversionCommand(String ffmpeg, Path sourcePath, Path destinationPath,
			Ac3ConversionMode mode) {
		Objects.requireNonNull(mode, "mode");
		List<String> command = new ArrayList<>();
		command.add(ffmpeg);
		command.addAll(List.of("-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", sourcePath.toString(),
				"-map", "0:a:0", "-vn", "-ac", Integer.toString(mode.channels), "-ar",
				Integer.toString(SAMPLE_RATE_48000_HZ), "-c:a", "ac3", "-b:a", mode.bitrateKbps + "k", "-f", "ac3",
				destinationPath.toString()));
		return List.copyOf(command);
	}

	@FunctionalInterface
	interface AudioInfoProbe {
		AudioInfo probe(Path path);
	}

	static void downgradeTrueHdToAc3(Path sourcePath, Path destinationPath, AudioInfo sourceInfo, String ffmpeg,
			AudioInfoProbe outputProbe) throws IOException {
		downgradeTrueHdToAc3UsingProcessRunner(sourcePath, destinationPath, sourceInfo, ffmpeg, ProcessUtils::run,
				outputProbe);
	}

	static void downgradeTrueHdToAc3UsingProcessRunner(Path sourcePath, Path destinationPath, AudioInfo sourceInfo,
			String ffmpeg, ProcessUtils.ProcessRunner processRunner, AudioInfoProbe outputProbe) throws IOException {
		validatePaths(sourcePath, destinationPath);
		if (sourceInfo == null || sourceInfo.streamTypeByte() != 0x83) {
			throw new IOException("Source is not a Dolby TrueHD audio stream: '" + sourcePath + "'");
		}
		if (ffmpeg == null || ffmpeg.isBlank()) {
			throw new IOException("Cannot convert TrueHD audio: ffmpeg executable was not found on PATH");
		}
		Objects.requireNonNull(processRunner, "processRunner");
		Objects.requireNonNull(outputProbe, "outputProbe");

		Path parent = destinationPath.toAbsolutePath().getParent();
		Path temporary = Files.createTempFile(parent, ".truehd-to-ac3-", ".ac3");
		try {
			List<String> command = buildTrueHdToAc3Command(ffmpeg, sourcePath, temporary);
			processRunner.run(command, "ffmpeg", "converting TrueHD audio");
			if (!Files.isRegularFile(temporary) || Files.size(temporary) == 0) {
				throw new IOException(
						"FFmpeg completed without producing a non-empty AC-3 stream for '" + sourcePath + "'");
			}
			AudioInfo outputInfo = outputProbe.probe(temporary);
			if (outputInfo == null || outputInfo.streamTypeByte() != 0x81 || outputInfo.channels() != 6
					|| outputInfo.sampleRateHz() != SAMPLE_RATE_48000_HZ) {
				throw new IOException("FFmpeg output is not a 48 kHz, six-channel AC-3 stream: '" + temporary + "'");
			}
			Files.move(temporary, destinationPath);
			log.debug("downgradeTrueHdToAc3: converted '{}' to '{}'", sourcePath, destinationPath);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	static List<String> buildTrueHdToAc3Command(String ffmpeg, Path sourcePath, Path destinationPath) {
		List<String> command = new ArrayList<>();
		command.add(ffmpeg);
		command.addAll(List.of("-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", sourcePath.toString(),
				"-map", "0:a:0", "-vn", "-ac", "6", "-ar", Integer.toString(SAMPLE_RATE_48000_HZ), "-c:a", "ac3",
				"-b:a", "640k", "-f", "ac3", destinationPath.toString()));
		return List.copyOf(command);
	}

	private static void validatePaths(Path sourcePath, Path destinationPath) throws IOException {
		if (sourcePath == null || destinationPath == null) {
			throw new IllegalArgumentException("Source and destination paths must not be null");
		}
		Path source = sourcePath.toAbsolutePath().normalize();
		Path destination = destinationPath.toAbsolutePath().normalize();
		if (source.equals(destination)) {
			throw new IllegalArgumentException("Source and destination paths must be different");
		}
		if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
			throw new IOException("Source file does not exist or is not readable: '" + sourcePath + "'");
		}
		if (Files.exists(destination)) {
			throw new IOException("Destination already exists; refusing to overwrite: '" + destinationPath + "'");
		}
		Path parent = destination.getParent();
		if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent)) {
			throw new IOException("Destination parent directory does not exist or is not writable: '" + parent + "'");
		}
	}

	/**
	 * Copies the first audio stream of {@code sourceEs} into {@code destEs}, stopping once the packet timestamp reaches
	 * {@code maxDurationSeconds}. No re-encoding is performed (raw packet copy), so the cut lands on the nearest packet
	 * boundary rather than an exact sample.
	 *
	 * @param sourceEs           path to the source audio elementary-stream file
	 * @param destEs             path to write the trimmed elementary-stream file to
	 * @param maxDurationSeconds maximum duration to keep, in seconds; must be {@code > 0}
	 * @throws IOException if the source cannot be opened/demuxed or the destination cannot be written
	 */
	public static void trimToDuration(Path sourceEs, Path destEs, double maxDurationSeconds) throws IOException {
		AVFormatContext fmtCtx = new AVFormatContext(null);
		int ret = avformat_open_input(fmtCtx, sourceEs.toString(), null, null);
		if (ret < 0) {
			throw new IOException("avformat_open_input failed for '" + sourceEs + "': " + ret);
		}
		try {
			ret = avformat_find_stream_info(fmtCtx, (org.bytedeco.ffmpeg.avutil.AVDictionary) null);
			if (ret < 0) {
				throw new IOException("avformat_find_stream_info failed for '" + sourceEs + "': " + ret);
			}

			int audioStreamIndex = -1;
			for (int i = 0; i < fmtCtx.nb_streams(); i++) {
				if (fmtCtx.streams(i).codecpar().codec_type() == AVMEDIA_TYPE_AUDIO) {
					audioStreamIndex = i;
					break;
				}
			}
			if (audioStreamIndex < 0) {
				throw new IOException("No audio stream found in '" + sourceEs + "'");
			}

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
		if (codecId == AV_CODEC_ID_AC3) {
			return 0x81; // Dolby Digital AC-3
		}
		if (codecId == AV_CODEC_ID_EAC3) {
			return 0x84; // Dolby Digital Plus / AC-3+
		}
		if (codecId == AV_CODEC_ID_TRUEHD) {
			return 0x83; // Dolby TrueHD
		}
		if (codecId == AV_CODEC_ID_DTS) {
			return 0x82; // DTS (including DTS-HD — no profile-level distinction here)
		}
		if (codecId == AV_CODEC_ID_PCM_BLURAY || codecId == AV_CODEC_ID_PCM_S16BE || codecId == AV_CODEC_ID_PCM_S24BE) {
			return 0x80; // LPCM
		}
		if (codecId == AV_CODEC_ID_MP2) {
			return 0x04; // MPEG-2 Audio Layer II
		}
		return 0;
	}

}
