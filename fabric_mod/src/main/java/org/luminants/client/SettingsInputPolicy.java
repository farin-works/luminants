package org.luminants.client;

/** Native modal priority: a dropdown consumes Escape before the enclosing overlay. */
final class SettingsInputPolicy {
    enum Escape { CLOSE_DROPDOWN, REVERT_FULLSCREEN, CLOSE_LEAVE_DIALOG, CLOSE_SETTINGS }

    private SettingsInputPolicy() {}

    static Escape onEscape(boolean dropdownOpen, boolean fullscreenConfirmationPending,
                           boolean leaveDialogOpen) {
        if (dropdownOpen) return Escape.CLOSE_DROPDOWN;
        if (fullscreenConfirmationPending) return Escape.REVERT_FULLSCREEN;
        if (leaveDialogOpen) return Escape.CLOSE_LEAVE_DIALOG;
        return Escape.CLOSE_SETTINGS;
    }
}
