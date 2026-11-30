package dev.ytlive;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class YtLivePlugin extends JavaPlugin {

    private static final String API = "https://www.googleapis.com/youtube/v3/";
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String PREFIX =
            "<gradient:#ff0033:#ff9500><bold>ʏᴛʟɪᴠᴇ</bold></gradient> <dark_gray>»</dark_gray> ";
    private static final List<String> SUBS =
            List.of("help", "status", "list", "reload", "check", "apitest", "test", "add", "remove");
    private static final List<String> MODES = List.of("preview", "chat", "title", "commands", "all");

    record Resp(int status, String body) {}

    record PollResult(int channels, List<String> live, List<String> failed, String error, long time) {}

    record KeyTest(boolean ok, String text) {}

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final Set<String> announced = ConcurrentHashMap.newKeySet();
    private final LiveAnimator animator = new LiveAnimator(this);
    private volatile boolean firstPoll = true;
    private volatile boolean keyWarned = false;
    private volatile PollResult last;
    private BukkitTask task;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        start(true);
    }

    @Override
    public void onDisable() {
        if (task != null) task.cancel();
    }

    /**
     * @param fresh true on server start (forget what was announced); false on /ytlive reload so
     *              streams that are already live are not announced a second time.
     */
    private void start(boolean fresh) {
        reloadConfig();
        if (task != null) task.cancel();
        if (fresh) {
            announced.clear();
            firstPoll = true;
        }
        keyWarned = false;
        task = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::doPoll, 40L, intervalSeconds() * 20L);
    }

    private long intervalSeconds() {
        return Math.max(60, getConfig().getLong("poll-interval-seconds", 180));
    }

    private boolean keyIsSet() {
        String key = getConfig().getString("api-key", "");
        return !(key.isBlank() || key.startsWith("PASTE"));
    }

    private static boolean isChannelId(String id) {
        return id.matches("UC[\\w-]{22}") && !id.matches("UCx{22}");
    }

    /** channelId -> minecraft name (valid entries only) */
    private Map<String, String> streamers() {
        Map<String, String> map = new LinkedHashMap<>();
        ConfigurationSection sec = getConfig().getConfigurationSection("streamers");
        if (sec == null) return map;
        for (String name : sec.getKeys(false)) {
            String id = sec.getString(name, "");
            if (isChannelId(id)) map.put(id, name);
        }
        return map;
    }

    private List<String> invalidStreamers() {
        List<String> bad = new ArrayList<>();
        ConfigurationSection sec = getConfig().getConfigurationSection("streamers");
        if (sec == null) return bad;
        for (String name : sec.getKeys(false)) {
            if (!isChannelId(sec.getString(name, ""))) bad.add(name);
        }
        return bad;
    }

    // ------------------------------------------------------------------ polling (async)

    private synchronized PollResult doPoll() {
        long now = System.currentTimeMillis();
        try {
            if (!keyIsSet()) {
                if (!keyWarned) {
                    getLogger().warning("No YouTube API key set in config.yml");
                    keyWarned = true;
                }
                return last = new PollResult(0, List.of(), List.of(), "No YouTube API key set in config.yml", now);
            }
            String key = getConfig().getString("api-key", "");
            Map<String, String> channels = streamers();
            if (channels.isEmpty()) {
                return last = new PollResult(0, List.of(), List.of(), "No valid streamers linked", now);
            }

            List<String> failed = new ArrayList<>();
            String error = null;

            // 1) latest uploads of every channel (1 quota unit each). Live streams appear here.
            Map<String, String> videoToChannel = new LinkedHashMap<>();
            for (Map.Entry<String, String> ch : channels.entrySet()) {
                String playlist = "UU" + ch.getKey().substring(2);
                JsonObject res = get("playlistItems?part=contentDetails&maxResults=5&playlistId="
                        + playlist + "&key=" + key);
                if (res == null || !res.has("items")) {
                    failed.add(ch.getValue());
                    continue;
                }
                for (JsonElement e : res.getAsJsonArray("items")) {
                    String videoId = e.getAsJsonObject().getAsJsonObject("contentDetails")
                            .get("videoId").getAsString();
                    videoToChannel.put(videoId, ch.getKey());
                }
            }

            // 2) which of those videos are live right now (1 unit per 50 videos)
            Set<String> liveNow = new HashSet<>();
            List<String> liveNames = new ArrayList<>();
            List<String> ids = new ArrayList<>(videoToChannel.keySet());
            boolean announceOnStart = getConfig().getBoolean("announce-already-live-on-start", true);

            for (int i = 0; i < ids.size(); i += 50) {
                List<String> chunk = ids.subList(i, Math.min(i + 50, ids.size()));
                JsonObject res = get("videos?part=snippet&id=" + String.join(",", chunk) + "&key=" + key);
                if (res == null || !res.has("items")) {
                    error = "Video status request failed (see console)";
                    continue;
                }
                JsonArray items = res.getAsJsonArray("items");
                for (JsonElement e : items) {
                    JsonObject video = e.getAsJsonObject();
                    JsonObject snippet = video.getAsJsonObject("snippet");
                    if (!"live".equals(snippet.get("liveBroadcastContent").getAsString())) continue;

                    String videoId = video.get("id").getAsString();
                    String name = channels.get(videoToChannel.get(videoId));
                    liveNow.add(videoId);
                    liveNames.add(name);
                    boolean isNew = announced.add(videoId);
                    if (isNew && (!firstPoll || announceOnStart)) {
                        announce(name, snippet.get("title").getAsString(), videoId, true, true, true);
                    }
                }
            }

            // Only forget ended streams when every request succeeded, otherwise a failed
            // request would make a running stream look "new" again on the next check.
            if (failed.isEmpty() && error == null) {
                announced.retainAll(liveNow);
                firstPoll = false;
            }
            return last = new PollResult(channels.size(), liveNames, failed, error, now);
        } catch (Exception ex) {
            getLogger().warning("Poll failed: " + ex.getMessage());
            return last = new PollResult(0, List.of(), List.of(), "Poll failed: " + ex.getMessage(), now);
        }
    }

    private Resp raw(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new Resp(resp.statusCode(), resp.body());
    }

    private JsonObject get(String path) throws Exception {
        Resp r = raw(path);
        if (r.status() != 200) {
            getLogger().warning("YouTube API returned " + r.status() + " (" + errorReason(r.body()) + ")");
            return null;
        }
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private static String errorReason(String body) {
        try {
            JsonObject err = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("error");
            JsonArray errs = err.getAsJsonArray("errors");
            if (errs != null && !errs.isEmpty()) {
                return errs.get(0).getAsJsonObject().get("reason").getAsString();
            }
            return err.has("status") ? err.get("status").getAsString() : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private KeyTest testKey(String key) {
        try {
            Resp r = raw("videos?part=id&id=dQw4w9WgXcQ&key=" + key);
            if (r.status() == 200) {
                return new KeyTest(true, "API key works. YouTube Data API v3 is enabled.");
            }
            String reason = errorReason(r.body());
            String hint = switch (reason) {
                case "keyInvalid", "badRequest" -> "The API key is invalid. Copy it again from Google Cloud.";
                case "quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded" ->
                        "Daily quota is used up. It resets at midnight Pacific Time.";
                case "accessNotConfigured", "SERVICE_DISABLED" ->
                        "Enable \"YouTube Data API v3\" for this Google Cloud project.";
                case "ipRefererBlocked", "forbidden" ->
                        "The key has restrictions that block this server. Allow this server's IP or remove the restriction.";
                default -> "Unexpected error.";
            };
            return new KeyTest(false, "HTTP " + r.status() + " (" + reason + "): " + hint);
        } catch (Exception ex) {
            return new KeyTest(false, "Request failed: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ announcement

    /** Safe to call from any thread; the work itself is moved to the main thread. */
    void announce(String mcName, String videoTitle, String videoId,
                  boolean chat, boolean title, boolean commands) {
        Bukkit.getScheduler().runTask(this, () -> {
            FileConfiguration cfg = getConfig();
            String url = "https://www.youtube.com/watch?v=" + videoId;
            String shownName = cfg.getBoolean("small-caps.player-name", true) ? Fmt.smallCaps(mcName) : mcName;
            String shownTitle = cfg.getBoolean("small-caps.video-title", false) ? Fmt.smallCaps(videoTitle) : videoTitle;

            // 1) chat message with gradients and clickable link
            List<String> lines = cfg.getStringList("chat-message");
            if (chat && cfg.getBoolean("chat-enabled", true) && !lines.isEmpty()) {
                TagResolver resolver = TagResolver.resolver(
                        Placeholder.unparsed("player", shownName),
                        Placeholder.unparsed("title", shownTitle),
                        Placeholder.parsed("url", url));
                List<Component> parts = new ArrayList<>();
                for (String line : lines) parts.add(MM.deserialize(line, resolver));
                Bukkit.getServer().sendMessage(Component.join(JoinConfiguration.newlines(), parts));
            }

            // 2) typewriter title on every screen
            if (title) animator.play(shownName);

            // 3) auto-run commands
            if (commands) runCommands(mcName, videoTitle, videoId, url);
        });
    }

    private void runCommands(String mcName, String videoTitle, String videoId, String url) {
        String safeTitle = Fmt.sanitize(videoTitle);
        for (String raw : getConfig().getStringList("commands.on-live")) {
            dispatch(raw.replace("%player%", mcName).replace("%url%", url)
                    .replace("%video_id%", videoId).replace("%title%", safeTitle));
        }
        List<String> perViewer = getConfig().getStringList("commands.per-viewer");
        if (perViewer.isEmpty()) return;
        for (Player viewer : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            for (String raw : perViewer) {
                dispatch(raw.replace("%viewer%", viewer.getName()).replace("%player%", mcName)
                        .replace("%url%", url).replace("%video_id%", videoId).replace("%title%", safeTitle));
            }
        }
    }

    private void dispatch(String command) {
        String c = command.startsWith("/") ? command.substring(1) : command;
        if (c.isBlank()) return;
        try {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c);
        } catch (Exception ex) {
            getLogger().warning("Command failed (" + c + "): " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ messaging helpers

    private static TagResolver p(String key, Object value) {
        return Placeholder.unparsed(key, String.valueOf(value));
    }

    private static void msg(CommandSender s, String mm, TagResolver... r) {
        s.sendMessage(MM.deserialize(PREFIX + mm, r));
    }

    private static void line(CommandSender s, String mm, TagResolver... r) {
        s.sendMessage(MM.deserialize("  " + mm, r));
    }

    private static String onOff(boolean on) {
        return on ? "<green>on</green>" : "<red>off</red>";
    }

    private void report(CommandSender s, PollResult r) {
        Bukkit.getScheduler().runTask(this, () -> {
            if (r.channels() == 0) {
                msg(s, "<red><e></red>", p("e", r.error()));
                return;
            }
            String names = r.live().isEmpty() ? "" : " (" + String.join(", ", r.live()) + ")";
            msg(s, "<gray>Checked</gray> <white><c></white> <gray>channel(s):</gray> <white><l> live<n></white>",
                    p("c", r.channels()), p("l", r.live().size()), p("n", names));
            if (!r.failed().isEmpty()) {
                msg(s, "<yellow>Could not read:</yellow> <white><n></white> <gray>(check the channel IDs, API key and quota)</gray>",
                        p("n", String.join(", ", r.failed())));
            }
            if (r.error() != null) msg(s, "<yellow><e></yellow>", p("e", r.error()));
        });
    }

    // ------------------------------------------------------------------ /ytlive

    private static String permFor(String sub) {
        return switch (sub) {
            case "reload" -> "ytlive.reload";
            case "test" -> "ytlive.test";
            case "check", "apitest" -> "ytlive.check";
            case "add", "remove" -> "ytlive.manage";
            default -> "ytlive.status"; // help, status, list
        };
    }

    private void help(CommandSender s, String sub, String usage, String desc) {
        if (!s.hasPermission(permFor(sub))) return;
        line(s, "<gradient:#00e5ff:#7b61ff><u></gradient> <dark_gray>-</dark_gray> <gray><d></gray>",
                p("u", usage), p("d", desc));
    }

    private void sendHelp(CommandSender s) {
        msg(s, "<gray>Commands</gray>");
        help(s, "status", "/ytlive status", "Config, last check, live streamers, quota estimate");
        help(s, "list", "/ytlive list", "Linked streamers");
        help(s, "reload", "/ytlive reload", "Reload config.yml without re-announcing live streams");
        help(s, "check", "/ytlive check", "Check YouTube right now");
        help(s, "apitest", "/ytlive apitest", "Test that the API key works");
        help(s, "test", "/ytlive test [name] [preview|chat|title|commands|all]", "Preview the announcement");
        help(s, "add", "/ytlive add <name> <channelId>", "Link a streamer");
        help(s, "remove", "/ytlive remove <name>", "Unlink a streamer");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0 || !SUBS.contains(args[0].toLowerCase())) {
            sendHelp(sender);
            return true;
        }
        String sub = args[0].toLowerCase();
        if (!sender.hasPermission(permFor(sub))) {
            msg(sender, "<red>You don't have permission for that.</red>");
            return true;
        }

        switch (sub) {
            case "help" -> sendHelp(sender);

            case "reload" -> {
                start(false);
                msg(sender, "<green>Reloaded.</green> <gray>Streamers:</gray> <white><n></white> <gray>• Interval:</gray> <white><s>s</white> <gray>• API key:</gray> <k>",
                        p("n", streamers().size()), p("s", intervalSeconds()),
                        Placeholder.parsed("k", keyIsSet() ? "<green>set</green>" : "<red>missing</red>"));
                List<String> bad = invalidStreamers();
                if (!bad.isEmpty()) {
                    msg(sender, "<yellow>Skipped (invalid channel ID):</yellow> <white><n></white>",
                            p("n", String.join(", ", bad)));
                }
            }

            case "status" -> {
                FileConfiguration c = getConfig();
                int n = streamers().size();
                long interval = intervalSeconds();
                long polls = 86400 / interval;
                long perPoll = n == 0 ? 0 : n + (long) Math.ceil(n * 5 / 50.0);
                long quota = polls * perPoll;
                boolean over = quota > 10000;

                msg(sender, "<gradient:#00e5ff:#7b61ff><bold>sᴛᴀᴛᴜs</bold></gradient>");
                line(sender, "<gray>API key:</gray> <k>",
                        Placeholder.parsed("k", keyIsSet() ? "<green>set</green>" : "<red>missing</red>"));
                line(sender, "<gray>Streamers linked:</gray> <white><v></white>", p("v", n));
                line(sender, "<gray>Check interval:</gray> <white><v>s</white>", p("v", interval));
                line(sender, "<gray>Est. quota per day:</gray> <q>",
                        Placeholder.parsed("q", (over ? "<red>" : "<green>") + quota + " / 10,000 units"
                                + (over ? "</red>" : "</green>")));

                PollResult r = last;
                if (r == null) {
                    line(sender, "<gray>Last check:</gray> <white>not yet</white>");
                } else {
                    long ago = (System.currentTimeMillis() - r.time()) / 1000;
                    String when = ago < 120 ? ago + "s ago" : (ago / 60) + "m ago";
                    line(sender, "<gray>Last check:</gray> <white><v></white>", p("v", when));
                    line(sender, "<gray>Live now:</gray> <white><v></white>",
                            p("v", r.live().isEmpty() ? "nobody" : String.join(", ", r.live())));
                    if (!r.failed().isEmpty()) {
                        line(sender, "<yellow>Failed to read:</yellow> <white><v></white>",
                                p("v", String.join(", ", r.failed())));
                    }
                    if (r.error() != null) line(sender, "<yellow><v></yellow>", p("v", r.error()));
                }
                line(sender, "<gray>Chat:</gray> <a> <gray>• Animation:</gray> <b> <gray>• Commands:</gray> <white><n></white>",
                        Placeholder.parsed("a", onOff(c.getBoolean("chat-enabled", true))),
                        Placeholder.parsed("b", onOff(c.getBoolean("animation.enabled", true))),
                        p("n", c.getStringList("commands.on-live").size()
                                + c.getStringList("commands.per-viewer").size()));
            }

            case "list" -> {
                ConfigurationSection sec = getConfig().getConfigurationSection("streamers");
                if (sec == null || sec.getKeys(false).isEmpty()) {
                    msg(sender, "<gray>No streamers linked.</gray>");
                    return true;
                }
                msg(sender, "<gray>Linked streamers</gray>");
                for (String name : sec.getKeys(false)) {
                    String id = sec.getString(name, "");
                    line(sender, "<white><n></white> <dark_gray>-></dark_gray> <v>",
                            p("n", name),
                            Placeholder.parsed("v", isChannelId(id)
                                    ? "<gray>" + id + "</gray>" : "<red>invalid channel ID</red>"));
                }
            }

            case "check" -> {
                msg(sender, "<gray>Checking YouTube…</gray>");
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> report(sender, doPoll()));
            }

            case "apitest" -> {
                if (!keyIsSet()) {
                    msg(sender, "<red>No API key set in config.yml.</red>");
                    return true;
                }
                String key = getConfig().getString("api-key", "");
                msg(sender, "<gray>Testing API key…</gray>");
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    KeyTest t = testKey(key);
                    Bukkit.getScheduler().runTask(this, () ->
                            msg(sender, t.ok() ? "<green><t></green>" : "<red><t></red>", p("t", t.text())));
                });
            }

            case "test" -> {
                String name;
                String mode;
                if (args.length >= 2 && MODES.contains(args[1].toLowerCase())) {
                    name = sender.getName();
                    mode = args[1].toLowerCase();
                } else {
                    name = args.length >= 2 ? args[1] : sender.getName();
                    mode = args.length >= 3 ? args[2].toLowerCase() : "preview";
                }
                if (!MODES.contains(mode)) {
                    msg(sender, "<red>Mode must be one of:</red> <white><m></white>", p("m", String.join(", ", MODES)));
                    return true;
                }
                boolean chat = mode.equals("preview") || mode.equals("chat") || mode.equals("all");
                boolean title = mode.equals("preview") || mode.equals("title") || mode.equals("all");
                boolean cmds = mode.equals("commands") || mode.equals("all");
                if (cmds) {
                    msg(sender, "<yellow>Running your configured commands as console for</yellow> <white><n></white><yellow>.</yellow>",
                            p("n", name));
                }
                announce(name, "Test stream title", "TEST", chat, title, cmds);
                msg(sender, "<green>Test sent</green> <gray>(mode: <m>)</gray>", p("m", mode));
            }

            case "add" -> {
                if (args.length != 3 || !isChannelId(args[2])) {
                    msg(sender, "<red>Usage:</red> <white><u></white> <gray>(ID starts with UC, 24 characters)</gray>",
                            p("u", "/ytlive add <name> <channelId>"));
                    return true;
                }
                getConfig().set("streamers." + args[1], args[2]);
                saveConfig();
                msg(sender, "<green>Linked</green> <white><n></white><green>.</green> <gray>Takes effect on the next check.</gray>",
                        p("n", args[1]));
            }

            case "remove" -> {
                if (args.length != 2) {
                    msg(sender, "<red>Usage:</red> <white><u></white>", p("u", "/ytlive remove <name>"));
                    return true;
                }
                if (!getConfig().contains("streamers." + args[1])) {
                    msg(sender, "<red>No streamer named</red> <white><n></white><red>.</red>", p("n", args[1]));
                    return true;
                }
                getConfig().set("streamers." + args[1], null);
                saveConfig();
                msg(sender, "<green>Removed</green> <white><n></white><green>.</green>", p("n", args[1]));
            }

            default -> sendHelp(sender);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        Set<String> out = new LinkedHashSet<>();
        if (args.length == 1) {
            for (String s : SUBS) if (sender.hasPermission(permFor(s))) out.add(s);
        } else {
            String sub = args[0].toLowerCase();
            if (!SUBS.contains(sub) || !sender.hasPermission(permFor(sub))) return List.of();
            ConfigurationSection sec = getConfig().getConfigurationSection("streamers");
            Set<String> linked = sec == null ? Set.of() : sec.getKeys(false);
            if (args.length == 2) {
                switch (sub) {
                    case "test" -> {
                        out.addAll(MODES);
                        out.addAll(linked);
                        Bukkit.getOnlinePlayers().forEach(pl -> out.add(pl.getName()));
                    }
                    case "add" -> Bukkit.getOnlinePlayers().forEach(pl -> out.add(pl.getName()));
                    case "remove" -> out.addAll(linked);
                    default -> { }
                }
            } else if (args.length == 3 && sub.equals("test")) {
                out.addAll(MODES);
            }
        }
        String prefix = args[args.length - 1].toLowerCase();
        List<String> result = new ArrayList<>();
        for (String s : out) if (s.toLowerCase().startsWith(prefix)) result.add(s);
        return result;
    }
}
