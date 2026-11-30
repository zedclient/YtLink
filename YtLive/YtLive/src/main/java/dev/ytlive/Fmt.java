package dev.ytlive;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.util.ArrayList;
import java.util.List;

/** Text helpers: small caps and per-character gradients. */
final class Fmt {

    private static final String NORMAL = "abcdefghijklmnopqrstuvwxyz";
    private static final String CAPS = "ᴀʙᴄᴅᴇғɢʜɪᴊᴋʟᴍɴᴏᴘǫʀsᴛᴜᴠᴡxʏᴢ";

    private Fmt() {}

    static String smallCaps(String in) {
        StringBuilder sb = new StringBuilder(in.length());
        for (char ch : in.toCharArray()) {
            int i = NORMAL.indexOf(Character.toLowerCase(ch));
            sb.append(i >= 0 ? CAPS.charAt(i) : ch);
        }
        return sb.toString();
    }

    /** Keeps only safe characters so stream titles can't tamper with console commands. */
    static String sanitize(String in) {
        String s = in.replaceAll("[^\\p{L}\\p{N} .,!?'\\-_:()&#@]", "").trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    static List<TextColor> colors(List<String> hex, String... fallback) {
        List<TextColor> out = new ArrayList<>();
        for (String h : hex) {
            TextColor c = TextColor.fromHexString(h);
            if (c != null) out.add(c);
        }
        if (out.isEmpty()) {
            for (String h : fallback) out.add(TextColor.fromHexString(h));
        }
        return out;
    }

    /**
     * Colors {@code text} as the first part of a gradient that spans {@code fullLen} characters,
     * so a typewriter effect keeps the same colors for already revealed letters.
     */
    static Component gradient(String text, int fullLen, List<TextColor> stops, boolean bold) {
        TextComponent.Builder b = Component.text();
        for (int i = 0; i < text.length(); i++) {
            float t = fullLen <= 1 ? 0f : Math.min(1f, (float) i / (fullLen - 1));
            Component ch = Component.text(String.valueOf(text.charAt(i)), sample(stops, t));
            if (bold) ch = ch.decorate(TextDecoration.BOLD);
            b.append(ch);
        }
        return b.build();
    }

    private static TextColor sample(List<TextColor> stops, float t) {
        if (stops.size() == 1) return stops.get(0);
        float scaled = t * (stops.size() - 1);
        int idx = Math.min((int) scaled, stops.size() - 2);
        float local = scaled - idx;
        TextColor a = stops.get(idx);
        TextColor b = stops.get(idx + 1);
        return TextColor.color(
                lerp(a.red(), b.red(), local),
                lerp(a.green(), b.green(), local),
                lerp(a.blue(), b.blue(), local));
    }

    private static int lerp(int a, int b, float t) {
        return Math.round(a + (b - a) * t);
    }
}
