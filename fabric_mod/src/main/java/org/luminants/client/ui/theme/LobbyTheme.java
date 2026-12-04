package org.luminants.client.ui.theme;

import io.wispforest.owo.ui.component.ButtonComponent;
import io.wispforest.owo.ui.component.LabelComponent;
import io.wispforest.owo.ui.component.UIComponents;
import io.wispforest.owo.ui.container.FlowLayout;
import io.wispforest.owo.ui.container.UIContainers;
import io.wispforest.owo.ui.core.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.resources.Identifier;
import io.wispforest.owo.ui.component.TextureComponent;

/** Native counterpart of the shared Luminants design tokens. */
public final class LobbyTheme {
    public static final int BACKGROUND = 0xff101014, FOREGROUND = 0xfff3f5f8;
    public static final int MUTED = 0xffb8bec8, ACCENT = 0xffff0058;
    public static final int SUCCESS = 0xff79d7af, DANGER = 0xffff516e;
    public static final int SURFACE = 0xd6101014, SOFT = 0x90101014;
    public static final int STROKE = 0x2ef3f5f8, HOVER = 0x40f3f5f8;

    /** Competitive rank colors match the canonical Luminants design tokens. */
    public static int rankColor(String tier, int elo, boolean calibrating) {
        if (calibrating) return MUTED;
        return switch (tier) {
            case "CADET" -> elo < 800 ? 0xff545d6c : elo < 850 ? 0xff687588
                    : elo < 900 ? 0xff7c8ca3 : elo < 950 ? 0xff91a4ba : 0xffacbed1;
            case "DEBUTANT" -> 0xffb28d70;
            case "ASPIRANT" -> 0xff68ad85;
            case "CONTENDER" -> 0xff35b5b7;
            case "DUELIST" -> 0xff4a96ec;
            case "COMBATANT" -> 0xff866cdf;
            case "RESONANT" -> 0xffd96aae;
            case "RADIANT", "LUMINANT" -> 0xfff2bd50;
            default -> MUTED;
        };
    }

    private static final FontDescription FONT = new FontDescription.Resource(Identifier.fromNamespaceAndPath("luminants","ui"));
    private static final Identifier LOGO = Identifier.fromNamespaceAndPath("luminants","textures/gui/logo.png");

    private LobbyTheme() {}

    public static TextureComponent logo(int width) {
        var image = UIComponents.texture(LOGO,0,0,1024,164,1024,164);
        image.sizing(Sizing.fixed(width),Sizing.fixed(Math.max(1,Math.round(width*164f/1024))));
        return image;
    }

    public static Component text(String value) {
        return Component.literal(value).withStyle(style -> style.withFont(FONT));
    }

    public static FlowLayout column(Sizing width, Sizing height, int gap) {
        return UIContainers.verticalFlow(width, height).gap(gap);
    }

    public static FlowLayout row(Sizing width, Sizing height, int gap) {
        var flow = UIContainers.horizontalFlow(width, height).gap(gap);
        flow.verticalAlignment(VerticalAlignment.CENTER);
        return flow;
    }

    public static LabelComponent label(String value, int color) {
        return UIComponents.label(text(value)).color(Color.ofArgb(color));
    }

    public static LabelComponent title(String value) {
        return UIComponents.label(text(value).copy().withStyle(style -> style.withBold(true)))
                .color(Color.ofArgb(FOREGROUND));
    }

    public static ButtonComponent button(String text, boolean selected, boolean active,
                                         Sizing width, int height, Runnable action) {
        var button = UIComponents.button(text(text), ignored -> action.run())
                .active(active).textShadow(false)
                .renderer((graphics, widget, delta) -> {
                    int x = widget.getX(), y = widget.getY(), w = widget.getWidth(), h = widget.getHeight();
                    int fill = !widget.active() ? 0x20101014
                            : widget.isHovered() ? HOVER : selected ? 0x35f3f5f8 : 0x80101014;
                    graphics.fill(x, y, x+w, y+h, fill);
                    graphics.drawRectOutline(x, y, w, h, selected ? 0x80f3f5f8 : STROKE);
                    if (selected) graphics.fill(x, y+h-2, x+w, y+h, ACCENT);
                });
        button.sizing(width, Sizing.fixed(height));
        return button;
    }

    public static ButtonComponent primary(String text, boolean active, Sizing width, int height, Runnable action) {
        var button = UIComponents.button(text(text).copy().withStyle(style -> style
                        .withBold(true).withColor(BACKGROUND & 0xffffff)), ignored -> action.run())
                .active(active).textShadow(false)
                .renderer(ButtonComponent.Renderer.flat(FOREGROUND, 0xffffffff, 0xbff3f5f8));
        button.sizing(width, Sizing.fixed(height));
        return button;
    }

    public static void panel(FlowLayout flow, int inset) {
        flow.surface(Surface.flat(SOFT).and(Surface.outline(STROKE)));
        flow.padding(Insets.of(inset));
    }
}
