package org.luminants.client;

/** Pixel-independent sizing policy for the native fullscreen settings overlay. */
final class SettingsLayout {
    private SettingsLayout() {}

    /** Keep the reference's wide center column while avoiding unusable narrow controls. */
    static int columnPercent(int screenWidth) {
        if (screenWidth >= 900) return 58;
        if (screenWidth >= 720) return 70;
        return 95;
    }

    /** The four setting tabs must stay within the usable central width. */
    static int tabWidth(int screenWidth) {
        int contentWidth = Math.max(1, screenWidth) * columnPercent(screenWidth) / 100;
        return Math.max(40, Math.min(112, (contentWidth - 16) / 4));
    }

    /** Effects quality affects one fullscreen GPU blur, never the text layer. */
    static float blurQuality(String quality) {
        return switch (quality) {
            case "LOW" -> 2.5f;
            case "HIGH" -> 8.0f;
            default -> 5.0f;
        };
    }
}
