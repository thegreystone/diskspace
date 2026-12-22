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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Resolve relative paths in the launching process, before a Windows relaunch can change the working directory. */
record LaunchArguments(List<Path> folders, boolean report, boolean debug) {
	static final String USAGE = """
			Usage: DiskSpace [-debug] [--] [<folder> ...]
			       DiskSpace [-debug] --scan-report [--] <folder>
			       DiskSpace --help
			Open one tab per folder, or print a scan summary and exit.
			Use -- before a folder name that starts with a dash.""";

	LaunchArguments {
		folders = List.copyOf(folders);
	}

	static boolean hasOption(String[] args, String option) {
		for (String arg : args) {
			if ("--".equals(arg))
				break;
			if (option.equals(arg))
				return true;
		}
		return false;
	}

	static LaunchArguments parse(String... args) {
		List<Path> folders = new ArrayList<>();
		boolean options = true;
		boolean report = false;
		boolean debug = false;
		for (String arg : args) {
			if (options && arg.startsWith("-")) {
				switch (arg) {
					case "--" -> options = false;
					case "--debug", "-debug" -> debug = true;
					case "--scan-report" -> {
						if (report || !folders.isEmpty())
							throw new IllegalArgumentException("--scan-report must precede a single folder");
						report = true;
					}
					default -> throw new IllegalArgumentException("Unknown option " + arg);
				}
			} else {
				if (arg.isEmpty())
					throw new IllegalArgumentException("Empty folder argument");
				// A Windows shell may quote a folder ending in a single backslash, escaping the closing quote.
				// Restore the separator as well, since C: alone refers to that drive's current directory.
				if (java.io.File.separatorChar == '\\' && arg.length() > 1 && arg.endsWith("\""))
					arg = arg.substring(0, arg.length() - 1) + "\\";
				folders.add(Path.of(arg).toAbsolutePath().normalize());
			}
		}
		if (report && folders.size() != 1)
			throw new IllegalArgumentException("--scan-report requires exactly one folder");
		return new LaunchArguments(folders, report, debug);
	}

	List<String> relaunchArguments() {
		List<String> result = new ArrayList<>();
		if (debug)
			result.add("-debug");
		if (report)
			result.add("--scan-report");
		for (Path folder : folders)
			result.add(folder.toString());
		return result;
	}
}
