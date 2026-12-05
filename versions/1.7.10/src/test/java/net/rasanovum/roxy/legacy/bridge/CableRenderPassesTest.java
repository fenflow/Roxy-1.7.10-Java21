package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class CableRenderPassesTest {

    @Test
    public void capturesCableAndTranslucentFacadeAfterNativeAlphaPass() throws Exception {
        Helper helper = new Helper();
        CableRenderPasses.render(helper, pass -> helper.select(pass, true), helper::draw);
        assertEquals(Arrays.asList(0, 1), helper.selected);
        assertEquals(Arrays.asList(0, 1), helper.drawn);
        helper.assertRestored();
    }

    @Test
    public void skipsAlphaGeometryWhenTheBlockRejectsThePass() throws Exception {
        Helper helper = new Helper();
        CableRenderPasses.render(helper, pass -> helper.select(pass, pass == 0), helper::draw);
        assertEquals(Arrays.asList(0, 1), helper.selected);
        assertEquals(Collections.singletonList(0), helper.drawn);
        helper.assertRestored();
    }

    @Test
    public void restoresNativeCountersWhenTheRendererOrPassSelectorThrows() throws Exception {
        RuntimeException failure = new IllegalStateException("part render failed");
        for (boolean failOnSelect : new boolean[] { true, false }) {
            Helper helper = new Helper();
            try {
                CableRenderPasses.render(helper, pass -> {
                    helper.select(pass, true);
                    if (failOnSelect && pass == 1) throw failure;
                    return true;
                }, () -> {
                    helper.draw();
                    if (!failOnSelect && helper.currentPass == 1) throw failure;
                });
                fail("Expected the part exception to propagate");
            } catch (RuntimeException expected) {
                assertSame(failure, expected);
            }
            helper.assertRestored();
        }
    }

    private static final class Helper {

        private int currentPass = 1;
        private int renderingForPass = 1;
        private int itemsRendered = 19;
        final List<Integer> selected = new ArrayList<Integer>();
        final List<Integer> drawn = new ArrayList<Integer>();

        boolean select(int pass, boolean allowed) {
            // BlockCableBus.canRenderInPass calls BusRenderHelper.setPass even for a rejected pass.
            currentPass = pass;
            renderingForPass = 0;
            itemsRendered = 0;
            selected.add(pass);
            return allowed;
        }

        void draw() {
            assertEquals(0, renderingForPass);
            assertEquals(0, itemsRendered);
            drawn.add(currentPass);
            renderingForPass = 1;
            itemsRendered++;
        }

        void assertRestored() {
            assertEquals(1, currentPass);
            assertEquals(1, renderingForPass);
            assertEquals(19, itemsRendered);
        }
    }
}
