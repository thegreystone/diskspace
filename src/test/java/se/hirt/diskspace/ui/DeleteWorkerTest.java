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
package se.hirt.diskspace.ui;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.DeleteClassification;
import se.hirt.diskspace.platform.DefaultFileInspector;
import se.hirt.diskspace.ui.DeleteWorker.DeleteResult;
import se.hirt.diskspace.ui.DeleteWorker.Mounts;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

class DeleteWorkerTest {

	private Path parent;

	@BeforeEach
	void createParent(@TempDir Path temp) throws IOException {
		parent = Files.createDirectory(temp.resolve("parent")).toRealPath();
	}

	@Test
	void directMountUsesEnclosingParentDeviceEvenWithEmptyMountTable() throws IOException {
		Path mounted = Files.createDirectory(parent.resolve("mounted"));
		Path keep = Files.writeString(mounted.resolve("unscanned"), "keep");
		// Model two devices on every test host, including Windows where NIO has no unix:dev.
		Mounts devices = new Mounts() {
			@Override
			public Set<Path> activeMountPoints() {
				return Set.of();
			}

			@Override
			public long deviceOf(Path path) {
				return path.equals(parent) ? 11L : 22L;
			}
		};
		RecordingInspector inspector = new RecordingInspector() {
			@Override
			DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
				return parentDev == 22L ? DeleteClassification.OWNED_ENTRY : DeleteClassification.MOUNT_BOUNDARY;
			}
		};

		DeleteResult result = permanent(staged(mounted), inspector, devices);

		assertRefused(result, mounted);
		assertEquals(11L, inspector.parentDev);
		assertEquals(Files.getFileStore(parent), inspector.parentStore);
		assertEquals(mounted, inspector.root);
		assertEquals(List.of(mounted), inspector.visited, "No descendant may be visited");
		assertEquals("keep", Files.readString(keep));
	}

	@Test
	void sameDeviceBindSkipsOnlyItsSubtreeAndPreservesAllEnclosingDirectories() throws IOException {
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path enclosing = Files.createDirectory(selected.resolve("enclosing"));
		Path bind = Files.createDirectory(enclosing.resolve("bind"));
		Path keep = Files.writeString(bind.resolve("unscanned"), "keep");
		Path sibling = Files.writeString(enclosing.resolve("owned"), "remove");
		Path ordinary = Files.createDirectory(selected.resolve("ordinary"));
		Path file = Files.writeString(ordinary.resolve("owned"), "remove");
		RecordingInspector inspector = new RecordingInspector();

		DeleteResult result = permanent(staged(selected), inspector, () -> Set.of(bind));

		assertRefused(result, bind);
		assertEquals(Set.of(selected, enclosing, bind, sibling, ordinary, file), Set.copyOf(inspector.visited));
		assertEquals(selected, inspector.root);
		assertTrue(Files.isDirectory(enclosing));
		assertTrue(Files.isDirectory(selected));
		assertEquals("keep", Files.readString(keep));
		assertFalse(Files.exists(sibling));
		assertFalse(Files.exists(ordinary));
	}

	@Test
	void unknownDirectoryBoundaryAndMountedFileRemainUntouched() throws IOException {
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path unknown = Files.createDirectory(selected.resolve("unknown"));
		Path keep = Files.writeString(unknown.resolve("keep"), "unscanned");
		Path mountedFile = Files.writeString(selected.resolve("bind-file"), "bound");
		RecordingInspector inspector = new RecordingInspector() {
			@Override
			DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
				if (entry.equals(unknown))
					return DeleteClassification.UNKNOWN_BOUNDARY;
				return super.classify(entry, attrs);
			}
		};

		DeleteResult result = permanent(staged(selected), inspector, () -> Set.of(mountedFile));

		assertEquals(0, result.succeeded());
		assertEquals(1, result.failures().size(), "One failed staged item, regardless of boundary count");
		assertEquals(Set.of(selected, unknown, mountedFile), Set.copyOf(inspector.visited));
		assertEquals("unscanned", Files.readString(keep));
		assertEquals("bound", Files.readString(mountedFile));
	}

	@Test
	void unreadableMountTableRefusesEntirePermanentBatchBeforeAnyDeletion() throws IOException {
		Path file = Files.writeString(parent.resolve("file"), "keep");
		Path dir = Files.createDirectory(parent.resolve("dir"));
		RecordingInspector inspector = new RecordingInspector();
		DeleteResult result = DeleteWorker.executeBatch(List.of(staged(file), staged(dir)), false,
				Capabilities.Trash.NOOP, inspector, () -> {
					throw new IOException("bad mountinfo");
				});

		assertEquals(0, result.succeeded());
		assertEquals(2, result.failures().size());
		assertTrue(result.failures().stream().allMatch(m -> m.contains("cannot verify mount points")));
		assertFalse(result.failures().stream().anyMatch(m -> m.contains("bad mountinfo")));
		assertTrue(inspector.visited.isEmpty());
		assertTrue(Files.exists(file));
		assertTrue(Files.isDirectory(dir));
	}

	@Test
	void parentInspectionFailureRefusesSelectedDirectory() throws IOException {
		Path dir = Files.createDirectory(parent.resolve("selected"));
		Path keep = Files.createFile(dir.resolve("keep"));
		RecordingInspector inspector = new RecordingInspector();
		DeleteResult result = permanent(staged(dir), inspector, new Mounts() {
			@Override
			public Set<Path> activeMountPoints() {
				return Set.of();
			}

			@Override
			public long deviceOf(Path path) throws IOException {
				throw new IOException("parent unavailable");
			}
		});

		assertRefused(result, dir);
		assertTrue(result.failures().getFirst().contains("parent unavailable"));
		assertTrue(inspector.visited.isEmpty());
		assertTrue(Files.exists(keep));
	}

	@Test
	void filesystemRootIsRefusedBeforeTraversal() throws IOException {
		// An isolated ZIP filesystem keeps even a regression confined to the test fixture.
		try (FileSystem fs = FileSystems.newFileSystem(parent.resolve("fixture.zip"), Map.of("create", "true"))) {
			Path root = fs.getPath("/");
			Path keep = Files.createFile(root.resolve("keep"));
			RecordingInspector inspector = new RecordingInspector();
			DeleteResult result = permanent(staged(root), inspector, Set::of);
			assertRefused(result, root);
			assertTrue(inspector.visited.isEmpty());
			assertTrue(Files.exists(keep));
		}
	}

	@Test
	void fileReplacedWithDirectoryCannotAuthorizeRecursiveDeletion() throws IOException {
		Path path = Files.createFile(parent.resolve("file"));
		StagedItem file = staged(path);
		Files.delete(path);
		Path keep = Files.createFile(Files.createDirectory(path).resolve("keep"));

		assertRefused(permanent(file, DefaultFileInspector.INSTANCE, Set::of), path);
		assertTrue(Files.exists(keep));
	}

	@Test
	void directoryClassifiedAsRedirectIsOnlyUnlinked() throws IOException {
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path redirect = Files.createDirectory(selected.resolve("redirect"));
		RecordingInspector inspector = new RecordingInspector() {
			@Override
			DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
				return entry.equals(redirect) ? DeleteClassification.REDIRECTING_LINK : super.classify(entry, attrs);
			}
		};
		// A nonempty directory stands in for a redirect. Unlink must fail here without touching its contents.
		Path keep = Files.createFile(redirect.resolve("keep"));
		assertRefused(permanent(staged(selected), inspector, Set::of), redirect);
		assertEquals(List.of(selected, redirect), inspector.visited);
		assertTrue(Files.exists(keep));

		Files.delete(keep);
		assertEquals(1, permanent(staged(redirect), inspector, Set::of).succeeded());
		assertFalse(Files.exists(redirect));
	}

	@Test
	void selectedAndNestedSymlinksAreUnlinkedWithoutFollowingThem() throws IOException {
		Path target = Files.createDirectory(parent.resolve("target"));
		Path keep = Files.writeString(target.resolve("keep"), "keep");
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path direct = parent.resolve("direct");
		symlink(direct, target);
		Path directBroken = parent.resolve("direct-broken");
		Files.createSymbolicLink(directBroken, parent.resolve("absent-top"));
		Files.createSymbolicLink(selected.resolve("nested"), target);
		Files.createSymbolicLink(selected.resolve("broken"), parent.resolve("absent"));

		DeleteResult result = DeleteWorker.executeBatch(
				List.of(staged(direct), staged(directBroken), staged(selected)), false, Capabilities.Trash.NOOP);

		assertEquals(3, result.succeeded(), result.failures().toString());
		assertFalse(Files.exists(direct, LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(directBroken, LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(selected));
		assertEquals("keep", Files.readString(keep));
	}

	@Test
	void bindMountReachedThroughParentAliasStillMatchesMountTable() throws IOException {
		Path real = Files.createDirectory(parent.resolve("real"));
		Path alias = parent.resolve("alias");
		symlink(alias, real);
		Path bind = Files.createDirectory(real.resolve("bind"));
		Path keep = Files.createFile(bind.resolve("keep"));
		Path selected = alias.resolve("bind");

		assertRefused(permanent(staged(selected), DefaultFileInspector.INSTANCE, () -> Set.of(bind)), selected);
		assertTrue(Files.exists(keep));
	}

	@Test
	void directoryReplacedBySymlinkDuringClassificationDoesNotExposeTargetChildren() throws IOException {
		Path target = Files.createDirectory(parent.resolve("target"));
		Path keep = Files.createFile(target.resolve("keep"));
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path replacement = parent.resolve("replacement");
		symlink(replacement, target);
		RecordingInspector inspector = new RecordingInspector() {
			@Override
			DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
				DeleteClassification result = super.classify(entry, attrs);
				if (entry.equals(selected)) {
					try {
						Files.delete(selected);
						Files.move(replacement, selected);
					} catch (IOException ex) {
						throw new UncheckedIOException(ex);
					}
				}
				return result;
			}
		};

		DeleteResult result = permanent(staged(selected), inspector, Set::of);

		assertRefused(result, selected);
		assertEquals(List.of(selected), inspector.visited);
		assertTrue(Files.isSymbolicLink(selected));
		assertTrue(Files.exists(keep));
	}

	private static void symlink(Path link, Path target) throws IOException {
		try {
			Files.createSymbolicLink(link, target);
		} catch (UnsupportedOperationException | FileSystemException e) {
			abort("Symbolic links unavailable on this test host: " + e.getMessage());
		}
	}

	@Test
	void trashDoesNotDependOnPermanentDeleteChecks() throws IOException {
		Path file = Files.createFile(parent.resolve("file"));
		StagedItem item = staged(file);
		List<Path> trashed = new ArrayList<>();
		Capabilities.Trash trash = new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) {
				trashed.add(path);
			}
		};
		AtomicInteger mountReads = new AtomicInteger();
		RecordingInspector inspector = new RecordingInspector();
		DeleteResult result = DeleteWorker.executeBatch(List.of(item), true, trash, inspector, () -> {
			mountReads.incrementAndGet();
			throw new IOException("bad mountinfo");
		});
		assertEquals(List.of(item), result.deleted());
		assertEquals(List.of(file), trashed);
		assertEquals(0, mountReads.get());
		assertTrue(inspector.visited.isEmpty());
	}

	@Test
	void nullAndRuntimeExceptionMountTableRefuseEntirePermanentBatch() throws IOException {
		Path file = Files.writeString(parent.resolve("file"), "keep");
		RecordingInspector inspector = new RecordingInspector();

		DeleteResult nullMounts = DeleteWorker.executeBatch(List.of(staged(file)), false,
				Capabilities.Trash.NOOP, inspector, () -> null);
		assertEquals(0, nullMounts.succeeded());
		assertEquals(1, nullMounts.failures().size());
		assertTrue(nullMounts.failures().getFirst().contains("cannot verify mount points (NullPointerException)"));

		DeleteResult boomMounts = DeleteWorker.executeBatch(List.of(staged(file)), false,
				Capabilities.Trash.NOOP, inspector, () -> {
					throw new IllegalStateException("aname=drvfs;secret=token");
				});
		assertEquals(0, boomMounts.succeeded());
		assertEquals(1, boomMounts.failures().size());
		assertTrue(boomMounts.failures().getFirst().contains("cannot verify mount points (IllegalStateException)"));
		assertFalse(boomMounts.failures().getFirst().contains("secret=token"));
		assertTrue(inspector.visited.isEmpty());
		assertEquals("keep", Files.readString(file));
	}

	@Test
	void blankDotDotAndWindowsTrailingDotOrSpaceSegmentsAreRefusedInBothModes() throws IOException {
		Path siblingDir = Files.createDirectory(parent.resolve("dir"));
		Path siblingKeep = Files.writeString(siblingDir.resolve("victim.txt"), "SIBLING");
		List<Path> trashed = new ArrayList<>();
		Capabilities.Trash recordingTrash = new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) {
				trashed.add(path);
			}
		};
		RecordingInspector inspector = new RecordingInspector();

		List<StagedItem> localAmbiguous = List.of(
				new StagedItem(false, Path.of(""), 0, null, null),
				new StagedItem(true, parent.resolve("."), 0, null, null),
				new StagedItem(true, parent.resolve(".."), 0, null, null),
				new StagedItem(true, parent.resolve("other").resolve("..").resolve("dir"), 0, null, null));
		for (boolean useTrash : List.of(true, false)) {
			DeleteResult res = DeleteWorker.executeBatch(
					localAmbiguous, useTrash, recordingTrash, inspector, Set::of, true);
			assertEquals(0, res.succeeded());
			assertEquals(localAmbiguous.size(), res.failures().size());
			assertTrue(res.failures().stream().allMatch(m -> m.contains("ambiguous path")));
		}
		assertTrue(trashed.isEmpty());
		assertTrue(inspector.visited.isEmpty());
		assertEquals("SIBLING", Files.readString(siblingKeep));

		// Isolated ZipFS exercises trailing-dot and trailing-space segments deterministically on every host OS
		// (Windows Path.of rejects trailing spaces with InvalidPathException).
		try (FileSystem fs = FileSystems.newFileSystem(parent.resolve("win-segments.zip"), Map.of("create", "true"))) {
			Path clean = Files.writeString(Files.createDirectory(fs.getPath("/dir")).resolve("victim.txt"), "SIBLING");
			Path dottedParentFile = Files.writeString(
					Files.createDirectory(fs.getPath("/dir.")).resolve("victim.txt"), "DOTTED");
			Path spacedParentFile = Files.writeString(
					Files.createDirectory(fs.getPath("/dir ")).resolve("victim.txt"), "SPACED");
			Path dottedLeaf = Files.writeString(fs.getPath("/work."), "LEAF_DOT");
			Path spacedLeaf = Files.writeString(fs.getPath("/work "), "LEAF_SPACE");

			List<StagedItem> winAmbiguous = List.of(
					staged(dottedParentFile), staged(spacedParentFile), staged(dottedLeaf), staged(spacedLeaf));
			for (boolean useTrash : List.of(true, false)) {
				DeleteResult winRes = DeleteWorker.executeBatch(
						winAmbiguous, useTrash, recordingTrash, inspector, Set::of, true);
				assertEquals(0, winRes.succeeded());
				assertEquals(winAmbiguous.size(), winRes.failures().size());
			}
			assertTrue(trashed.isEmpty());
			assertTrue(inspector.visited.isEmpty());
			assertEquals("SIBLING", Files.readString(clean));

			// Defense-in-depth (#82): clean staged folder containing a trailing-dot or trailing-space child refuses
			// that child under Windows rules before touching attributes/inspector and preserves the enclosing folder.
			// (ZipFileStore instances are per-path and unequal, so classify ZipFS owned entries directly here.)
			RecordingInspector zipInspector = new RecordingInspector() {
				@Override
				DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
					return DeleteClassification.OWNED_ENTRY;
				}
			};
			Path cleanSelected = Files.createDirectory(fs.getPath("/selected"));
			Path okChild = Files.writeString(cleanSelected.resolve("ok.txt"), "remove");
			Path dottedChild = Files.writeString(cleanSelected.resolve("nested."), "keep-dot");
			DeleteResult nestedWin = DeleteWorker.executeBatch(
					List.of(staged(cleanSelected)), false, Capabilities.Trash.NOOP, zipInspector, Set::of, true);
			assertRefused(nestedWin, dottedChild);
			assertFalse(Files.exists(okChild));
			assertTrue(Files.exists(dottedChild));
			assertTrue(Files.isDirectory(cleanSelected));
			assertEquals(Set.of(cleanSelected, okChild), Set.copyOf(zipInspector.visited));

			// Under POSIX rules (windowsPathRules = false), trailing dots and spaces are distinct legal filenames.
			DeleteResult posixRes = DeleteWorker.executeBatch(
					List.of(staged(dottedLeaf), staged(spacedLeaf)), false,
					Capabilities.Trash.NOOP, DefaultFileInspector.INSTANCE, Set::of, false);
			assertEquals(2, posixRes.succeeded(), posixRes.failures().toString());
			assertFalse(Files.exists(dottedLeaf));
			assertFalse(Files.exists(spacedLeaf));
			assertEquals("SIBLING", Files.readString(clean));
		}
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void windowsRealNtfsDottedParentSymlinkAndJunctionPreserveSiblingsAndTargets() throws Exception {
		Path box = Files.createDirectory(parent.resolve("ntfs-box"));
		Path cleanDir = Files.createDirectory(box.resolve("dir"));
		Path cleanVictim = Files.writeString(cleanDir.resolve("victim.txt"), "SIBLING");
		String verbatimDottedDir = "\\\\?\\" + box + "\\dir.";
		String verbatimDottedFile = verbatimDottedDir + "\\victim.txt";
		Path linkToDotted = box.resolve("link-to-dotted");
		Path junctionTarget = Files.createDirectory(box.resolve("junction-target"));
		Path junctionKeep = Files.writeString(junctionTarget.resolve("keep.txt"), "JUNCTION_KEEP");
		Path junctionHolder = Files.createDirectory(box.resolve("with-junction"));
		Path junction = junctionHolder.resolve("junc");

		runCmd("mkdir", verbatimDottedDir);
		try {
			runCmd("echo DOTTED> \"" + verbatimDottedFile + "\"");

			// P1-A: Staged path with enclosing "dir." segment must be refused in both Trash and permanent modes
			// before Win32 strips "dir." to "dir" and deletes cleanDir\victim.txt.
			Path stagedDottedFile = Path.of(box.toString(), "dir.", "victim.txt");
			Path stagedDottedDir = Path.of(box.toString(), "dir.");
			List<Path> trashed = new ArrayList<>();
			Capabilities.Trash recordingTrash = new Capabilities.Trash() {
				@Override
				public void moveToTrash(Path path) {
					trashed.add(path);
				}
			};
			RecordingInspector inspector = new RecordingInspector();
			for (boolean useTrash : List.of(true, false)) {
				DeleteResult p1a = DeleteWorker.executeBatch(
						List.of(new StagedItem(false, stagedDottedFile, 0, null, null),
								new StagedItem(true, stagedDottedDir, 0, null, null)),
						useTrash, recordingTrash, inspector, Set::of);
				assertEquals(0, p1a.succeeded());
				assertEquals(2, p1a.failures().size());
			}
			assertTrue(trashed.isEmpty());
			assertTrue(inspector.visited.isEmpty());
			assertEquals("SIBLING", Files.readString(cleanVictim));

			// P1-B: Clean staged path passing through a directory symlink whose target ends in '.' ("dir.")
			// resolves to "...\dir.\victim.txt" via parent.toRealPath() and must also be refused before deletion.
			Path probeLink = box.resolve("probe-link");
			symlink(probeLink, cleanDir);
			Files.delete(probeLink);
			runCmd("mklink", "/D", linkToDotted.toString(), "dir.");
			Path cleanThroughSymlink = linkToDotted.resolve("victim.txt");
			DeleteResult p1b = DeleteWorker.executeBatch(
					List.of(new StagedItem(false, cleanThroughSymlink, 0, null, null)),
					false, Capabilities.Trash.NOOP, DefaultFileInspector.INSTANCE, Set::of);
			assertRefused(p1b, cleanThroughSymlink);
			assertEquals("SIBLING", Files.readString(cleanVictim));

			// Unprivileged Windows directory junction: never traverse into junctionTarget.
			runCmd("mklink", "/J", junction.toString(), junctionTarget.toString());
			DeleteResult juncRes = DeleteWorker.executeBatch(
					List.of(staged(junctionHolder)), false, Capabilities.Trash.NOOP);
			assertRefused(juncRes, junction);
			assertEquals("JUNCTION_KEEP", Files.readString(junctionKeep));
			assertTrue(Files.isDirectory(junctionHolder));
		} finally {
			Files.deleteIfExists(linkToDotted);
			Files.deleteIfExists(junction);
			new ProcessBuilder("cmd.exe", "/c", "rmdir", "/s", "/q", verbatimDottedDir)
					.start().waitFor(10, TimeUnit.SECONDS);
		}
	}

	@Test
	void vanishedDescendantIsIgnoredAndBareFileSystemExceptionIncludesTypeName() throws IOException {
		Path selected = Files.createDirectory(parent.resolve("selected"));
		Path keepDeleting = Files.writeString(selected.resolve("a.txt"), "a");
		Path vanishes = Files.writeString(selected.resolve("b.txt"), "b");
		RecordingInspector vanishingInspector = new RecordingInspector() {
			@Override
			DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
				if (entry.equals(keepDeleting)) {
					try {
						Files.deleteIfExists(vanishes);
					} catch (IOException ex) {
						throw new UncheckedIOException(ex);
					}
				}
				return super.classify(entry, attrs);
			}
		};

		DeleteResult ok = permanent(staged(selected), vanishingInspector, Set::of);
		assertEquals(1, ok.succeeded(), ok.failures().toString());
		assertFalse(Files.exists(selected));

		// Bare FileSystemException(file) (with null reason) includes the exception simple name for user clarity.
		Path locked = Files.writeString(parent.resolve("locked.txt"), "locked");
		FileInspector denyingInspector = new RecordingInspector() {
			@Override
			public DeleteClassification classifyForPermanentDelete(
					Path root, FileStore parentStore, long parentDev, Set<Path> mounts, Path entry,
					BasicFileAttributes attrs) {
				throw new UncheckedIOException(new AccessDeniedException(entry.toString()));
			}
		};
		DeleteResult denied = permanent(staged(locked), denyingInspector, Set::of);
		assertRefused(denied, locked);

		Capabilities.Trash denyingTrash = new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) throws IOException {
				throw new AccessDeniedException(path.toString());
			}
		};
		DeleteResult trashDenied = DeleteWorker.executeBatch(
				List.of(staged(locked)), true, denyingTrash, DefaultFileInspector.INSTANCE, Set::of);
		assertRefused(trashDenied, locked);
		assertTrue(trashDenied.failures().getFirst().contains("AccessDeniedException: "),
				trashDenied.failures().toString());
	}

	private static void runCmd(String... commandArgs) throws Exception {
		List<String> cmd = new ArrayList<>();
		cmd.add("cmd.exe");
		cmd.add("/c");
		cmd.addAll(List.of(commandArgs));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		String out = new String(p.getInputStream().readAllBytes());
		assertTrue(p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0,
				"Command failed (" + cmd + "): " + out);
	}

	private static StagedItem staged(Path path) {
		return new StagedItem(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS), path, 0, null, null);
	}

	private static DeleteResult permanent(StagedItem item, FileInspector inspector, Mounts mounts) {
		return DeleteWorker.executeBatch(List.of(item), false, Capabilities.Trash.NOOP, inspector, mounts);
	}

	private static void assertRefused(DeleteResult result, Path blocked) {
		assertEquals(0, result.succeeded());
		assertEquals(1, result.failures().size());
		assertTrue(result.failures().getFirst().contains(blocked.toString()), result.failures().toString());
	}

	private static class RecordingInspector implements FileInspector {
		final List<Path> visited = new ArrayList<>();
		Path root;
		FileStore parentStore;
		long parentDev;
		Set<Path> mounts;

		@Override
		public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
			throw new AssertionError("Permanent deletion must not use the table listing");
		}

		@Override
		public DeleteClassification classifyForPermanentDelete(
				Path root, FileStore parentStore, long parentDev, Set<Path> mounts, Path entry,
				BasicFileAttributes attrs) {
			visited.add(entry);
			this.root = root;
			this.parentStore = parentStore;
			this.parentDev = parentDev;
			this.mounts = mounts;
			return classify(entry, attrs);
		}

		DeleteClassification classify(Path entry, BasicFileAttributes attrs) {
			return DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
					root, parentStore, parentDev, mounts, entry, attrs);
		}
	}
}
