package fr.xephi.authme.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fr.xephi.authme.AuthMe;
import fr.xephi.authme.ConsoleLogger;
import fr.xephi.authme.initialization.DataFolder;
import fr.xephi.authme.initialization.HasCleanup;
import fr.xephi.authme.initialization.SettingsDependent;
import fr.xephi.authme.output.ConsoleLoggerFactory;
import fr.xephi.authme.settings.Settings;
import fr.xephi.authme.settings.properties.SecuritySettings;
import org.bukkit.configuration.file.YamlConfiguration;

import javax.inject.Inject;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service that verifies whether a player is a premium (Mojang) account holder
 * by querying the Mojang API and caching the results locally.
 */
public class PremiumVerificationService implements SettingsDependent, HasCleanup {

    private static final String MOJANG_API_URL = "https://api.mojang.com/users/profiles/minecraft/";
    private static final String CACHE_FILE_NAME = "premium_cache.yml";
    private static final long MILLIS_PER_HOUR = 60L * 60L * 1000L;

    private final ConsoleLogger logger = ConsoleLoggerFactory.get(PremiumVerificationService.class);

    private final File cacheFile;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private boolean isEnabled;
    private int cacheExpiryHours;
    private int apiTimeoutMs;

    @Inject
    public PremiumVerificationService(@DataFolder File dataFolder, Settings settings) {
        this.cacheFile = new File(dataFolder, CACHE_FILE_NAME);
        reload(settings);
        loadCache();
    }

    @Override
    public void reload(Settings settings) {
        this.isEnabled = settings.getProperty(SecuritySettings.PREMIUM_AUTO_LOGIN_ENABLED);
        this.cacheExpiryHours = settings.getProperty(SecuritySettings.PREMIUM_CACHE_EXPIRY_HOURS);
        this.apiTimeoutMs = settings.getProperty(SecuritySettings.PREMIUM_API_TIMEOUT);
    }

    public boolean isEnabled() {
        return isEnabled;
    }

    /**
     * Checks whether the given player name corresponds to a premium (Mojang) account.
     * Uses local cache to avoid repeated API calls.
     *
     * @param playerName the player name (case-insensitive)
     * @return true if the player is verified as premium, false otherwise
     */
    public boolean isPremiumPlayer(String playerName) {
        String key = playerName.toLowerCase();

        // Check cache first
        CacheEntry entry = cache.get(key);
        if (entry != null && !entry.isExpired(cacheExpiryHours)) {
            logger.fine("Premium cache hit for '" + playerName + "': " + entry.premium);
            return entry.premium;
        }

        // Query Mojang API
        boolean premium = queryMojangApi(playerName);
        cache.put(key, new CacheEntry(premium, System.currentTimeMillis()));
        return premium;
    }

    /**
     * Queries the Mojang API to check if the given name belongs to a premium account.
     *
     * @param playerName the player name to check
     * @return true if the name is found on Mojang, false otherwise
     */
    private boolean queryMojangApi(String playerName) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(MOJANG_API_URL + playerName);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(apiTimeoutMs);
            connection.setReadTimeout(apiTimeoutMs);
            connection.setRequestProperty("User-Agent", "AuthMeReReloaded/" + AuthMe.getPluginVersion());

            int responseCode = connection.getResponseCode();
            if (responseCode == 200) {
                try (InputStreamReader reader = new InputStreamReader(
                        connection.getInputStream(), StandardCharsets.UTF_8)) {
                    JsonElement element = new JsonParser().parse(reader);
                    if (element != null && element.isJsonObject()) {
                        JsonObject obj = element.getAsJsonObject();
                        // Mojang returns {"id": "uuid", "name": "correct_name"}
                        return obj.has("id") && obj.has("name");
                    }
                }
            } else if (responseCode == 204 || responseCode == 404) {
                // 204 No Content or 404 Not Found - player not found on Mojang
                return false;
            } else if (responseCode == 429) {
                logger.warning("Mojang API rate limit reached while checking player '" + playerName + "'");
                return false;
            } else {
                logger.warning("Mojang API returned unexpected status " + responseCode
                        + " for player '" + playerName + "'");
                return false;
            }
        } catch (IOException e) {
            logger.warning("Failed to query Mojang API for player '" + playerName + "': " + e.getMessage());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return false;
    }

    /**
     * Saves the cache to disk asynchronously.
     */
    public void saveCacheAsync() {
        Thread thread = new Thread(this::saveCache, "AuthMe-PremiumCacheSaver");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Saves the current cache to the YAML file.
     */
    public void saveCache() {
        YamlConfiguration yaml = new YamlConfiguration();

        for (Map.Entry<String, CacheEntry> mapEntry : cache.entrySet()) {
            CacheEntry entry = mapEntry.getValue();
            if (!entry.isExpired(cacheExpiryHours)) {
                String path = mapEntry.getKey();
                yaml.set(path + ".premium", entry.premium);
                yaml.set(path + ".timestamp", entry.timestamp);
            }
        }

        try {
            yaml.save(cacheFile);
            logger.fine("Premium verification cache saved (" + cache.size() + " entries)");
        } catch (IOException e) {
            logger.warning("Failed to save premium verification cache: " + e.getMessage());
        }
    }

    /**
     * Loads the cache from disk.
     */
    private void loadCache() {
        if (!cacheFile.exists()) {
            return;
        }
        try {
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(cacheFile);
            long now = System.currentTimeMillis();
            long expiryMs = cacheExpiryHours * MILLIS_PER_HOUR;

            for (String key : yaml.getKeys(false)) {
                boolean premium = yaml.getBoolean(key + ".premium", false);
                long timestamp = yaml.getLong(key + ".timestamp", 0L);

                if (now - timestamp < expiryMs) {
                    cache.put(key, new CacheEntry(premium, timestamp));
                }
            }
            logger.info("Loaded " + cache.size() + " entries from premium verification cache");
        } catch (Exception e) {
            logger.warning("Failed to load premium verification cache: " + e.getMessage());
        }
    }

    /**
     * Removes expired entries from the cache.
     */
    public void cleanExpiredEntries() {
        cache.entrySet().removeIf(entry -> entry.getValue().isExpired(cacheExpiryHours));
    }

    @Override
    public void performCleanup() {
        cleanExpiredEntries();
    }

    /**
     * Represents a cached verification result with expiry support.
     */
    static final class CacheEntry {
        final boolean premium;
        final long timestamp;

        CacheEntry(boolean premium, long timestamp) {
            this.premium = premium;
            this.timestamp = timestamp;
        }

        boolean isExpired(int expiryHours) {
            return System.currentTimeMillis() - timestamp > (long) expiryHours * MILLIS_PER_HOUR;
        }
    }
}
