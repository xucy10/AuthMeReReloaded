package fr.xephi.authme.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service that verifies whether a player is registered on LittleSkin
 * using the Authlib-Injector (Yggdrasil-compatible) API.
 */
public class LittleSkinVerificationService implements SettingsDependent, HasCleanup {

    private static final String CACHE_FILE_NAME = "littleskin_cache.yml";
    private static final long MILLIS_PER_HOUR = 60L * 60L * 1000L;

    private final ConsoleLogger logger = ConsoleLoggerFactory.get(LittleSkinVerificationService.class);

    private final File cacheFile;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private boolean isEnabled;
    private String apiUrl;
    private int apiTimeoutMs;
    private int cacheExpiryHours;

    @Inject
    public LittleSkinVerificationService(@DataFolder File dataFolder, Settings settings) {
        this.cacheFile = new File(dataFolder, CACHE_FILE_NAME);
        reload(settings);
        loadCache();
    }

    @Override
    public void reload(Settings settings) {
        this.isEnabled = settings.getProperty(SecuritySettings.LITTLESKIN_AUTO_LOGIN_ENABLED);
        this.apiUrl = settings.getProperty(SecuritySettings.LITTLESKIN_API_URL);
        // Remove trailing slash if present
        if (this.apiUrl != null && this.apiUrl.endsWith("/")) {
            this.apiUrl = this.apiUrl.substring(0, this.apiUrl.length() - 1);
        }
        this.apiTimeoutMs = settings.getProperty(SecuritySettings.LITTLESKIN_API_TIMEOUT);
        this.cacheExpiryHours = settings.getProperty(SecuritySettings.PREMIUM_CACHE_EXPIRY_HOURS);
    }

    public boolean isEnabled() {
        return isEnabled;
    }

    /**
     * Checks whether the given player name corresponds to an account registered on LittleSkin.
     * Uses local cache to avoid repeated API calls.
     *
     * @param playerName the player name (case-insensitive)
     * @return true if the player is verified on LittleSkin, false otherwise
     */
    public boolean isLittleSkinPlayer(String playerName) {
        String key = playerName.toLowerCase();

        // Check cache first
        CacheEntry entry = cache.get(key);
        if (entry != null && !entry.isExpired(cacheExpiryHours)) {
            logger.fine("LittleSkin cache hit for '" + playerName + "': " + entry.registered);
            return entry.registered;
        }

        // Query LittleSkin API
        boolean registered = queryLittleSkinApi(playerName);
        cache.put(key, new CacheEntry(registered, System.currentTimeMillis()));
        return registered;
    }

    /**
     * Queries the LittleSkin Authlib-Injector API to check if the given name is registered.
     * Uses the Yggdrasil-compatible batch profile lookup endpoint:
     * POST /api/profiles/minecraft
     * Body: [{"name": "playername", "agent": "minecraft"}]
     *
     * @param playerName the player name to check
     * @return true if the player is found on LittleSkin, false otherwise
     */
    private boolean queryLittleSkinApi(String playerName) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(apiUrl + "/api/profiles/minecraft");
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(apiTimeoutMs);
            connection.setReadTimeout(apiTimeoutMs);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("User-Agent", "AuthMeReReloaded");

            // Build request body: [{"name": "playerName", "agent": "minecraft"}]
            String requestBody = "[{\"name\":\"" + escapeJson(playerName) + "\",\"agent\":\"minecraft\"}]";

            try (OutputStream os = connection.getOutputStream()) {
                os.write(requestBody.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            int responseCode = connection.getResponseCode();
            if (responseCode == 200) {
                try (InputStreamReader reader = new InputStreamReader(
                        connection.getInputStream(), StandardCharsets.UTF_8)) {
                    JsonElement element = new JsonParser().parse(reader);
                    if (element != null && element.isJsonArray()) {
                        JsonArray arr = element.getAsJsonArray();
                        // If the array is non-empty, the player exists on LittleSkin
                        for (JsonElement item : arr) {
                            if (item.isJsonObject()) {
                                JsonObject obj = item.getAsJsonObject();
                                if (obj.has("id") && obj.has("name")) {
                                    return true;
                                }
                            }
                        }
                    }
                }
                return false;
            } else if (responseCode == 204 || responseCode == 404) {
                return false;
            } else {
                logger.warning("LittleSkin API returned unexpected status " + responseCode
                        + " for player '" + playerName + "'");
                return false;
            }
        } catch (IOException e) {
            logger.warning("Failed to query LittleSkin API for player '"
                    + playerName + "': " + e.getMessage());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /**
     * Simple JSON string escaping (escapes quotes and backslashes).
     */
    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Saves the cache to disk asynchronously.
     */
    public void saveCacheAsync() {
        Thread thread = new Thread(this::saveCache, "AuthMe-LittleSkinCacheSaver");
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
                yaml.set(path + ".registered", entry.registered);
                yaml.set(path + ".timestamp", entry.timestamp);
            }
        }

        try {
            yaml.save(cacheFile);
            logger.fine("LittleSkin verification cache saved (" + cache.size() + " entries)");
        } catch (IOException e) {
            logger.warning("Failed to save LittleSkin verification cache: " + e.getMessage());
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
                boolean registered = yaml.getBoolean(key + ".registered", false);
                long timestamp = yaml.getLong(key + ".timestamp", 0L);

                if (now - timestamp < expiryMs) {
                    cache.put(key, new CacheEntry(registered, timestamp));
                }
            }
            logger.info("Loaded " + cache.size() + " entries from LittleSkin verification cache");
        } catch (Exception e) {
            logger.warning("Failed to load LittleSkin verification cache: " + e.getMessage());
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
        final boolean registered;
        final long timestamp;

        CacheEntry(boolean registered, long timestamp) {
            this.registered = registered;
            this.timestamp = timestamp;
        }

        boolean isExpired(int expiryHours) {
            return System.currentTimeMillis() - timestamp > (long) expiryHours * MILLIS_PER_HOUR;
        }
    }
}
