package dev.ytlive;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** Typewriter title animation shown to every online player. Main thread only. */
final class LiveAnimator {

    private static final Component CURSOR = Component.text("▌", TextColor.color(0xAAAAAA));

    private final YtLivePlugin plugin;
    private final Deque<String> queue = new ArrayDeque<>();
    private boolean busy = false;

    LiveAnimator(YtLivePlugin plugin) {
        this.plugin = plugin;
    }

    void play(String displayName) {
        ConfigurationSection a = plugin.getConfig().getConfigurationSection("animation");
        if (a == null || !a.getBoolean("enabled", true)) return;
        queue.add(displayName);
        if (!busy) next();
    }

    private void next() {
        String display = queue.poll();
        if (display == null) {
            busy = false;
            return;
        }
        busy = true;

        ConfigurationSection a = plugin.getConfig().getConfigurationSection("animation");
        if (a == null) {
            busy = false;
            return;
        }

        String title = a.getString("title", "● ʟɪᴠᴇ ɴᴏᴡ ●");
        String sub = a.getString("subtitle", "{player} ɪs sᴛʀᴇᴀᴍɪɴɢ").replace("{player}", display);
        List<TextColor> titleColors = Fmt.colors(a.getStringList("title-gradient"), "#ff0033", "#ffe600");
        List<TextColor> subColors = Fmt.colors(a.getStringList("subtitle-gradient"), "#00e5ff", "#ff4de1");
        int tpc = Math.max(1, a.getInt("ticks-per-char", 2));
        int hold = Math.max(10, a.getInt("hold-ticks", 70));
        int fade = Math.max(0, a.getInt("fade-out-ticks", 15));
        String typeSound = a.getString("type-sound", "block.note_block.hat");
        String doneSound = a.getString("done-sound", "ui.toast.challenge_complete");

        int total = title.length() + sub.length();
        int[] step = {0};

        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            int i = step[0]++;
            boolean last = i >= total;

            int tIdx = Math.min(i, title.length());
            int sIdx = Math.max(0, Math.min(i - title.length(), sub.length()));

            Component main = Fmt.gradient(title.substring(0, tIdx), title.length(), titleColors, true);
            if (tIdx < title.length()) main = main.append(CURSOR);

            Component subtitle = Component.empty();
            if (sIdx > 0) {
                subtitle = Fmt.gradient(sub.substring(0, sIdx), sub.length(), subColors, false);
                if (sIdx < sub.length()) subtitle = subtitle.append(CURSOR);
            }

            Duration stay = ticks(last ? hold : tpc + 4);
            Duration out = last ? ticks(fade) : Duration.ZERO;
            Title t = Title.title(main, subtitle, Title.Times.times(Duration.ZERO, stay, out));

            for (Player p : Bukkit.getOnlinePlayers()) p.showTitle(t);

            if (last) {
                task.cancel();
                sound(doneSound, 1.0f);
                Bukkit.getScheduler().runTaskLater(plugin, this::next, hold + fade + 10L);
            } else {
                sound(typeSound, 0.8f + 1.2f * i / Math.max(1, total));
            }
        }, 0L, tpc);
    }

    private static Duration ticks(int ticks) {
        return Duration.ofMillis(ticks * 50L);
    }

    private static void sound(String name, float pitch) {
        if (name == null || name.isBlank()) return;
        float p = Math.max(0.5f, Math.min(2.0f, pitch));
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player.getLocation(), name, 1f, p);
        }
    }
}
