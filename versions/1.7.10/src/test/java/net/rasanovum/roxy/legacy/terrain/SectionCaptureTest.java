package net.rasanovum.roxy.legacy.terrain;

import static org.junit.Assert.*;

import org.junit.Test;

public class SectionCaptureTest {

    @Test
    public void joinedEditsVisitTheEntireClippedRegionAndPreserveTheSubmittedSection() {
        SectionCapture.Region first = new SectionCapture.Region(-1, 3, 12, 1, 5, 14);
        SectionCapture.Region both = first.union(new SectionCapture.Region(1, 5, 14, 3, 7, 16));
        long[] previous = new long[4096];
        java.util.Arrays.fill(previous, 17);
        SectionCapture cells = new SectionCapture(both, previous);
        int columns = 0;
        do {
            columns++;
            for (int y = cells.region.minY; y <= cells.region.maxY; y++)
                cells.put(cells.x + 16 * (cells.z + 16 * y), 8);
        } while (cells.advanceColumn());
        assertEquals(16, columns);
        long[] next = cells.changedData();
        for (int i = 0; i < previous.length; i++) {
            int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
            assertEquals(x <= 3 && y >= 3 && y <= 7 && z >= 12 ? 8 : 17, next[i]);
            assertEquals(17, previous[i]);
        }
    }

    @Test
    public void identicalEditRequiresNoSubmissionAndColdCaptureAlwaysScansEveryColumn() {
        SectionCapture.Region corner = new SectionCapture.Region(15, 15, 15, 16, 16, 16);
        SectionCapture same = new SectionCapture(corner, new long[4096]);
        same.put(4095, 0);
        assertFalse(same.advanceColumn());
        assertNull(same.changedData());
        SectionCapture cold = new SectionCapture(corner, null);
        int columns = 1;
        while (cold.advanceColumn()) columns++;
        assertEquals(256, columns);
        assertEquals(4096, cold.changedData().length);
    }
}
