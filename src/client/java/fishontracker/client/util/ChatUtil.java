package fishontracker.client.util;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;

import java.net.URI;
import java.nio.file.Path;

/**
 * Sends FishOnTracker-prefixed messages to the player chat and the action bar.
 * All methods are null-safe (no-ops when the player/GUI is not available).
 */
public final class ChatUtil {

    private static final String PREFIX = "\u00A72\u00A7l[FOT] \u00A78\u00BB ";
    private static final URI WEBSITE_URI = URI.create("https://5e8a.github.io/FishOnTracker/");

    private ChatUtil() {
    }

    /** Sends a message to the player chat. */
    public static void chat(String message) {
        Minecraft client = Minecraft.getInstance();
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal(PREFIX + message), false);
        }
    }

    /** Sends a pre-built component message to the player chat. */
    public static void chat(Component message) {
        Minecraft client = Minecraft.getInstance();
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal(PREFIX).append(message), false);
        }
    }

    /** Sends a nicely formatted clickable website link. */
    public static void chatWebsite() {
        chat(Component.literal("Website: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("FishOnTracker").withStyle(style -> style
                        .withColor(ChatFormatting.DARK_GREEN)
                        .withUnderlined(true)
                        .withBold(true)
                        .withClickEvent(new ClickEvent.OpenUrl(WEBSITE_URI))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("Open https://5e8a.github.io/FishOnTracker/"))))));
    }

    /** Sends a clickable "open folder" action for texture exports. */
    public static void chatOpenTextureExportsFolder(Path folder) {
        chat(Component.literal("Texture export: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("[Open Folder]").withStyle(style -> style
                        .withColor(ChatFormatting.GREEN)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.OpenFile(folder.toAbsolutePath().toString()))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("Open " + folder.toAbsolutePath()))))));
    }

    /** Sends a clickable "open folder" action for scan exports. */
    public static void chatOpenScanExportsFolder(Path folder) {
        chat(Component.literal("Scan export: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("[Open Folder]").withStyle(style -> style
                        .withColor(ChatFormatting.GREEN)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.OpenFile(folder.toAbsolutePath().toString()))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("Open " + folder.toAbsolutePath()))))));
    }

    /** Shows a message on the action bar (overlay). */
    public static void overlay(String message) {
        Minecraft client = Minecraft.getInstance();
        if (client.gui != null) {
            client.gui.setOverlayMessage(Component.literal(PREFIX + message), false);
        }
    }
}
