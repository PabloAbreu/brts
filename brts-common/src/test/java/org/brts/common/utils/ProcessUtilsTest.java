/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/ProcessUtilsTest.java' is part of BRTS.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class ProcessUtilsTest {

	@Test
	void capturesSeparateBoundedPrefixesAndReportsTruncation() throws IOException {
		FakeProcess process = new FakeProcess(0, "stdout-data", "stderr-data", true);

		ProcessUtils.CapturedProcess result = ProcessUtils.runAndCapture(List.of("fake"), "fake process",
				Duration.ofSeconds(1), 6, 6, Duration.ofSeconds(1), command -> process);

		assertThat(result.exitCode()).isZero();
		assertThat(result.stdout()).isEqualTo("stdout");
		assertThat(result.stderr()).isEqualTo("stderr");
		assertThat(result.stdoutTruncated()).isTrue();
		assertThat(result.stderrTruncated()).isTrue();
	}

	@Test
	void destroysProcessWhenItTimesOut() {
		FakeProcess process = new FakeProcess(0, "", "", false);

		assertThatThrownBy(() -> ProcessUtils.runAndCapture(List.of("fake"), "fake process", Duration.ofMillis(1), 10,
				10, Duration.ofSeconds(1), command -> process)).isInstanceOf(IOException.class)
				.hasMessageContaining("fake process timed out");
		assertThat(process.isAlive()).isFalse();
	}

	private static final class FakeProcess extends Process {
		private final int exitCode;
		private final ByteArrayInputStream stdout;
		private final ByteArrayInputStream stderr;
		private final boolean completes;
		private boolean alive = true;

		private FakeProcess(int exitCode, String stdout, String stderr, boolean completes) {
			this.exitCode = exitCode;
			this.stdout = new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8));
			this.stderr = new ByteArrayInputStream(stderr.getBytes(StandardCharsets.UTF_8));
			this.completes = completes;
		}

		@Override
		public OutputStream getOutputStream() {
			return new ByteArrayOutputStream();
		}

		@Override
		public ByteArrayInputStream getInputStream() {
			return stdout;
		}

		@Override
		public ByteArrayInputStream getErrorStream() {
			return stderr;
		}

		@Override
		public int waitFor() {
			alive = false;
			return exitCode;
		}

		@Override
		public boolean waitFor(long timeout, TimeUnit unit) {
			if (completes) {
				alive = false;
			}
			return completes;
		}

		@Override
		public int exitValue() {
			return exitCode;
		}

		@Override
		public void destroy() {
			alive = false;
		}

		@Override
		public Process destroyForcibly() {
			alive = false;
			return this;
		}

		@Override
		public boolean isAlive() {
			return alive;
		}
	}
}
