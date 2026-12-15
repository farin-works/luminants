package org.luminants.client.ui.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UiInputTest {
    private static UiNode node(String id, double x, double y, double w, double h) {
        return new UiNode(id, new Rect(x, y, w, h));
    }

    @Test
    void tabAndShiftTabWrapOnlyEnabledVisibleControls() {
        UiNode root = node("root", 0, 0, 1920, 1080);
        UiNode a = node("a", 100, 100, 70, 50).focusable(true);
        UiNode b = node("b", 100, 180, 70, 50).focusable(true).enabled(false);
        UiNode c = node("c", 100, 260, 70, 50).focusable(true);
        UiNode hidden = node("hidden", 100, 350, 70, 50).focusable(true).visible(false);
        root.add(a).add(b).add(c).add(hidden);
        try (UiInput input = new UiInput(root)) {
            assertSame(a, input.focused().orElseThrow());
            assertSame(c, input.traverse(false).orElseThrow());
            assertSame(a, input.traverse(false).orElseThrow());
            assertSame(c, input.traverse(true).orElseThrow());
            assertFalse(input.focus(b));
            assertFalse(input.focus(hidden));
            c.enabled(false);
            assertSame(a, input.traverse(false).orElseThrow());
        }
    }

    @Test
    void hitTestingUsesZOrderNestedClipsAndLogicalInverse() {
        UiNode root = node("root", 0, 0, 1920, 1080);
        UiNode bottom = node("bottom", 100, 100, 300, 220).focusable(true);
        UiNode viewport = node("viewport", 130, 110, 100, 100).clipChildren(true);
        UiNode top = node("top", 0, 0, 200, 200).focusable(true);
        viewport.add(top);
        root.add(bottom).add(viewport);
        try (UiInput input = new UiInput(root)) {
            assertEquals(new Rect(130, 110, 100, 100), top.effectiveClip(new Rect(0, 0, 1920, 1080)));
            assertEquals(new Rect(130, 110, 100, 100), viewport.childClip(new Rect(0, 0, 1920, 1080)));
            assertSame(top, input.hitTest(150, 150).orElseThrow());
            assertSame(bottom, input.hitTest(250, 150).orElseThrow());
            assertSame(bottom, input.hitTest(150, 211).orElseThrow());
            assertTrue(input.hitTest(450, 220).isEmpty());
            CanvasTransform transform = CanvasTransform.fit(1280, 720, Insets.NONE);
            var pointer = input.pointerDownGui(transform, transform.toGuiX(150), transform.toGuiY(150));
            assertTrue(pointer.consumed());
            assertSame(top, pointer.target().orElseThrow());
        }
    }

    @Test
    void twoNestedModalsTrapInputAndRestorePreviousFocus() {
        UiNode root = node("root", 0, 0, 1920, 1080);
        UiNode play = node("play", 100, 100, 180, 60).focusable(true);
        UiNode settings = node("settings", 290, 100, 180, 60).focusable(true);
        root.add(play).add(settings);
        UiNode modal = node("modal", 500, 250, 600, 440).clipChildren(true);
        UiNode decline = node("decline", 30, 330, 180, 60).focusable(true);
        UiNode accept = node("accept", 380, 330, 180, 60).focusable(true);
        modal.add(decline).add(accept);
        UiNode nested = node("confirm", 650, 350, 350, 300);
        UiNode yes = node("yes", 60, 90, 160, 56).focusable(true);
        nested.add(yes);
        try (UiInput input = new UiInput(root)) {
            input.focus(settings);
            input.pushModal(modal);
            assertSame(decline, input.focused().orElseThrow());
            assertFalse(input.focus(play));
            assertSame(accept, input.traverse(true).orElseThrow());
            assertSame(decline, input.traverse(false).orElseThrow());
            var backdrop = input.pointerDown(120, 130); // play is behind modal
            assertTrue(backdrop.consumed());
            assertTrue(backdrop.target().isEmpty());
            CanvasTransform ultrawide = CanvasTransform.fit(3440, 1440, Insets.NONE);
            assertTrue(input.pointerDownGui(ultrawide, 5, 10).consumed()); // modal blocks gutters too
            assertSame(decline, input.focused().orElseThrow());
            assertSame(accept, input.pointerDown(890, 630).target().orElseThrow());
            input.pushModal(nested);
            assertSame(yes, input.focused().orElseThrow());
            assertTrue(input.scrollAt(150, 130, 40)); // wheel must not reach root
            assertSame(yes, input.traverse(false).orElseThrow());
            assertTrue(input.back());
            assertSame(accept, input.focused().orElseThrow());
            accept.enabled(false); // removed/disabled caller gets safe fallback
            assertTrue(input.popModal());
            assertSame(settings, input.focused().orElseThrow());
            assertFalse(input.back());
            assertSame(play, input.pointerDown(120, 130).target().orElseThrow());
        }
    }

    @Test
    void scrollStopsAtBoundsAndTabRevealsOffscreenChild() {
        UiNode root = node("root", 0, 0, 1920, 1080);
        ScrollState scroll = new ScrollState(100, 390);
        UiNode list = node("list", 50, 100, 250, 100).scroll(scroll);
        UiNode first = node("first", 10, 5, 160, 45).focusable(true);
        UiNode last = node("last", 10, 330, 160, 45).focusable(true);
        list.add(first).add(last);
        root.add(list);
        try (UiInput input = new UiInput(root)) {
            assertSame(first, input.focused().orElseThrow());
            assertTrue(input.scrollAt(80, 130, 1000));
            assertEquals(290, scroll.offset(), 1e-8);
            assertFalse(input.scrollAt(80, 130, 10));
            assertTrue(input.scrollAt(80, 130, -1000));
            assertEquals(0, scroll.offset());
            assertSame(last, input.traverse(false).orElseThrow());
            assertEquals(275, scroll.offset(), 1e-8);
            assertSame(last, input.hitTest(65, 175).orElseThrow());
            assertSame(first, input.traverse(false).orElseThrow());
            assertEquals(5, scroll.offset(), 1e-8); // focus reveals its top
            assertEquals(290, scroll.maximum(), 1e-8);
            scroll.resize(100, 80);
            assertEquals(0, scroll.offset());
            assertEquals(0, scroll.maximum());
        }
    }

    @Test
    void closedInputNeverRoutesStaleListeners() {
        UiInput input = new UiInput(node("root", 0, 0, 1920, 1080));
        input.close();
        assertThrows(IllegalStateException.class, () -> input.pointerDown(20, 20));
        assertThrows(IllegalStateException.class,
                () -> input.pointerDownGui(CanvasTransform.fit(1920, 1080, Insets.NONE), 0, 0));
        assertThrows(IllegalStateException.class, () -> input.traverse(false));
    }
}
