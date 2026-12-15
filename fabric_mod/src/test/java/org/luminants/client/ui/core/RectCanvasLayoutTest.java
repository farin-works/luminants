package org.luminants.client.ui.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RectCanvasLayoutTest {
    private static void assertContained(Rect outer, Rect inner) {
        assertTrue(inner.x() >= outer.x() - 1e-7);
        assertTrue(inner.y() >= outer.y() - 1e-7);
        assertTrue(inner.right() <= outer.right() + 1e-7);
        assertTrue(inner.bottom() <= outer.bottom() + 1e-7);
    }

    @Test
    void rectClipsAndHitsHalfOpenEdgesWithoutDoubleSelection() {
        Rect left = new Rect(10, 20, 40, 30);
        Rect right = new Rect(50, 20, 30, 30);
        assertTrue(left.contains(10, 20));
        assertTrue(left.contains(49.999, 49.999));
        assertFalse(left.contains(50, 25));
        assertTrue(right.contains(50, 25));
        assertFalse(left.intersects(right));
        assertTrue(left.intersect(right).isEmpty());
        assertEquals(new Rect(25, 25, 25, 25), left.intersect(new Rect(25, 25, 50, 50)));
        assertEquals(new Rect(15, 25, 30, 20), left.inset(5, 5));
        assertThrows(IllegalArgumentException.class, () -> new Rect(0, 0, -1, 4));
        assertThrows(IllegalArgumentException.class, () -> new Rect(Double.NaN, 0, 1, 1));
    }

    @Test
    void referenceFitsDesktopAndUltrawideWithoutDistortion() {
        for (int[] size : new int[][]{{1280, 720}, {1920, 1080}, {2560, 1440}, {3440, 1440}}) {
            CanvasTransform transform = CanvasTransform.fit(size[0], size[1], Insets.NONE);
            assertFalse(transform.compact());
            assertEquals(size[1] / 1080.0, transform.scale(), 1e-10);
            assertEquals(1080 * transform.scale(), transform.frame().height(), 1e-8);
            Rect original = new Rect(80, 48, 300, 64);
            Rect restored = transform.toReference(transform.toGui(original));
            assertEquals(original.x(), restored.x(), 1e-8);
            assertEquals(original.y(), restored.y(), 1e-8);
            assertEquals(original.width(), restored.width(), 1e-8);
            assertEquals(original.height(), restored.height(), 1e-8);
            assertTrue(transform.safeBounds().contains(transform.toGuiX(960), transform.toGuiY(540)));
        }
        CanvasTransform ultrawide = CanvasTransform.fit(3440, 1440, Insets.NONE);
        assertEquals(440, ultrawide.frame().x(), 1e-8);
        assertEquals(0, ultrawide.frame().y(), 1e-8);
        assertTrue(ultrawide.toReferenceX(0) < 0);
    }

    @Test
    void safeInsetsAndCompactCompositionStayOnReferenceCanvas() {
        CanvasTransform compact = CanvasTransform.fit(960, 540, new Insets(20, 12, 20, 12));
        assertTrue(compact.compact());
        assertEquals(20, compact.safeBounds().x());
        assertEquals(12, compact.safeBounds().y());
        assertContained(compact.safeBounds(), compact.frame());
        UiLayout.Frames layout = UiLayout.layout(compact);
        assertTrue(layout.compact());
        assertEquals(48, layout.profile().height());
        assertTrue(layout.profile().y() < layout.hero().y()); // profile moved to header
        assertTrue(layout.scrollViewport().height() < layout.hero().height());
        assertContained(layout.safe(), layout.primaryAction());
        assertContained(layout.safe(), layout.scene());
        assertTrue(layout.hero().right() <= layout.scene().x()); // no text on player face
        assertThrows(IllegalArgumentException.class,
                () -> CanvasTransform.fit(120, 50, new Insets(60, 10, 60, 10)));
    }

    @Test
    void regularLayoutUsesTwelveColumnsWithSeparateTextAndPlayerScene() {
        UiLayout.Frames layout = UiLayout.layout(CanvasTransform.fit(1920, 1080, Insets.NONE));
        assertFalse(layout.compact());
        assertEquals(new Rect(80, 48, 1760, 984), layout.safe());
        assertTrue(layout.hero().right() < layout.scene().x());
        assertTrue(layout.scene().right() < layout.profile().x());
        for (Rect block : new Rect[]{layout.header(), layout.hero(), layout.scene(),
                layout.profile(), layout.primaryAction(), layout.scrollViewport()}) {
            assertContained(layout.safe(), block);
        }
        assertTrue(layout.primaryAction().height() >= 48);
    }
}
