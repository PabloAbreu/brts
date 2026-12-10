/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/utils/ProcessUtils.java' is part of BRTS.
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

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import lombok.RequiredArgsConstructor;
import lombok.val;
import lombok.extern.slf4j.Slf4j;

/**
 * Convenience utilities for managing external processes, including consuming their output and error streams.
 */
@Slf4j
public class ProcessUtils {

	private static final String AUTO = "auto";
	private static final int PROCESS_DIAGNOSTIC_TAIL_BYTES = 32 * 1024;

	@FunctionalInterface
	interface ProcessLauncher {
		Process start(List<String> command) throws IOException;
	}

	@FunctionalInterface
	interface ProcessRunner {
		void run(List<String> command, String processName, String operation) throws IOException;
	}

	/**
	 * Starts a process, drains its combined output without blocking, and waits for it to finish. On failure, the
	 * exception includes the process exit code and the tail of its output.
	 *
	 * @param command     command and arguments to execute
	 * @param processName short executable name used in failure messages
	 * @param operation   description of the operation used in interruption messages
	 * @throws IOException if the process cannot start, its output cannot be read, it exits unsuccessfully, or waiting
	 *                     is interrupted
	 */
	public static void run(List<String> command, String processName, String operation) throws IOException {
		run(command, processName, operation, args -> new ProcessBuilder(args).redirectErrorStream(true).start());
	}

	/**
	 * Starts a process and captures stdout and stderr separately, retaining only the configured byte prefix of each
	 * stream while continuing to drain both streams. The returned result includes exit status and truncation flags.
	 *
	 * @param command      command and arguments to execute
	 * @param processName  short process description used in failure messages
	 * @param timeout      maximum time to wait for the process
	 * @param stdoutLimit  maximum number of stdout bytes to retain
	 * @param stderrLimit  maximum number of stderr bytes to retain
	 * @param drainTimeout maximum time to wait for stream readers after process exit
	 * @throws IOException if the process cannot start, waiting is interrupted, output cannot be read, or streams do not
	 *                     drain within the configured timeout
	 */
	public static CapturedProcess runAndCapture(List<String> command, String processName, Duration timeout,
			int stdoutLimit, int stderrLimit, Duration drainTimeout) throws IOException {
		return runAndCapture(command, processName, timeout, stdoutLimit, stderrLimit, drainTimeout,
				args -> new ProcessBuilder(args).start());
	}

	static CapturedProcess runAndCapture(List<String> command, String processName, Duration timeout, int stdoutLimit,
			int stderrLimit, Duration drainTimeout, ProcessLauncher launcher) throws IOException {
		Objects.requireNonNull(command, "command");
		Objects.requireNonNull(processName, "processName");
		Objects.requireNonNull(timeout, "timeout");
		Objects.requireNonNull(drainTimeout, "drainTimeout");
		Objects.requireNonNull(launcher, "launcher");
		if (timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("timeout must be positive: " + timeout);
		}
		if (drainTimeout.isZero() || drainTimeout.isNegative()) {
			throw new IllegalArgumentException("drainTimeout must be positive: " + drainTimeout);
		}
		if (stdoutLimit < 0 || stderrLimit < 0) {
			throw new IllegalArgumentException("output limits must not be negative");
		}

		Process process;
		try {
			process = launcher.start(command);
		} catch (IOException e) {
			throw new IOException("Could not start " + processName + ": " + e.getMessage(), e);
		}
		Capture stdout = new Capture(process.getInputStream(), stdoutLimit);
		Capture stderr = new Capture(process.getErrorStream(), stderrLimit);
		Thread out = null;
		Thread err = null;
		try {
			process.getOutputStream().close();
			out = Thread.ofVirtual().name("brts-process-stdout").start(stdout);
			err = Thread.ofVirtual().name("brts-process-stderr").start(stderr);
			if (!process.waitFor(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS)) {
				throw new IOException(processName + " timed out after " + timeout);
			}
			boolean stdoutDrained = join(out, drainTimeout);
			boolean stderrDrained = join(err, drainTimeout);
			if (!stdoutDrained || !stderrDrained) {
				throw new IOException(processName + " output was not drained within " + drainTimeout);
			}
			if (stdout.failure != null) {
				throw new IOException("Could not read " + processName + " stdout", stdout.failure);
			}
			if (stderr.failure != null) {
				throw new IOException("Could not read " + processName + " stderr", stderr.failure);
			}
			return new CapturedProcess(process.exitValue(), stdout.text(), stderr.text(), stdout.truncated,
					stderr.truncated);
		} catch (InterruptedException e) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			InterruptedIOException interrupted = new InterruptedIOException(
					"Interrupted while waiting for " + processName);
			interrupted.initCause(e);
			throw interrupted;
		} catch (IOException | RuntimeException e) {
			if (process.isAlive()) {
				process.destroyForcibly();
			}
			throw e;
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
			}
			if (out != null && out.isAlive()) {
				closeQuietly(process.getInputStream());
			}
			if (err != null && err.isAlive()) {
				closeQuietly(process.getErrorStream());
			}
		}
	}

	private static void closeQuietly(InputStream stream) {
		try {
			stream.close();
		} catch (IOException ignored) {
			// Best-effort cleanup after a process execution failure.
		}
	}

	private static boolean join(Thread thread, Duration timeout) throws InterruptedException {
		long timeoutMillis = Math.max(1, timeout.toMillis());
		thread.join(timeoutMillis);
		return !thread.isAlive();
	}

	/** Result of running a process with bounded, separate stdout and stderr capture. */
	public record CapturedProcess(int exitCode, String stdout, String stderr, boolean stdoutTruncated,
			boolean stderrTruncated) {
	}

	static void run(List<String> command, String processName, String operation, ProcessLauncher launcher)
			throws IOException {
		Objects.requireNonNull(command, "command");
		Objects.requireNonNull(processName, "processName");
		Objects.requireNonNull(operation, "operation");
		Objects.requireNonNull(launcher, "launcher");
		Process process;
		try {
			process = launcher.start(command);
		} catch (IOException e) {
			throw new IOException("Could not start " + processName + ": " + e.getMessage(), e);
		}
		TailBuffer diagnostics = new TailBuffer(PROCESS_DIAGNOSTIC_TAIL_BYTES);
		AtomicReference<IOException> readFailure = new AtomicReference<>();
		Thread reader = Thread.ofVirtual().name("brts-process-output").start(() -> {
			try (InputStream input = process.getInputStream()) {
				byte[] buffer = new byte[4096];
				int count;
				while ((count = input.read(buffer)) != -1) {
					diagnostics.append(buffer, count);
				}
			} catch (IOException e) {
				readFailure.set(e);
			}
		});
		try {
			process.getOutputStream().close();
			int exit = process.waitFor();
			reader.join();
			if (readFailure.get() != null) {
				throw new IOException("Could not read " + processName + " diagnostics", readFailure.get());
			}
			if (exit != 0) {
				throw new IOException(
						processName + " exited with status " + exit + diagnosticSuffix(diagnostics.text()));
			}
		} catch (InterruptedException e) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while " + operation, e);
		} catch (IOException | RuntimeException e) {
			if (process.isAlive()) {
				process.destroyForcibly();
			}
			throw e;
		}
	}

	private static String diagnosticSuffix(String diagnostics) {
		return diagnostics.isBlank() ? "" : ": " + diagnostics;
	}

	private static final class TailBuffer {
		private final byte[] bytes;
		private int next;
		private int size;

		private TailBuffer(int capacity) {
			bytes = new byte[capacity];
		}

		synchronized void append(byte[] source, int length) {
			for (int i = 0; i < length; i++) {
				bytes[next] = source[i];
				next = (next + 1) % bytes.length;
				size = Math.min(size + 1, bytes.length);
			}
		}

		synchronized String text() {
			byte[] tail = new byte[size];
			int start = (next - size + bytes.length) % bytes.length;
			for (int i = 0; i < size; i++) {
				tail[i] = bytes[(start + i) % bytes.length];
			}
			return new String(tail, StandardCharsets.UTF_8).strip();
		}
	}

	/** Retains a bounded prefix while continuing to drain the complete process stream. */
	private static final class Capture implements Runnable {
		private final InputStream input;
		private final int limit;
		private final ByteArrayOutputStream bytes;
		private volatile boolean truncated;
		private volatile IOException failure;

		private Capture(InputStream input, int limit) {
			this.input = input;
			this.limit = limit;
			bytes = new ByteArrayOutputStream(Math.min(limit, 8192));
		}

		@Override
		public void run() {
			try (InputStream stream = input) {
				byte[] chunk = new byte[8192];
				int count;
				while ((count = stream.read(chunk)) != -1) {
					int keep = Math.min(count, limit - bytes.size());
					if (keep > 0) {
						bytes.write(chunk, 0, keep);
					}
					if (keep < count) {
						truncated = true;
					}
				}
			} catch (IOException e) {
				failure = e;
			}
		}

		private String text() {
			return bytes.toString(StandardCharsets.UTF_8);
		}
	}

	/**
	 * Swallows an InputStream in a separate thread, passing each line to the given consumer. Useful for consuming
	 * process output or error streams without blocking the main thread.
	 */
	@RequiredArgsConstructor
	public static class StreamGobbler extends Thread {

		private final InputStream input;

		protected Consumer<String> consumer = null;

		@Override
		public void run() {
			try (var reader = new BufferedReader(new InputStreamReader(input))) {
				String line;
				while ((line = reader.readLine()) != null) {
					consumer.accept(line);
				}
			} catch (IOException e) {
				e.printStackTrace();
			}
		}

	}

	/**
	 * Specialized StreamGobbler that accumulates the output into a StringBuilder and returns it as a single string.
	 */
	public static class StringStreamGobbler extends StreamGobbler {

		private final StringBuilder output = new StringBuilder();

		public StringStreamGobbler(InputStream input) {
			super(input);
			consumer = s -> output.append(s).append("\n");
		}

		public String getOutput() {
			return output.toString();
		}

	}

	/**
	 * Finds the full path to an executable binary by searching the system PATH.
	 *
	 * @param binaryName
	 * @return the full path to the binary if found, or null if not found
	 */
	public static String findFullPath(String binaryName) {
		String pathEnv = System.getenv("PATH");
		String[] paths = pathEnv.split(System.getProperty("path.separator"));
		for (String path : paths) {
			Path fullPath = Paths.get(path, binaryName);
			if (Files.isExecutable(fullPath)) {
				return fullPath.toString();
			}
		}
		return null;
	}

	/**
	 * Returns the full command line to launch BRTS.
	 *
	 * @return the configured command to launch BRTS
	 */
	public static String getBrtsCommand() {
		String command = BrtsFileConfig.getInstance().propertyOrDefault("brts.command", AUTO);
		// when set to AUTO, try to find brts on our own
		if (AUTO.equalsIgnoreCase(command)) {
			// first, try system PATH
			String fullPath = findFullPath("brts");
			if (fullPath != null) {
				System.out.println("Found brts in system PATH: " + fullPath);
				command = fullPath;
			} else {
				// now reconstruct the command used to launch the current Java process
				List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
				val javaHome = System.getProperty("java.home");
				val os = System.getProperty("os.name");
				val javaCommand = System.getProperty("sun.java.command");
				log.trace("JVM arguments: {}", jvmArgs);
				log.trace("Java home: {}", javaHome);
				log.trace("Reconstructing from Java command: {}", javaCommand);
				if (javaCommand != null && !javaCommand.isEmpty()) {
					Path java = Path.of(javaHome, "bin", os.startsWith("Windows") ? "java.exe" : "java");
					// this code only manages the jar case
					// when using a class folder, just override brts.command in brts.conf
					command = java.toString() + " " + String.join(" ", jvmArgs) + " -jar " + javaCommand.split(" ")[0];
					log.trace("	Reconstructed command: {}", command);
				}
				// if javaCommand is still null or empty, fallback to "brts"
				// it might be defined as an alias
				if (command == null || command.isEmpty()) {
					command = "brts";
				}
			}
		}
		return command;
	}

}
