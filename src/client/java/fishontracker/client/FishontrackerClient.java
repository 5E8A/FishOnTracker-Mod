package fishontracker.client;
import fishontracker.client.scan.ScannerManager;
import fishontracker.client.scan.ScanKeyBinds;
import fishontracker.client.scan.ScanKeyHandler;
import fishontracker.client.export.TextureExportManager;
import fishontracker.client.util.ChatUtil;

import com.mojang.blaze3d.platform.InputConstants;
import fishontracker.client.config.TrackerConfig;
import fishontracker.client.resource.ConfigurablePackSource;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

public class FishontrackerClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        TrackerConfig.load();
        registerKeyBinds();
        ScanKeyHandler.register();
        ConfigurablePackSource.register();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("fot")
                .then(ClientCommandManager.literal("scan")
                    .then(ClientCommandManager.literal("start")
                        .executes(context -> {
                            ScannerManager.startSession();
                            return 1;
                        }))
                    .then(ClientCommandManager.literal("stop")
                        .executes(context -> {
                            ScannerManager.stopSession();
                            return 1;
                        }))
                )
                .then(ClientCommandManager.literal("export")
                    .then(ClientCommandManager.literal("textures")
                        .executes(context -> {
                            TextureExportManager.export();
                            return 1;
                        }))
                )
                .then(ClientCommandManager.literal("website")
                    .executes(context -> {
                        ChatUtil.chatWebsite();
                        return 1;
                    }))
            );
        });
    }

    private static void registerKeyBinds() {
        KeyMapping.Category category = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("fishontracker", "keybinds"));

        ScanKeyBinds.scanToggle = KeyBindingHelper.registerKeyBinding(new KeyMapping(
            "key.fishontracker.scan_toggle",
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            category));
    }
}
