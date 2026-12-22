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
package se.hirt.diskspace.scan;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WindowsElevationTest {
	@Test
	void explicitRelaunchArgumentsNeverReadTheOriginalCommandLine() {
		assertEquals("", WindowsElevation.relaunchParameters(List.of(), null));
		assertEquals("\"C:\\a folder\"", WindowsElevation.relaunchParameters(List.of("C:\\a folder"), null));
	}

	@Test
	void jvmCannotCallTheNativeCommandLineParser() {
		assertThrows(IllegalStateException.class, WindowsElevation::nativeArguments);
	}

	@Test
	void preservesEmptyArgumentsSeparatorsAndUnquotedPaths() {
		assertEquals("", WindowsElevation.joinArgs(List.of()));
		assertEquals("-debug C:\\ \"\" \"a\tb\" \"C:\\Program Files\"",
				WindowsElevation.joinArgs(List.of("-debug", "C:\\", "", "a\tb", "C:\\Program Files")));
	}

	@Test
	void doublesTrailingBackslashesOnlyWhenQuoting() {
		assertEquals("\"\\\\server\\team share\\folder\\\\\" D:\\plain\\",
				WindowsElevation.joinArgs(List.of("\\\\server\\team share\\folder\\", "D:\\plain\\")));
	}

	@Test
	void escapesBackslashRunsBeforeEmbeddedQuotes() {
		assertEquals("\"a\\\"b\" \"a" + "\\".repeat(5) + "\"b\"",
				WindowsElevation.joinArgs(List.of("a\"b", "a\\\\\"b")));
	}

	/** The cases are what a native-image executable was observed to remove before {@code main}. */
	@Test
	void wideCommandLineDropsOnlyWhatTheNativeRuntimeConsumes() {
		assertArrayEquals(
				new String[] { "-debug", "--", "C:\\x", "-Dfoo", "-D", "-X", "-Xfoo", "-verbose:gc", "-dk=v" },
				WindowsElevation.withoutRuntimeOptions(List.of("-Dk=v", "-debug", "-Xmx64m", "--", "-D=bar", "C:\\x",
						"-XX:+PrintGC", "-Dfoo", "-D", "-Dk=", "-X", "-Xfoo", "-Xms8m", "-Xmn4m", "-Xss1m",
						"-verbose:gc", "-dk=v")));
	}
}
