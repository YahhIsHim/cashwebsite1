package cash.smp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;

public class CashSmpPlugin extends JavaPlugin {

    private static final class Member {
        final String name, team, tier;
        final boolean placeholder;
        OfflinePlayer player;
        Member(String name, String team, String tier) { this.name = name; this.team = team; this.tier = tier; this.placeholder = name.equalsIgnoreCase("Template"); }
    }

    private File moneyFile;
    private File dataFolder;
    private volatile Map<String, Double> balances = new HashMap<>();
    private HttpServer server;
    private final List<Member> members = new ArrayList<>();
    private volatile String cachedJson = "{\"started\":false,\"teams\":{},\"players\":[]}";
    private volatile boolean started;
    private volatile boolean hidden;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        started = getConfig().getBoolean("started", false);
        hidden = getConfig().getBoolean("hidden", false);

        moneyFile = new File(getDataFolder().getParentFile(), getConfig().getString("money-file", "TrueCashSMP/players.yml"));
        dataFolder = new File(getDataFolder().getParentFile(), getConfig().getString("money-data-folder", "CashSMP/playerdata"));
        getLogger().info("Reading player money from " + moneyFile.getPath() + (moneyFile.exists() ? "" : " (not found yet, trying " + dataFolder.getPath() + ")"));

        loadRoster();
        resolveMembers();

        // Refresh the data every 2 seconds (40 ticks) on the main thread
        Bukkit.getScheduler().runTaskTimer(this, this::snapshot, 40L, 40L);

        startWebServer();
    }

    @Override
    public void onDisable() {
        if (server != null) server.stop(0);
    }

    /** Reloads every balance. TrueCashSMP keeps one players.yml: a section per player with "name" and "balance". */
    private void loadBalances() {
        Map<String, Double> map = new HashMap<>();
        if (moneyFile.isFile()) {
            try {
                YamlConfiguration y = YamlConfiguration.loadConfiguration(moneyFile);
                for (String key : y.getKeys(false)) {
                    ConfigurationSection sec = y.getConfigurationSection(key);
                    if (sec == null) continue;
                    String name = sec.getString("name");
                    if (name != null) map.put(name.toLowerCase(Locale.ROOT), sec.getDouble("balance", 0));
                }
            } catch (Exception ignored) {}
        } else {
            // older CashSMP plugin: one file per player
            File[] files = dataFolder.listFiles((d, n) -> n.endsWith(".yml"));
            if (files != null) {
                for (File f : files) {
                    try {
                        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
                        String name = y.getString("name");
                        if (name != null) map.put(name.toLowerCase(Locale.ROOT), y.getDouble("balance", 0));
                    } catch (Exception ignored) {}
                }
            }
        }
        balances = map;
    }

    /** Looks up the OfflinePlayer for every roster name off the main thread (name lookups can block). */
    private void resolveMembers() {
        final List<Member> copy = new ArrayList<>(members);
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            for (Member m : copy) if (!m.placeholder && m.player == null) m.player = Bukkit.getOfflinePlayer(m.name);
            Bukkit.getScheduler().runTask(this, this::snapshot);
        });
    }

    private void loadRoster() {
        members.clear();
        ConfigurationSection teams = getConfig().getConfigurationSection("teams");
        if (teams == null) return;
        for (String team : teams.getKeys(false)) {
            ConfigurationSection sec = teams.getConfigurationSection(team);
            if (sec == null) continue;
            for (String tier : sec.getKeys(false)) {
                String name = sec.getString(tier);
                if (name != null && !name.isBlank() && !name.contains("?"))
                    members.add(new Member(name, team, tier.toUpperCase()));
            }
        }
    }

    /** Runs on the main thread: reads money + stats and builds the JSON the website uses. */
    private void snapshot() {
        loadBalances();
        if (hidden) {
            // Finale mode: send no stats at all so nobody can peek through the API
            cachedJson = "{\"started\":" + started + ",\"hidden\":true,\"teams\":{},\"players\":[]}";
            return;
        }
        Map<String, Double> teamTotals = new LinkedHashMap<>();
        for (String t : List.of("jokers", "spades", "clubs", "diamonds", "aces", "hearts")) teamTotals.put(t, 0.0);

        StringBuilder players = new StringBuilder();
        for (Member m : members) {
            if (m.player == null && !m.placeholder) continue;
            double money = 0;
            int kills = 0, deaths = 0, minutes = 0;
            if (!m.placeholder) {
                money = balances.getOrDefault(m.name.toLowerCase(Locale.ROOT), 0.0);
                try { kills = m.player.getStatistic(Statistic.PLAYER_KILLS); } catch (Exception ignored) {}
                try { deaths = m.player.getStatistic(Statistic.DEATHS); } catch (Exception ignored) {}
                try { minutes = m.player.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20 / 60; } catch (Exception ignored) {}
            }

            teamTotals.merge(m.team, money, Double::sum);
            if (players.length() > 0) players.append(',');
            players.append("{\"name\":\"").append(esc(m.name))
                    .append("\",\"team\":\"").append(esc(m.team))
                    .append("\",\"tier\":\"").append(esc(m.tier))
                    .append("\",\"kills\":").append(kills)
                    .append(",\"deaths\":").append(deaths)
                    .append(",\"playtime\":").append(minutes)
                    .append(",\"money\":").append(money).append('}');
        }

        StringBuilder teams = new StringBuilder();
        for (Map.Entry<String, Double> e : teamTotals.entrySet()) {
            if (teams.length() > 0) teams.append(',');
            teams.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }

        cachedJson = "{\"started\":" + started + ",\"hidden\":false,\"teams\":{" + teams + "},\"players\":[" + players + "]}";
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void startWebServer() {
        int port = getConfig().getInt("port", 8080);
        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.start();
            getLogger().info("Cash SMP website running on port " + port);
        } catch (IOException e) {
            getLogger().severe("Could not start web server on port " + port + ": " + e.getMessage());
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/api/state")) {
                send(ex, 200, "application/json", cachedJson.getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            if (path.equals("/") || path.isEmpty()) path = "/index.html";
            if (path.contains("..")) { send(ex, 400, "text/plain", "bad".getBytes(), false); return; }
            try (InputStream in = getResource("web" + path)) {
                if (in == null) { send(ex, 404, "text/plain", "Not found".getBytes(), false); return; }
                send(ex, 200, mime(path), in.readAllBytes(), true);
            }
        } finally {
            ex.close();
        }
    }

    private void send(HttpExchange ex, int code, String type, byte[] body, boolean cache) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Cache-Control", cache ? "public, max-age=300" : "no-store");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
    }

    private static String mime(String p) {
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String n = cmd.getName().toLowerCase();
        if (n.equals("startcashwebsite")) {
            started = true;
            getConfig().set("started", true);
            saveConfig();
            snapshot();
            sender.sendMessage("§a[CashSMP] Website is now live: §fSeason 1 Has Started§a!");
            return true;
        }
        if (n.equals("stopcashwebsite")) {
            started = false;
            getConfig().set("started", false);
            saveConfig();
            snapshot();
            sender.sendMessage("§e[CashSMP] Website set back to: §fSeason 1 Coming Soon");
            return true;
        }
        if (n.equals("websiteuser")) {
            if (args.length != 2) {
                sender.sendMessage("§c[CashSMP] Usage: /websiteuser <current player> <new player>");
                return true;
            }
            String oldName = args[0], newName = args[1];
            if (!newName.matches("[A-Za-z0-9_]{3,16}")) {
                sender.sendMessage("§c[CashSMP] \"" + newName + "\" is not a valid Minecraft name.");
                return true;
            }
            ConfigurationSection teams = getConfig().getConfigurationSection("teams");
            String foundPath = null;
            if (teams != null) {
                for (String team : teams.getKeys(false)) {
                    ConfigurationSection sec = teams.getConfigurationSection(team);
                    if (sec == null) continue;
                    for (String tier : sec.getKeys(false)) {
                        String cur = sec.getString(tier);
                        if (cur == null) continue;
                        if (cur.equalsIgnoreCase(newName) && !cur.equalsIgnoreCase(oldName)) {
                            sender.sendMessage("§c[CashSMP] " + cur + " is already on the website (" + team + " " + tier + ").");
                            return true;
                        }
                        if (cur.equalsIgnoreCase(oldName)) foundPath = "teams." + team + "." + tier;
                    }
                }
            }
            if (foundPath == null) {
                sender.sendMessage("§c[CashSMP] " + oldName + " is not on the website.");
                return true;
            }
            getConfig().set(foundPath, newName);
            saveConfig();
            loadRoster();
            resolveMembers();
            sender.sendMessage("§a[CashSMP] " + oldName + " §7→ §a" + newName + " §7(" + foundPath.replace("teams.", "") + ")");
            return true;
        }
        if (n.equals("stopleaderboard")) {
            hidden = true;
            getConfig().set("hidden", true);
            saveConfig();
            snapshot();
            sender.sendMessage("§c[CashSMP] Leaderboard hidden. Website now shows: Cash SMP Finale Has Started.");
            return true;
        }
        if (n.equals("showleaderboard")) {
            hidden = false;
            getConfig().set("hidden", false);
            saveConfig();
            snapshot();
            sender.sendMessage("§a[CashSMP] Leaderboard is visible again.");
            return true;
        }
        return false;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (!cmd.getName().equalsIgnoreCase("websiteuser") || args.length != 1) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (Member m : members) {
            if (!m.placeholder && m.name.toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(m.name);
        }
        return out;
    }
}
