package fr.xephi.authme.listener;
/* Inspired by DongShaoNB/BedrockPlayerSupport **/

import fr.xephi.authme.AuthMe;
import fr.xephi.authme.ConsoleLogger;
import fr.xephi.authme.api.v3.AuthMeApi;
import fr.xephi.authme.message.MessageKey;
import fr.xephi.authme.message.Messages;
import fr.xephi.authme.output.ConsoleLoggerFactory;
import fr.xephi.authme.service.BukkitService;
import fr.xephi.authme.settings.Settings;
import fr.xephi.authme.settings.properties.HooksSettings;
import fr.xephi.authme.settings.properties.SecuritySettings;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import javax.inject.Inject;
import java.util.UUID;

/**
 * Standalone Bedrock (Floodgate) auto-login listener.
 *
 * <p>This listener is only registered when the unified {@link PremiumAutoLoginListener}
 * is <b>not</b> active (i.e., neither premium nor LittleSkin auto-login is enabled).
 * When PremiumAutoLoginListener is enabled, it handles Floodgate as part of its
 * tiered verification chain.</p>
 */
public class BedrockAutoLoginListener implements Listener {

    private final ConsoleLogger logger = ConsoleLoggerFactory.get(BedrockAutoLoginListener.class);

    private final AuthMeApi authmeApi = AuthMeApi.getInstance();

    @Inject
    private BukkitService bukkitService;

    @Inject
    private AuthMe plugin;

    @Inject
    private Messages messages;

    @Inject
    private Settings settings;

    public BedrockAutoLoginListener() {
    }

    /**
     * Checks whether the given UUID belongs to a Floodgate (Bedrock) player.
     *
     * @param uuid the UUID to check
     * @return true if the UUID is a Floodgate ID
     */
    private boolean isBedrockPlayer(UUID uuid) {
        if (!settings.getProperty(HooksSettings.HOOK_FLOODGATE_PLAYER)
                || !settings.getProperty(SecuritySettings.FORCE_LOGIN_BEDROCK)) {
            return false;
        }
        if (plugin.getServer().getPluginManager().getPlugin("floodgate") == null) {
            return false;
        }
        try {
            return org.geysermc.floodgate.api.FloodgateApi.getInstance().isFloodgateId(uuid);
        } catch (Exception e) {
            logger.warning("Error querying Floodgate API for UUID " + uuid + ": " + e.getMessage());
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        UUID uuid = player.getUniqueId();

        bukkitService.runTaskLater(player, () -> {
            if (!player.isOnline()) {
                return;
            }
            try {
                if (isBedrockPlayer(uuid) && !authmeApi.isAuthenticated(player) && authmeApi.isRegistered(name)) {
                    authmeApi.forceLogin(player, true);
                    messages.send(player, MessageKey.BEDROCK_AUTO_LOGGED_IN);
                }
            } catch (Exception e) {
                logger.warning("Error during Bedrock auto-login for '" + name + "': " + e.getMessage());
            }
        }, 20L);
    }
}
