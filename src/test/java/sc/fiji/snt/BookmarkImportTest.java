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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import org.junit.Test;

/**
 * Tests for reading markers from CSV files, see {@code BookmarkModel#readFromFile}
 */
public class BookmarkImportTest {

	private static String write(final String content) throws IOException {
		final File f = File.createTempFile("markers", ".csv");
		f.deleteOnExit();
		Files.writeString(f.toPath(), content);
		return f.getAbsolutePath();
	}

	@Test
	public void testPlainPixelTableWithSlice() throws IOException {
		final String path = write("X,Y,Slice\n1,2,3\n4,5,6\n");
		final List<Bookmark> bookmarks = new BookmarkModel(true).readFromFile(path,
				p -> new double[] { p[0] * 2 + 10, p[1] * 2, p[2] * 2 });
		assertEquals(2, bookmarks.size());
		assertEquals(12, bookmarks.get(0).x, 1e-9);
		assertEquals(4, bookmarks.get(0).y, 1e-9);
		assertEquals(4, bookmarks.get(0).z, 1e-9); // Slice is 1-based
		assertEquals("Marker001", bookmarks.get(0).label);
		assertEquals("Marker002", bookmarks.get(1).label);
	}

	@Test
	public void testMissingZIsZeroWithConverter() throws IOException {
		final String path = write("x,y\n1,2\n");
		final List<Bookmark> bookmarks = new BookmarkModel(true).readFromFile(path, p -> p);
		assertEquals(1, bookmarks.size());
		assertEquals(0, bookmarks.get(0).z, 1e-9);
	}

	@Test
	public void testMissingZIsAnErrorWithoutConverter() throws IOException {
		final String path = write("X,Y\n1,2\n");
		assertThrows(IOException.class, () -> new BookmarkModel(true).readFromFile(path, null));
	}

	@Test
	public void testMarkerTableLayoutIsKept() throws IOException {
		final String path = write("Tag,Label,X,Y,Z,C,T,Size\n#FF0000,Soma,1,2,3,-,2,5\n");
		final List<Bookmark> bookmarks = new BookmarkModel(true).readFromFile(path, p -> p);
		assertEquals(1, bookmarks.size());
		assertEquals("Soma", bookmarks.get(0).label);
		assertEquals(3, bookmarks.get(0).z, 1e-9);
		assertEquals(2, bookmarks.get(0).t);
		assertEquals(5f, bookmarks.get(0).size, 1e-6f);
		assertEquals(java.awt.Color.RED, bookmarks.get(0).getColor());
	}

	@Test
	public void testNonFiniteRowsAreSkipped() throws IOException {
		final String path = write("X,Y,Z\n1,2,3\nabc,2,3\n");
		assertEquals(1, new BookmarkModel(true).readFromFile(path, null).size());
	}
}
