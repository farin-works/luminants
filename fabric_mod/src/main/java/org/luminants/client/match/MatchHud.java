package org.luminants.client.match;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.luminants.client.ui.Tokens;

/** Small native score strip; no local result, time or Elo calculation. */
final class MatchHud {
    private MatchHud() {}
    private static MatchTransport.Snapshot previous;
    private static String scoreLine;
    private static int scoreWidth;
    private static String compactLine;
    private static int compactWidth;

    static void extract(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        Minecraft client = Minecraft.getInstance();
        if (!MatchTransport.hudVisible(client) || graphics.guiWidth() < 160) return;
        var match = MatchTransport.snapshot();
        if (match.scoreA() == null || match.scoreB() == null) return;
        if (match != previous) {
            previous = match;
            boolean a = match.playerId().equals(match.playerAId());
            int own = a ? match.scoreA() : match.scoreB();
            int opponent = a ? match.scoreB() : match.scoreA();
            compactLine = own + "  :  " + opponent;
            compactWidth = client.font.width(compactLine);
            scoreLine = "Вы  " + compactLine + "  Соперник";
            scoreWidth = client.font.width(scoreLine);
        }
        int available = graphics.guiWidth() - 28;
        if (compactWidth > available) return;
        boolean compact = scoreWidth > available;
        int width = compact ? compactWidth : scoreWidth;
        int center = graphics.guiWidth() / 2;
        int half = Math.min(graphics.guiWidth() / 2 - 4, Math.max(70, (width + 1) / 2 + 10));
        graphics.fill(center - half, 4, center + half, 22, Tokens.BG);
        graphics.fill(center - half, 21, center + half, 22, Tokens.ACCENT);
        graphics.centeredText(client.font, compact ? compactLine : scoreLine, center, 9, Tokens.FG);
    }
}
