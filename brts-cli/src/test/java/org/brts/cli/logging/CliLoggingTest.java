/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/logging/CliLoggingTest.java' is part of BRTS.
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

package org.brts.cli.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.status.Status;

class CliLoggingTest {

	@TempDir
	Path home;

	@ParameterizedTest
	@ValueSource(strings = { "logback.xml", "logback-dev.xml" })
	void createsSeparateFilesBeforeAnyLogging(String resource) throws Exception {
		Path first;
		LoggerContext context = configure(resource);
		try {
			first = logFile(context);
			assertThat(first).exists().hasParent(home.resolve(".brts/logs"));
			assertThat(first.getFileName().toString()).matches("brts-\\d{8}-\\d{6}-\\d{3}-[0-9a-f-]{36}\\.log");
		} finally {
			context.stop();
		}
		context = configure(resource);
		try {
			assertThat(logFile(context)).exists().isNotEqualTo(first);
		} finally {
			context.stop();
		}
		assertThat(first).hasContent("");
	}

	@Test
	void diagnosticFileDoesNotIncreaseProductionConsoleVerbosity() throws Exception {
		Path file;
		ByteArrayOutputStream console = new ByteArrayOutputStream();
		LoggerContext context = configure("logback.xml");
		try {
			file = logFile(context);
			ConsoleAppender<ILoggingEvent> appender = (ConsoleAppender<ILoggingEvent>) context
					.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE");
			appender.setOutputStream(console);
			ConsoleAppender<ILoggingEvent> progressAppender = (ConsoleAppender<ILoggingEvent>) context
					.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator").getAppender("PROGRESS_CONSOLE");
			progressAppender.setOutputStream(console);
			context.getLogger("org.brts.example").debug("file-only diagnostic",
					new IllegalStateException("test failure"));
			context.getLogger("org.brts.example").info("file-only information");
			context.getLogger("org.brts.example").warn("visible warning");
			context.getLogger("org.brts.example").error("visible error");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator").info("visible progress");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator").debug("file-only progress detail");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator").warn("progress warning");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator").error("progress error");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator.child").info("child progress");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestrator.child").debug("file-only child detail");
			context.getLogger("org.brts.highlevel.shrink.DiscShrinkOrchestratorOther")
					.info("file-only unrelated logger");
			context.getLogger("third.party").info("file-only library message");
		} finally {
			context.stop();
		}
		assertThat(Files.readString(file)).contains("file-only diagnostic",
				"java.lang.IllegalStateException: test failure", "file-only information", "visible warning",
				"visible error", "visible progress", "file-only progress detail", "file-only library message");
		assertThat(console.toString(StandardCharsets.UTF_8))
				.contains("visible warning", "visible error", "visible progress")
				.doesNotContain("file-only", "test failure");
		for (String message : List.of("visible progress", "progress warning", "progress error", "child progress")) {
			assertThat(Files.readString(file)).containsOnlyOnce(message);
			assertThat(console.toString(StandardCharsets.UTF_8)).containsOnlyOnce(message);
		}
		assertThat(Files.readString(file)).contains("file-only child detail", "file-only unrelated logger");
	}

	@Test
	void realCliInvocationsKeepStartupAndParseFailuresInSeparateLogs() throws Exception {
		assertThat(runCli("low", "index-parse", "--help", "--no-banner")).isZero();
		assertThat(runCli("low", "index-parse", "--invalid", "--no-banner")).isEqualTo(1);
		List<String> contents = new ArrayList<>();
		try (var files = Files.list(home.resolve(".brts/logs"))) {
			for (Path file : files.toList()) {
				contents.add(Files.readString(file));
			}
		}
		assertThat(contents).hasSize(2).allSatisfy(content -> assertThat(content).contains("Starting BRTS:", "pid=",
				"java=", "workingDirectory=", "arguments=[low, index-parse"));
		assertThat(contents).anySatisfy(content -> assertThat(content).contains("BRTS command completed successfully"));
		assertThat(contents)
				.anySatisfy(content -> assertThat(content).contains("Argument parsing failed for index-parse",
						"org.kohsuke.args4j.CmdLineException", "--invalid"));
	}

	private LoggerContext configure(String resource) throws Exception {
		LoggerContext context = new LoggerContext();
		context.setMDCAdapter(new LogbackMDCAdapter());
		context.putProperty("user.home", home.toString());
		JoranConfigurator configurator = new JoranConfigurator();
		configurator.setContext(context);
		try {
			configurator.doConfigure(getClass().getClassLoader().getResource(resource));
			assertThat(context.getStatusManager().getCopyOfStatusList())
					.noneMatch(status -> status.getEffectiveLevel() >= Status.ERROR);
			return context;
		} catch (Exception | AssertionError e) {
			context.stop();
			throw e;
		}
	}

	private Path logFile(LoggerContext context) {
		FileAppender<?> appender = (FileAppender<?>) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("FILE");
		assertThat(appender.isStarted()).isTrue();
		return Path.of(appender.getFile());
	}

	private int runCli(String... args) throws Exception {
		List<String> command = new ArrayList<>(
				List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.home=" + home,
						"-Dlogback.configurationFile=" + getClass().getClassLoader().getResource("logback.xml"), "-cp",
						System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
						"org.brts.cli.BrtsMain"));
		command.addAll(List.of(args));
		Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.redirectError(ProcessBuilder.Redirect.DISCARD).start();
		try {
			assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
			return process.exitValue();
		} finally {
			process.destroyForcibly();
		}
	}
}
