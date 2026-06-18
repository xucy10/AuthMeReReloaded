package fr.xephi.authme.listener;

import fr.xephi.authme.ConsoleLogger;
import fr.xephi.authme.api.v3.AuthMeApi;
import fr.xephi.authme.message.MessageKey;
import fr.xephi.authme.message.Messages;
import fr.xephi.authme.output.ConsoleLoggerFactory;
import fr.xephi.authme.process.login.AsynchronousLogin;
import fr.xephi.authme.service.BukkitService;
import fr.xephi.authme.service.LittleSkinVerificationService;
import fr.xephi.authme.service.PremiumVerificationService;
import fr.xephi.authme.settings.Settings;
import fr.xephi.authme.settings.properties.HooksSettings;
import fr.xephi.authme.settings.properties.SecuritySettings;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import javax.inject.Inject;

/**
 * Unified auto-login listener that handles the four-tier verification priority:
 * 1. Mojang Premium verification
 * 2. LittleSkin (Authlib-Injector) verification
 * 3. Floodgate (Bedrock) verification
 * 4. Offline password verification (fallback - handled by default AuthMe flow)
 *
 * <p>This listener replaces {@link BedrockAutoLoginListener} when any of the
 * premium/littleskin auto-login features are enabled. When disabled, the
 * standalone BedrockAutoLoginListener continues to work independently.</p>
 */
public class PremiumAutoLoginListener implements Listener {

    private static final long AUTO_LOGIN_DELAY_TICKS = 20L;

    private final ConsoleLogger logger = ConsoleLoggerFactory.get(PremiumAutoLoginListener.class);

    @Inject
    private BukkitService bukkitService;

    @Inject
    private AuthMeApi authmeApi;

    @Inject
    private Messages messages;

    @Inject
    private Settings settings;

    @Inject
    private PremiumVerificationService premiumVerificationService;

    @Inject
    private LittleSkinVerificationService littleSkinVerificationService;

    @Inject
    private AsynchronousLogin asynchronousLogin;

    public PremiumAutoLoginListener() {
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();

        // Delay to allow the normal AuthMe join flow (limbo setup) to complete first
        bukkitService.runTaskLater(player, () -> {
            // Player may have disconnected during the delay
            if (!player.isOnline()) {
                return;
            }

            // Only auto-login registered players
            if (!authmeApi.isRegistered(name)) {
                return;
            }

            // If already authenticated (e.g., via session), skip
            if (authmeApi.isAuthenticated(player)) {
                return;
            }

            performTieredVerification(player, name);
        }, AUTO_LOGIN_DELAY_TICKS);
    }

    /**
     * Executes the four-tier verification chain asynchronously.
     * The first tier to succeed auto-logs the player in and stops the chain.
     */
    private void performTieredVerification(Player player, String name) {
        bukkitService.runTaskAsynchronously(() -> {
            // Tier 1: Mojang Premium verification
            if (premiumVerificationService.isEnabled()) {
                if (premiumVerificationService.isPremiumPlayer(name)) {
                    performAutoLogin(player, name, "Mojang Premium", MessageKey.PREMIUM_AUTO_LOGGED_IN);
                    return;
                }
                logger.fine("Mojang Premium verification failed for '" + name + "'");
            }

            // Tier 2: LittleSkin (Authlib-Injector) verification
            if (littleSkinVerificationService.isEnabled()) {
                if (littleSkinVerificationService.isLittleSkinPlayer(name)) {
                    performAutoLogin(player, name, "LittleSkin", MessageKey.LITTLESKIN_AUTO_LOGGED_IN);
                    return;
                }
                logger.fine("LittleSkin verification failed for '" + name + "'");
            }

            // Tier 3: Floodgate (Bedrock) verification
            if (isFloodgatePlayer(player)) {
                performAutoLogin(player, name, "Floodgate", MessageKey.BEDROCK_AUTO_LOGGED_IN);
                return;
            }

            // Tier 4: Offline password verification (default AuthMe flow, no action needed here)
            logger.fine("No auto-login tier matched for '" + name + "', falling back to password authentication");
        });
    }

    /**
     * Checks whether the player is a Floodgate (Bedrock) player.
     *
     * @param player the player to check
     * @return true if the player is identified as a Floodgate player
     */
    private boolean isFloodgatePlayer(Player player) {
        if (!settings.getProperty(HooksSettings.HOOK_FLOODGATE_PLAYER)
                || !settings.getProperty(SecuritySettings.FORCE_LOGIN_BEDROCK)) {
            return false;
        }
        try {
            if (player.getServer().getPluginManager().getPlugin("floodgate") == null) {
                return false;
            }
            return org.geysermc.floodgate.api.FloodgateApi.getInstance()
                    .isFloodgateId(player.getUniqueId());
        } catch (Exception e) {
            logger.warning("Error checking Floodgate status for '" + player.getName() + "': " + e.getMessage());
            return false;
        }
    }

    /**
     * Performs the auto-login for a player and sends the corresponding message.
     *
     * @param player      the player to log in
     * @param name        the player name
     * @param tierName    the name of the verification tier (for logging)
     * @param messageKey  the message key to send to the player
     */
    private void performAutoLogin(Player player, String name, String tierName, MessageKey messageKey) {
        // Re-verify player is still online before performing login
        if (!player.isOnline()) {
            logger.warning("Player '" + name + "' went offline before auto-login could complete");
            return;
        }
        logger.info("Auto-login successful for '" + name + "' via " + tierName);
        asynchronousLogin.forceLogin(player, true);
        bukkitService.scheduleSyncDelayedTask(() -> messages.send(player, messageKey));
    }
}
