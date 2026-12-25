package cc.sebay.bmwebmarkers;

import com.google.gson.JsonObject;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import java.util.logging.Level;

final class ClientAuthChannel implements Listener {
    static final String CHANNEL = "bmwebmarkers:auth";
    static final String PERMISSION_ADMIN = "bmwebmarkers.admin";
    static final String PERMISSION_PUBLISH = "bmwebmarkers.publish";
    private static final long JOIN_DELAY_TICKS = 40L;

    private final BlueMapWebMarkersPlugin plugin;

    ClientAuthChannel(BlueMapWebMarkersPlugin plugin) {
        this.plugin = plugin;
    }

    void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    void unregister() {
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!plugin.isEnabled() || !plugin.isClientChannelAuthEnabled()) return;
        Player player = event.getPlayer();
        player.getScheduler().runDelayed(plugin, task -> dispatchAuthToken(player), null, JOIN_DELAY_TICKS);
    }

    void sendToOnlinePlayers() {
        if (!plugin.isEnabled() || !plugin.isClientChannelAuthEnabled()) return;
        for (Player player : new ArrayList<>(plugin.getServer().getOnlinePlayers())) {
            player.getScheduler().run(plugin, task -> dispatchAuthToken(player), null);
        }
    }

    private void dispatchAuthToken(Player player) {
        if (!plugin.isEnabled() || !player.isOnline() || !plugin.isClientChannelAuthEnabled()) return;
        boolean admin = player.hasPermission(PERMISSION_ADMIN);
        if (!admin && !player.hasPermission(PERMISSION_PUBLISH)) return;

        UUID playerId = player.getUniqueId();
        String username = player.getName();
        plugin.getServer().getAsyncScheduler().runNow(plugin, asyncTask -> {
            try {
                EditorAccess.Login login = plugin.getHttpInjector().issueInGameSession(playerId, username, admin);
                byte[] payload = encodeAuthPayload(login);
                player.getScheduler().run(plugin, sendTask -> {
                    if (plugin.isEnabled() && player.isOnline() && plugin.isClientChannelAuthEnabled()) {
                        player.sendPluginMessage(plugin, CHANNEL, payload);
                    }
                }, null);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to issue client auth token for " + username, e);
            }
        });
    }

    static byte[] encodeAuthPayload(EditorAccess.Login login) {
        JsonObject json = new JsonObject();
        json.addProperty("token", login.session());
        json.addProperty("username", login.identity().username());
        json.addProperty("defaultColor", login.identity().defaultColor());
        json.addProperty("admin", login.identity().admin());
        return encodeFriendlyUtf(json.toString());
    }

    static byte[] encodeFriendlyUtf(String text) {
        byte[] utf = text.getBytes(StandardCharsets.UTF_8);
        int length = utf.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(length + 5);
        while ((length & ~0x7F) != 0) {
            out.write((length & 0x7F) | 0x80);
            length >>>= 7;
        }
        out.write(length);
        out.write(utf, 0, utf.length);
        return out.toByteArray();
    }
}
