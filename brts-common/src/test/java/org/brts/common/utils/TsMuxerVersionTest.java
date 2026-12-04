/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/TsMuxerVersionTest.java' is part of BRTS.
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
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TsMuxerVersionTest {
	@TempDir
	Path dir;

	private Path script(String name, String commands) throws IOException {
		assumeFalse(System.getProperty("os.name").startsWith("Windows"));
		Path path = dir.resolve(name);
		Files.writeString(path, "#!/bin/sh\n" + commands + "\n");
		assertThat(path.toFile().setExecutable(true)).isTrue();
		return path;
	}

	@Test
	void acceptsNewVersionsAndCachesPerExecutable() throws Exception {
		Path count = dir.resolve("count");
		Path binary = script("four", "echo invocation >> '" + count + "'\necho 'tsMuxeR version 4.0.0 (git-test)'");
		TsMuxerUtils.requireVersion4OrLater(binary.toString());
		TsMuxerUtils.requireVersion4OrLater(binary.toString());
		assertThat(Files.readAllLines(count)).hasSize(1);
		Path another = script("five", "echo 'tsMuxeR version 5.2.0-rc1'");
		TsMuxerUtils.requireVersion4OrLater(another.toString());
	}

	@Test
	void rejectsOldMalformedAndFailedChecks() throws Exception {
		Path old = script("old", "echo 'tsMuxeR version 2.8.14'");
		assertThatThrownBy(() -> TsMuxerUtils.requireVersion4OrLater(old.toString())).hasMessageContaining("2.8.14")
				.hasMessageContaining("4.0.0").hasMessageContaining(old.toString());
		Path malformed = script("bad", "echo 'version not available'");
		assertThatThrownBy(() -> TsMuxerUtils.requireVersion4OrLater(malformed.toString()))
				.hasMessageContaining("no valid version banner");
		Path failed = script("failed", "echo 'tsMuxeR version 4.0.0'\necho problem >&2\nexit 1");
		assertThatThrownBy(() -> TsMuxerUtils.requireVersion4OrLater(failed.toString()))
				.hasMessageContaining("exited 1").hasMessageContaining("problem");
		Files.writeString(old, "#!/bin/sh\necho 'tsMuxeR version 4.0.0'\n");
		TsMuxerUtils.requireVersion4OrLater(old.toString());
	}

	@Test
	void drainsStderrWhileReadingStdout() throws Exception {
		Path binary = script("noisy",
				"i=0\nwhile [ $i -lt 4000 ]; do echo 'stderr noise 0123456789' >&2; i=$((i+1)); done\necho 'tsMuxeR version 4.0.0'");
		TsMuxerUtils.requireVersion4OrLater(binary.toString());
	}

	@Test
	void interruptsVersionCheck() throws Exception {
		Path binary = script("waiting", "exec sleep 30");
		Thread.currentThread().interrupt();
		try {
			assertThatThrownBy(() -> TsMuxerUtils.requireVersion4OrLater(binary.toString()))
					.hasMessageContaining("interrupted");
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void timesOutHungVersionCheck() throws Exception {
		Path binary = script("hung", "exec sleep 30");
		long start = System.nanoTime();
		assertThatThrownBy(() -> TsMuxerUtils.requireVersion4OrLater(binary.toString()))
				.hasMessageContaining("timed out");
		assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(15);
	}
}
