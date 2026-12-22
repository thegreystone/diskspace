/*
 * Copyright (C) 2026 Marcus Hirt
 *
 * This software is free:
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 * 1. Redistributions of source code must retain the above copyright
 *    notice, this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in the
 *    documentation and/or other materials provided with the distribution.
 * 3. The name of the author may not be used to endorse or promote products
 *    derived from this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESSED OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 * OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
 * INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
 * NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
 * THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package se.hirt.diskspace;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LaunchArgumentsTest {
	@Test
	void pickerRemainsTheDefault() {
		LaunchArguments args = LaunchArguments.parse();
		assertTrue(args.folders().isEmpty());
		assertFalse(args.report());
		assertFalse(args.debug());
		assertTrue(args.relaunchArguments().isEmpty());
	}

	@Test
	void elevationGetsNormalizedAbsoluteFoldersAndDebugFlag() {
		LaunchArguments args = LaunchArguments.parse("one/../with spaces", "--debug", "./two");
		Path base = Path.of("").toAbsolutePath();
		assertEquals(List.of(base.resolve("with spaces"), base.resolve("two")), args.folders());
		assertEquals(List.of("-debug", base.resolve("with spaces").toString(), base.resolve("two").toString()),
				args.relaunchArguments());
		assertEquals(args, LaunchArguments.parse(args.relaunchArguments().toArray(String[]::new)));
	}

	@Test
	void optionTerminatorPreservesDashPrefixedFolderNames() {
		LaunchArguments args = LaunchArguments.parse("--", "-debug", "--scan-report");
		assertFalse(args.debug());
		assertFalse(args.report());
		assertEquals(List.of(Path.of("-debug").toAbsolutePath(), Path.of("--scan-report").toAbsolutePath()),
				args.folders());
	}

	@Test
	void reportTakesExactlyOneFolder() {
		LaunchArguments args = LaunchArguments.parse("-debug", "--scan-report", "--", "-folder");
		assertTrue(args.debug());
		assertTrue(args.report());
		assertEquals(List.of(Path.of("-folder").toAbsolutePath()), args.folders());
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("--scan-report"));
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("--scan-report", "one", "two"));
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("one", "--scan-report"));
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("--scan-report", "--scan-report", "."));
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("--typo"));
		assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse(""));
	}

	@Test
	void optionsAreRecognisedAnywhereBeforeTheTerminator() {
		assertTrue(LaunchArguments.hasOption(new String[] { "-debug", "--help" }, "--help"));
		assertTrue(LaunchArguments.hasOption(new String[] { "folder", "-h" }, "-h"));
		assertTrue(LaunchArguments.hasOption(new String[] { "--typo", "--scan-report" }, "--scan-report"));
		assertFalse(LaunchArguments.hasOption(new String[] { "--", "--help" }, "--help"));
		assertFalse(LaunchArguments.hasOption(new String[] { "--helpful" }, "--help"));
		assertFalse(LaunchArguments.hasOption(new String[0], "--help"));
	}

	/** {@code "C:\Program Files\"} reaches a Windows program as {@code C:\Program Files"}. */
	@Test
	void windowsRestoresTheBackslashThatEscapedAClosingQuote() {
		if (java.io.File.separatorChar == '\\') {
			assertEquals(List.of(Path.of("C:\\Program Files")), LaunchArguments.parse("C:\\Program Files\"").folders());
			assertEquals(List.of(Path.of("C:\\")), LaunchArguments.parse("C:\"").folders());
			// Two folders run together by the same quoting are not guessed apart.
			assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("C:\\My Stuff\" D:\\x"));
			assertThrows(IllegalArgumentException.class, () -> LaunchArguments.parse("\""));
		} else {
			// Elsewhere a double quote is an ordinary file name character.
			assertEquals(List.of(Path.of("odd\"").toAbsolutePath()), LaunchArguments.parse("odd\"").folders());
		}
	}
}
