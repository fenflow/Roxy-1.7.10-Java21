package net.rasanovum.roxy.legacy.terrain;

import static org.junit.Assert.*;

import org.junit.Test;

public class ContextBorderTest {

    @Test
    public void directRangesSurviveEvenWhenNoNeighborsDependOnThem() {
        assertEquals(0xe0, ObservedChunk.changedSections(null, 0, 0, 5, 7, 4, 8));
        assertEquals(0, ObservedChunk.changedSections(null, 1, 0, 5, 7, 4, 8));
        assertEquals(0, ObservedChunk.changedSections(new int[16], 0, -1, 5, 7, 4, 8));
        assertEquals(0xffff, ObservedChunk.changedSections(null, 0, 0, -3, 18, 0, 15));
        assertEquals(0, ObservedChunk.borderDirections(-7, 39, 8));
    }

    @Test
    public void horizontalFacesAndDiagonalsAreDirectionalAtNegativeCoordinates() {
        int[] sections = new int[16];
        sections[6] = ObservedChunk.borderDirections(-16, 105, -1); // west and south corner
        sections[7] = ObservedChunk.borderDirections(-1, 119, -8); // east face only
        assertEquals(1 << 6, ObservedChunk.changedSections(sections, -1, 1, 6, 7, 6, 7));
        assertEquals(1 << 6, ObservedChunk.changedSections(sections, -1, 0, 6, 7, 6, 7));
        assertEquals(1 << 6, ObservedChunk.changedSections(sections, 0, 1, 6, 7, 6, 7));
        assertEquals(1 << 7, ObservedChunk.changedSections(sections, 1, 0, 6, 7, 6, 7));
        assertEquals(0, ObservedChunk.changedSections(sections, 1, 1, 6, 7, 6, 7));
        sections[6] = 0; // recaptured after removing the last contextual block on that border
        assertEquals(0, ObservedChunk.changedSections(sections, -1, 1, 6, 7, 6, 7));
    }

    @Test
    public void verticalAndThreeAxisNeighborsRequireTheCorrespondingEdgeOrCorner() {
        int[] sections = new int[16];
        sections[2] = ObservedChunk.borderDirections(15, 47, 0); // points up into section 3
        sections[4] = ObservedChunk.borderDirections(15, 64, 8); // points down into section 3
        assertEquals(0x1c, ObservedChunk.changedSections(sections, 0, 0, 3, 3, 2, 4));
        assertEquals(0x14, ObservedChunk.changedSections(sections, 1, 0, 3, 3, 2, 4));
        assertEquals(0x04, ObservedChunk.changedSections(sections, 1, -1, 3, 3, 2, 4));
        assertEquals(0, ObservedChunk.changedSections(sections, -1, 0, 3, 3, 2, 4));
        assertEquals(0x08, ObservedChunk.changedSections(sections, 0, 0, 3, 3, 3, 3));
        sections[2] = ObservedChunk.borderDirections(15, 36, 0); // same corner, away from top
        assertEquals(0, ObservedChunk.changedSections(sections, 1, -1, 3, 3, 2, 4));
    }
}
