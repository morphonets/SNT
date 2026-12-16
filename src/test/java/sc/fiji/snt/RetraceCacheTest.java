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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import sc.fiji.snt.util.PointInImage;

/** Tests for {@link RetraceCache} */
public class RetraceCacheTest {

	static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

	private File root;
	private RetraceCache cache;

	@Before
	public void setUp() throws IOException {
		root = Files.createTempDirectory("retrace-cache-test").toFile();
		root.deleteOnExit();
		cache = new RetraceCache(root, "image:a.tif|10x10x10");
	}

	private static List<PointInImage> input(final double dx) {
		final List<PointInImage> l = new ArrayList<>();
		l.add(new PointInImage(10.0003 + dx, 20.0003, 30.0003));
		l.add(new PointInImage(40.0003, 50.0003 + dx, 60.0003));
		return l;
	}

	private static List<double[]> result() {
		final List<double[]> l = new ArrayList<>();
		for (int i = 0; i < 50; i++) l.add(new double[]{i * 0.5, i * 1.5, i * 2.5});
		return l;
	}

	private String key() {
		return RetraceCache.key("settings", "stream", input(0), 1e-3);
	}

	private File entry(final String key) {
		return new File(cache.getDirectory(), key + ".rtc");
	}

	@Test
	public void testRoundTrip() {
		final String k = key();
		assertNull(cache.get(k));
		cache.put(k, result());
		final List<double[]> back = cache.get(k);
		assertNotNull(back);
		assertEquals(50, back.size());
		for (int i = 0; i < back.size(); i++) assertArrayEquals(result().get(i), back.get(i), 0d);
		assertEquals(1, cache.getHits());
		assertEquals(1, cache.getStored());
	}

	@Test
	public void testKeySensitivity() {
		final String base = key();
		assertEquals("same input", base, RetraceCache.key("settings", "stream", input(0), 1e-3));
		assertEquals("below quantum", base, RetraceCache.key("settings", "stream", input(1e-6), 1e-3));
		assertNotEquals("moved node", base, RetraceCache.key("settings", "stream", input(0.5), 1e-3));
		assertNotEquals("settings", base, RetraceCache.key("other", "stream", input(0), 1e-3));
		assertNotEquals("domain", base, RetraceCache.key("settings", "loaded:1x1x1@0,0,0", input(0), 1e-3));
	}

	@Test
	public void testTruncatedAndCorruptEntriesAreMisses() throws IOException {
		final String k = key();
		cache.put(k, result());
		final File f = entry(k);
		// flipped byte in the payload
		try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
			raf.seek(100);
			final int b = raf.read();
			raf.seek(100);
			raf.write(b ^ 0xFF);
		}
		assertNull(cache.get(k));
		assertFalse("invalid entry removed", f.exists());
		// truncated
		cache.put(k, result());
		try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
			raf.setLength(f.length() / 2);
		}
		assertNull(cache.get(k));
		// empty
		Files.write(f.toPath(), new byte[0]);
		assertNull(cache.get(k));
	}

	@Test
	public void testNoTemporaryFilesLeftBehind() {
		cache.put(key(), result());
		for (final String name : cache.getDirectory().list()) assertFalse(name, name.contains(".tmp-"));
	}

	@Test
	public void testNullSourceFingerprintIsRejected() throws IOException {
		try {
			new RetraceCache(root, null);
			fail("null fingerprint accepted");
		} catch (final NullPointerException expected) {
			// expected
		}
	}

	@Test
	public void testSourcesAreSeparated() throws IOException {
		final RetraceCache other = new RetraceCache(root, "image:b.tif|10x10x10");
		assertNotEquals(cache.getDirectory(), other.getDirectory());
		cache.put(key(), result());
		assertNull(other.get(key()));
	}

	@Test
	public void testClear() {
		cache.put(key(), result());
		cache.clear();
		assertNull(cache.get(key()));
		assertEquals(0, cache.getDirectory().list().length);
	}

	@Test
	public void testConcurrentWritersOfSameKey() throws Exception {
		final String k = key();
		final ExecutorService es = Executors.newFixedThreadPool(8);
		for (int i = 0; i < 32; i++) es.submit(() -> cache.put(k, result()));
		es.shutdown();
		assertTrue(es.awaitTermination(30, TimeUnit.SECONDS));
		assertNotNull(cache.get(k));
		for (final String name : cache.getDirectory().list()) assertFalse(name, name.contains(".tmp-"));
	}

	@Test
	public void testPruneRemovesOnlyOldOwnEntries() throws IOException {
		final String oldKey = key();
		final String newKey = RetraceCache.key("settings", "stream", input(5), 1e-3);
		cache.put(oldKey, result());
		cache.put(newKey, result());
		final long fortyDaysAgo = System.currentTimeMillis() - 40L * 24 * 3600 * 1000;
		assertTrue(entry(oldKey).setLastModified(fortyDaysAgo));
		final File foreign = new File(cache.getDirectory(), "notes.txt");
		Files.write(foreign.toPath(), new byte[]{1});
		assertTrue(foreign.setLastModified(fortyDaysAgo));
		assertEquals(1, RetraceCache.prune(root, 30));
		assertFalse(entry(oldKey).exists());
		assertTrue(entry(newKey).exists());
		assertTrue("foreign files are never touched", foreign.exists());
	}

	@Test
	public void testPruneRemovesEmptiedSourceFolders() {
		final String k = key();
		cache.put(k, result());
		assertTrue(entry(k).setLastModified(System.currentTimeMillis() - 40L * 24 * 3600 * 1000));
		assertEquals(1, RetraceCache.prune(root, 30));
		assertFalse(cache.getDirectory().exists());
	}

	@Test
	public void testHitRefreshesTimestamp() {
		final String k = key();
		cache.put(k, result());
		final long old = System.currentTimeMillis() - 40L * 24 * 3600 * 1000;
		assertTrue(entry(k).setLastModified(old));
		assertNotNull(cache.get(k));
		assertTrue(entry(k).lastModified() > old + 1000L * 3600 * 24);
		assertEquals(0, RetraceCache.prune(root, 30));
	}

	@Test
	public void testClearAllAndSize() throws IOException {
		final RetraceCache other = new RetraceCache(root, "image:b.tif|10x10x10");
		cache.put(key(), result());
		other.put(key(), result());
		assertEquals(2L * (50 * 24 + 12), RetraceCache.sizeOf(root));
		assertEquals(2, RetraceCache.clearAll(root));
		assertEquals(0, RetraceCache.sizeOf(root));
		assertEquals(0, RetraceCache.sizeOf(new File(root, "missing")));
	}

	@Test
	public void testPeekContainsAndSize() throws IOException {
		final File freshRoot = Files.createTempDirectory("retrace-cache-peek").toFile();
		freshRoot.deleteOnExit();
		assertNull(RetraceCache.peek(freshRoot, "image:c.tif"));
		assertNull(RetraceCache.peek(null, "image:c.tif"));
		assertEquals("peek must not create folders", 0, freshRoot.list().length);
		final String k = key();
		assertFalse(cache.contains(k));
		assertEquals(0, cache.size());
		cache.put(k, result());
		assertTrue(cache.contains(k));
		assertEquals(1, cache.size());
		final RetraceCache peeked = RetraceCache.peek(root, "image:a.tif|10x10x10");
		assertNotNull(peeked);
		assertTrue(peeked.contains(k));
	}
}
