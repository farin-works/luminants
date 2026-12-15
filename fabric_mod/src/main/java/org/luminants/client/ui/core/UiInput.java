package org.luminants.client.ui.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Input routing for one root UI tree. All coordinates here are reference-logical.
 * Reverse child order is topmost paint/hit order. Only the top modal handles
 * pointer, wheel, Tab and Shift+Tab; clicks on its backdrop are consumed.
 * No OS input interception: the Fabric adapter must respect PointerResult.
 */
public final class UiInput implements AutoCloseable {
    public record PointerResult(boolean consumed, Optional<UiNode> target) {
        public PointerResult {
            Objects.requireNonNull(target);
        }
    }

    private record ModalFrame(UiNode scope, UiNode previousFocus) { }

    private final UiNode root;
    private final Deque<ModalFrame> modals = new ArrayDeque<>();
    private UiNode focused;
    private boolean closed;

    public UiInput(UiNode root) {
        this.root = Objects.requireNonNull(root, "root");
        focused = firstFocusable(root);
        ensureVisible(focused);
    }

    public Optional<UiNode> focused() { return Optional.ofNullable(focused); }
    public int modalDepth() { return modals.size(); }
    public boolean hasModal() { return !modals.isEmpty(); }

    /** Push an independent overlay tree in reference coordinates. */
    public void pushModal(UiNode modal) {
        checkOpen();
        Objects.requireNonNull(modal, "modal");
        if (modal == root || modals.stream().anyMatch(frame -> frame.scope() == modal)) {
            throw new IllegalArgumentException("Modal tree already active");
        }
        modals.push(new ModalFrame(modal, focused));
        focused = firstFocusable(modal);
        ensureVisible(focused);
    }

    /** Close only the uppermost modal and restore its caller, or a safe fallback. */
    public boolean popModal() {
        checkOpen();
        if (modals.isEmpty()) return false;
        UiNode previous = modals.pop().previousFocus();
        focused = usableInScope(previous, scope()) ? previous : firstFocusable(scope());
        ensureVisible(focused);
        return true;
    }

    /** Escape/back closes one modal; callers may otherwise close their own panel. */
    public boolean back() { return popModal(); }

    /** Tab and Shift+Tab cycle among enabled/visible focus targets in the active scope. */
    public Optional<UiNode> traverse(boolean backwards) {
        checkOpen();
        ArrayList<UiNode> order = new ArrayList<>();
        collectFocusable(scope(), order);
        if (order.isEmpty()) {
            focused = null;
            return Optional.empty();
        }
        int old = order.indexOf(focused);
        int next = old < 0 ? (backwards ? order.size() - 1 : 0)
                : Math.floorMod(old + (backwards ? -1 : 1), order.size());
        focused = order.get(next);
        ensureVisible(focused);
        return Optional.of(focused);
    }

    public boolean focus(UiNode target) {
        checkOpen();
        if (!usableInScope(target, scope())) return false;
        focused = target;
        ensureVisible(focused);
        return true;
    }

    public Optional<UiNode> hitTest(double x, double y) {
        checkOpen();
        return Optional.ofNullable(hit(scope(), x, y, new Rect(-1e12, -1e12, 2e12, 2e12)));
    }

    public PointerResult pointerDown(double x, double y) {
        checkOpen();
        Optional<UiNode> target = hitTest(x, y);
        target.filter(node -> node.focusable() && usableInScope(node, scope()))
                .ifPresent(node -> focused = node);
        return new PointerResult(hasModal() || target.isPresent(), target);
    }

    public PointerResult pointerDownGui(CanvasTransform canvas, double x, double y) {
        checkOpen();
        Objects.requireNonNull(canvas, "canvas");
        if (!canvas.frame().contains(x, y)) {
            return new PointerResult(hasModal(), Optional.empty());
        }
        return pointerDown(canvas.toReferenceX(x), canvas.toReferenceY(y));
    }

    /** Delta is in logical content units, positive meaning downward. */
    public boolean scrollAt(double x, double y, double delta) {
        checkOpen();
        UiNode owner = findScroller(scope(), x, y, new Rect(-1e12, -1e12, 2e12, 2e12));
        if (owner != null) return owner.scroll().scrollBy(delta) || hasModal();
        return hasModal();
    }

    @Override
    public void close() {
        closed = true;
        modals.clear();
        focused = null;
    }

    private UiNode scope() { return modals.isEmpty() ? root : modals.peek().scope(); }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("UI input scope has been closed");
    }

    private static UiNode firstFocusable(UiNode node) {
        ArrayList<UiNode> candidates = new ArrayList<>();
        collectFocusable(node, candidates);
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    private static void collectFocusable(UiNode node, List<UiNode> out) {
        if (!node.visible() || !node.enabled()) return;
        if (node.focusable()) out.add(node);
        for (UiNode child : node.children()) collectFocusable(child, out);
    }

    private static boolean usableInScope(UiNode node, UiNode scope) {
        if (node == null) return false;
        boolean attached = false;
        for (UiNode candidate = node; candidate != null; candidate = candidate.parent()) {
            if (!candidate.visible() || !candidate.enabled()) return false;
            if (candidate == scope) attached = true;
        }
        return attached && node.focusable();
    }

    private static UiNode hit(UiNode node, double x, double y, Rect clip) {
        if (!node.visible() || !node.enabled() || !clip.contains(x, y)) return null;
        Rect world = node.worldBounds();
        Rect childClip = node.clipChildren() ? clip.intersect(world) : clip;
        List<UiNode> children = node.children();
        for (int i = children.size() - 1; i >= 0; i--) {
            UiNode found = hit(children.get(i), x, y, childClip);
            if (found != null) return found;
        }
        return node.pointerEnabled() && world.contains(x, y) ? node : null;
    }

    private static UiNode findScroller(UiNode node, double x, double y, Rect clip) {
        if (!node.visible() || !node.enabled() || !clip.contains(x, y)) return null;
        Rect world = node.worldBounds();
        Rect childClip = node.clipChildren() ? clip.intersect(world) : clip;
        List<UiNode> children = node.children();
        for (int i = children.size() - 1; i >= 0; i--) {
            UiNode found = findScroller(children.get(i), x, y, childClip);
            if (found != null) return found;
        }
        return node.scroll() != null && world.contains(x, y) ? node : null;
    }

    private static void ensureVisible(UiNode target) {
        if (target == null) return;
        for (UiNode parent = target.parent(); parent != null; parent = parent.parent()) {
            ScrollState scroll = parent.scroll();
            if (scroll == null) continue;
            Rect world = target.worldBounds();
            Rect viewport = parent.worldBounds();
            double top = world.y() - viewport.y() + scroll.offset();
            scroll.reveal(top, top + world.height());
        }
    }
}
