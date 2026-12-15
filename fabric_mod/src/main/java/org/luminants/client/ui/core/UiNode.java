package org.luminants.client.ui.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Minimal native UI tree: local rectangles, paint order, input flags and clip/scroll.
 * No rendering backend or Minecraft classes are used. A renderer should clip
 * descendants to the same effective rectangles used by {@link UiInput}.
 */
public final class UiNode {
    private final String id;
    private Rect bounds;
    private UiNode parent;
    private final ArrayList<UiNode> children = new ArrayList<>();
    private boolean visible = true;
    private boolean enabled = true;
    private boolean focusable;
    private boolean pointerEnabled;
    private boolean clipChildren;
    private ScrollState scroll;

    public UiNode(String id, Rect bounds) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Node id is required");
        this.id = id;
        this.bounds = Objects.requireNonNull(bounds, "bounds");
    }

    public String id() { return id; }
    public Rect bounds() { return bounds; }
    public UiNode parent() { return parent; }
    public List<UiNode> children() { return List.copyOf(children); }
    public boolean visible() { return visible; }
    public boolean enabled() { return enabled; }
    public boolean focusable() { return focusable; }
    public boolean pointerEnabled() { return pointerEnabled || focusable; }
    public boolean clipChildren() { return clipChildren; }
    public ScrollState scroll() { return scroll; }

    public UiNode bounds(Rect value) { bounds = Objects.requireNonNull(value); return this; }
    public UiNode visible(boolean value) { visible = value; return this; }
    public UiNode enabled(boolean value) { enabled = value; return this; }
    public UiNode focusable(boolean value) { focusable = value; return this; }
    public UiNode pointerEnabled(boolean value) { pointerEnabled = value; return this; }
    public UiNode clipChildren(boolean value) { clipChildren = value; return this; }

    /** Scrolling always clips descendants to this node; set viewport height on resize. */
    public UiNode scroll(ScrollState value) {
        scroll = Objects.requireNonNull(value);
        clipChildren = true;
        return this;
    }

    public UiNode add(UiNode child) {
        Objects.requireNonNull(child, "child");
        if (child.parent != null) throw new IllegalArgumentException("Child already belongs to a tree");
        for (UiNode node = this; node != null; node = node.parent) {
            if (node == child) throw new IllegalArgumentException("Cannot form a UI tree cycle");
        }
        child.parent = this;
        children.add(child);
        return this;
    }

    public boolean remove(UiNode child) {
        if (!children.remove(child)) return false;
        child.parent = null;
        return true;
    }

    /** World logical coordinates after parent positions and scroller offsets. */
    public Rect worldBounds() {
        if (parent == null) return bounds;
        Rect parentBounds = parent.worldBounds();
        double scrollOffset = parent.scroll == null ? 0 : parent.scroll.offset();
        return bounds.translate(parentBounds.x(), parentBounds.y() - scrollOffset);
    }

    /** Effective painter/hit clip for this node (its clipping ancestors + viewport). */
    public Rect effectiveClip(Rect viewport) {
        Rect clip = Objects.requireNonNull(viewport, "viewport");
        for (UiNode ancestor = parent; ancestor != null; ancestor = ancestor.parent) {
            if (ancestor.clipChildren) clip = clip.intersect(ancestor.worldBounds());
        }
        return clip;
    }

    /** Clip descendants in paint order; scrollers are always child-clipped. */
    public Rect childClip(Rect viewport) {
        Rect clip = effectiveClip(viewport);
        return clipChildren ? clip.intersect(worldBounds()) : clip;
    }
}
