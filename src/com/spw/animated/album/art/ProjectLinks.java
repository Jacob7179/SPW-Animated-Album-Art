package com.spw.animated.album.art;

import java.awt.Desktop;
import java.net.URI;
import java.io.IOException;

/** Opens the project's public repository in the default browser. */
public final class ProjectLinks {
    private ProjectLinks() {}

    public static void openGithub() {
        openLink("https://github.com/Jacob7179/SPW-Animated-Album-Art");
    }

    public static void openAuthor() {
        openLink("https://github.com/Jacob7179");
    }

    private static void openLink(String url) {
        try {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                throw new UnsupportedOperationException("Desktop browsing is not supported");
            }
            Desktop.getDesktop().browse(URI.create(url));
        } catch (IOException | RuntimeException error) {
            System.err.println("Animated Cover: Failed to open GitHub link: " + error);
        }
    }
}
