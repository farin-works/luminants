package org.luminants.client.ui.screen;

/** Input policy independent of Minecraft rendering and widget focus. */
public final class LobbyNavigation {
    public enum Tab {
        PLAY("Играть"), PROFILE("Профиль"), RATING("Рейтинг"), HISTORY("История"), SETTINGS("Настройки");
        private final String title;
        Tab(String title) { this.title = title; }
        public String title() { return title; }
    }

    private Tab tab = Tab.PLAY;
    public Tab current() { return tab; }

    public boolean navigate(Tab target, boolean lobbyShown, boolean blocked) {
        if (!lobbyShown || blocked || target == null || target == tab) return false;
        tab = target;
        return true;
    }

    public void enforceStartup(boolean lobbyShown) {
        if (!lobbyShown) tab = Tab.PLAY;
    }
}
