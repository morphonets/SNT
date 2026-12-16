/*-
 * #%L
 * Fiji distribution of ImageJ for the life sciences.
 * %%
 * Copyright (C) 2010 - 2026 Fiji developers.
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-3.0.html>.
 * #L%
 */

package sc.fiji.snt;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StreamCorruptedException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import sc.fiji.snt.util.SNTPoint;

/**
 * On-disk store of re-traced paths, so an interrupted batch (see {@link AStarRefiner}) can be resumed without
 * repeating finished work. Entries are content-addressed: the key is a hash of the image source, the search
 * settings, the search domain and the input nodes, so a changed input is simply a cache miss and no session
 * bookkeeping is needed. Each entry is a separate small file, written atomically (temporary file, then rename),
 * so a crash can only lose the entries being written. Reads are tolerant: a truncated or corrupt file is treated
 * as a miss and removed. Thread-safe.
 */
public class RetraceCache {

	/** Bump whenever a change to the search can alter its output */
	static final int ALGORITHM_REVISION = 1;
	private static final int MAGIC = 0x52544331; // "RTC1"
	private static final String EXT = ".rtc";

	/** Name of the folder, inside the workspace directory, holding the caches of all image sources */
	public static final String FOLDER_NAME = "retrace";
	/** Default age (days) after which unused entries are removed by {@link #prune(File, int)} */
	public static final int DEFAULT_MAX_AGE_DAYS = 30;

	private final File dir;
	private final AtomicInteger hits = new AtomicInteger();
	private final AtomicInteger stored = new AtomicInteger();

	/**
	 * Creates a cache for a given image source.
	 *
	 * @param rootDir           the parent folder (e.g., a subfolder of the workspace directory). Created if needed
	 * @param sourceFingerprint identifies the image source, e.g., {@link SNT#getSourceFingerprint()}. Entries of
	 *                          other sources are kept in separate subfolders
	 * @throws IOException if the folder cannot be created
	 */
	public RetraceCache(final File rootDir, final String sourceFingerprint) throws IOException {
		Objects.requireNonNull(sourceFingerprint, "Source fingerprint is null: the image source cannot be identified");
		dir = new File(rootDir, hash(sourceFingerprint).substring(0, 16));
		Files.createDirectories(dir.toPath());
	}

	private RetraceCache(final File dir) {
		this.dir = dir;
	}

	/**
	 * Opens the cache of an image source only if it already exists, without creating any folder
	 *
	 * @param rootDir           the folder holding the caches, see {@link #folderIn(File)} (may be null)
	 * @param sourceFingerprint identifies the image source, see {@link #RetraceCache(File, String)}
	 * @return the cache, or null if nothing has been saved for the source
	 */
	public static RetraceCache peek(final File rootDir, final String sourceFingerprint) {
		if (rootDir == null) return null;
		Objects.requireNonNull(sourceFingerprint, "Source fingerprint is null: the image source cannot be identified");
		final File d = new File(rootDir, hash(sourceFingerprint).substring(0, 16));
		return d.isDirectory() ? new RetraceCache(d) : null;
	}

	/**
	 * Checks if a result is saved, without reading it
	 *
	 * @param key the key from {@link #key}
	 * @return true if an entry exists (it may still turn out to be invalid when read)
	 */
	public boolean contains(final String key) {
		return new File(dir, key + EXT).isFile();
	}

	/** @return the number of results saved for this image source */
	public int size() {
		final File[] files = dir.listFiles((d, name) -> name.endsWith(EXT));
		return (files == null) ? 0 : files.length;
	}

	/**
	 * Gets the folder holding the caches of all image sources
	 *
	 * @param workspaceDir the workspace directory
	 * @return the folder (not necessarily existing)
	 */
	public static File folderIn(final File workspaceDir) {
		return new File(workspaceDir, FOLDER_NAME);
	}

	/**
	 * Deletes entries (of any image source) that have not been used for a given time. An entry is "used" when it is
	 * written or served. Files not created by this class are never touched, and emptied source folders are removed.
	 *
	 * @param rootDir    the folder holding the caches, see {@link #folderIn(File)}
	 * @param maxAgeDays the maximum age, in days
	 * @return the number of files deleted
	 */
	public static int prune(final File rootDir, final int maxAgeDays) {
		final long cutoff = System.currentTimeMillis() - maxAgeDays * 24L * 60L * 60L * 1000L;
		return deleteEntries(rootDir, cutoff);
	}

	/**
	 * Deletes all entries of all image sources
	 *
	 * @param rootDir the folder holding the caches, see {@link #folderIn(File)}
	 * @return the number of files deleted
	 */
	public static int clearAll(final File rootDir) {
		return deleteEntries(rootDir, Long.MAX_VALUE);
	}

	/**
	 * Gets the disk space used by all entries of all image sources
	 *
	 * @param rootDir the folder holding the caches, see {@link #folderIn(File)}
	 * @return the size in bytes
	 */
	public static long sizeOf(final File rootDir) {
		long size = 0;
		final File[] subDirs = (rootDir == null) ? null : rootDir.listFiles(File::isDirectory);
		if (subDirs == null) return 0;
		for (final File subDir : subDirs) {
			final File[] files = subDir.listFiles(RetraceCache::isOwnFile);
			if (files != null) for (final File f : files) size += f.length();
		}
		return size;
	}

	private static boolean isOwnFile(final File f) {
		final String name = f.getName();
		return f.isFile() && (name.endsWith(EXT) || name.contains(".tmp-"));
	}

	private static int deleteEntries(final File rootDir, final long modifiedBefore) {
		int deleted = 0;
		final File[] subDirs = (rootDir == null) ? null : rootDir.listFiles(File::isDirectory);
		if (subDirs == null) return 0;
		for (final File subDir : subDirs) {
			final File[] files = subDir.listFiles(RetraceCache::isOwnFile);
			if (files != null) {
				for (final File f : files) {
					if (f.lastModified() < modifiedBefore && f.delete()) deleted++;
				}
			}
			//noinspection ResultOfMethodCallIgnored
			subDir.delete(); // succeeds only if empty
		}
		return deleted;
	}

	/** @return the folder holding this cache's entries */
	public File getDirectory() {
		return dir;
	}

	/**
	 * Computes the key of a re-trace.
	 *
	 * @param settingsFingerprint see {@link SNT.SearchSettingsSnapshot#fingerprint()}
	 * @param domainTag           see {@link SNT#getSearchDomainTag(boolean)}
	 * @param nodes               the input nodes (waypoints)
	 * @param quantum             coordinates are rounded to multiples of this value (same units as nodes) so that
	 *                            tiny differences (e.g., from a text round trip) do not change the key
	 * @return the key
	 */
	public static String key(final String settingsFingerprint, final String domainTag,
							 final List<? extends SNTPoint> nodes, final double quantum) {
		final ByteArrayOutputStream bos = new ByteArrayOutputStream();
		try (final DataOutputStream out = new DataOutputStream(bos)) {
			out.writeInt(ALGORITHM_REVISION);
			out.writeUTF(settingsFingerprint);
			out.writeUTF(domainTag);
			out.writeInt(nodes.size());
			for (final SNTPoint n : nodes) {
				out.writeLong(Math.round(n.getX() / quantum));
				out.writeLong(Math.round(n.getY() / quantum));
				out.writeLong(Math.round(n.getZ() / quantum));
			}
		} catch (final IOException ignored) {
			// in-memory stream
		}
		return hash(bos.toByteArray());
	}

	/**
	 * Retrieves a stored result.
	 *
	 * @param key the key from {@link #key}
	 * @return the nodes of the stored path, each {@code {x, y, z}}, or null if there is no valid entry
	 */
	public List<double[]> get(final String key) {
		final File f = new File(dir, key + EXT);
		if (!f.isFile()) return null;
		try (final DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(
				Files.newInputStream(f.toPath())))) {
			if (in.readInt() != MAGIC) throw new StreamCorruptedException("bad magic");
			final int n = in.readInt();
			if (n < 1 || (long) n * 24 + 12 != f.length()) throw new StreamCorruptedException("bad length");
			final CRC32 crc = new CRC32();
			final byte[] buf = new byte[24];
			final List<double[]> nodes = new ArrayList<>(n);
			for (int i = 0; i < n; i++) {
				in.readFully(buf);
				crc.update(buf, 0, 24);
				final java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf);
				nodes.add(new double[]{bb.getDouble(), bb.getDouble(), bb.getDouble()});
			}
			if (in.readInt() != (int) crc.getValue()) throw new StreamCorruptedException("bad checksum");
			hits.incrementAndGet();
			//noinspection ResultOfMethodCallIgnored
			f.setLastModified(System.currentTimeMillis()); // keep entries in use from being pruned
			return nodes;
		} catch (final StreamCorruptedException | EOFException | RuntimeException ex) {
			SNTUtils.log("RetraceCache: discarding invalid entry " + f.getName() + " (" + ex.getMessage() + ")");
			//noinspection ResultOfMethodCallIgnored
			f.delete();
			return null;
		} catch (final IOException ex) {
			// Possibly transient (e.g., network drive): a miss, but the entry may be fine
			SNTUtils.log("RetraceCache: could not read " + f.getName() + " (" + ex.getMessage() + ")");
			return null;
		}
	}

	/**
	 * Stores a result. Failures to write are logged and otherwise ignored: the cache is an optimization.
	 *
	 * @param key   the key from {@link #key}
	 * @param nodes the nodes of the path, each {@code {x, y, z}}
	 */
	public void put(final String key, final List<double[]> nodes) {
		final byte[] payload = new byte[nodes.size() * 24];
		final java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(payload);
		for (final double[] n : nodes) {
			bb.putDouble(n[0]).putDouble(n[1]).putDouble(n[2]);
		}
		final CRC32 crc = new CRC32();
		crc.update(payload);
		final ByteArrayOutputStream bos = new ByteArrayOutputStream(payload.length + 16);
		try (final DataOutputStream out = new DataOutputStream(bos)) {
			out.writeInt(MAGIC);
			out.writeInt(nodes.size());
			out.write(payload);
			out.writeInt((int) crc.getValue());
		} catch (final IOException ignored) {
			// in-memory stream
		}
		if (writeAtomically(new File(dir, key + EXT), bos.toByteArray())) stored.incrementAndGet();
	}

	/** @return the number of results served from this cache so far */
	public int getHits() {
		return hits.get();
	}

	/** @return the number of results stored by this instance so far */
	public int getStored() {
		return stored.get();
	}

	/** Deletes all entries of this cache */
	public void clear() {
		final File[] files = dir.listFiles();
		if (files == null) return;
		for (final File f : files) {
			if (f.getName().endsWith(EXT) || f.getName().contains(".tmp-")) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
		hits.set(0);
		stored.set(0);
	}

	private boolean writeAtomically(final File target, final byte[] data) {
		final File tmp = new File(dir, target.getName() + ".tmp-" + UUID.randomUUID());
		try {
			try (final FileOutputStream fos = new FileOutputStream(tmp)) {
				fos.write(data);
				fos.getFD().sync();
			}
			try {
				Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
			} catch (final AtomicMoveNotSupportedException ex) {
				Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
			return true;
		} catch (final IOException ex) {
			SNTUtils.log("RetraceCache: could not write " + target.getName() + " (" + ex.getMessage() + ")");
			//noinspection ResultOfMethodCallIgnored
			tmp.delete();
			return false;
		}
	}

	private static String hash(final String s) {
		return hash(s.getBytes(StandardCharsets.UTF_8));
	}

	private static String hash(final byte[] bytes) {
		try {
			final byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
			final StringBuilder sb = new StringBuilder(d.length * 2);
			for (final byte b : d) sb.append(String.format("%02x", b));
			return sb.toString();
		} catch (final NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
