package dev.entree.vchest;

import net.md_5.bungee.api.ChatColor;

import java.awt.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// https://github.com/M3II0/Spigot-Color-Utils
public class ColorUtils {

    /*
     *
     * Class Values
     *
     * */
    private static Method COLOR_FROM_CHAT_COLOR;
    private static Method CHAT_COLOR_FROM_COLOR;
    private static final boolean hexSupport;
    private static final Pattern gradient = Pattern.compile("<(#[A-Fa-f0-9]{6})>(.*?)</(#[A-Fa-f0-9]{6})>");

    static {
        try {
            COLOR_FROM_CHAT_COLOR = ChatColor.class.getDeclaredMethod("getColor");
            CHAT_COLOR_FROM_COLOR = ChatColor.class.getDeclaredMethod("of", Color.class);
        } catch (NoSuchMethodException e) {
            COLOR_FROM_CHAT_COLOR = null;
            CHAT_COLOR_FROM_COLOR = null;
        }
        hexSupport = CHAT_COLOR_FROM_COLOR != null;
    }

    /*
     *
     * Class API
     *
     * */

    public static String colorize(String text) {
        return colorize(text, '&');
    }

    /** Leaves everything that is not a valid color as it is. Returns {@code null} only for {@code null}. */
    public static String colorize(String text, char colorSymbol) {
        if (text == null) return null;
        String symbol = Pattern.quote(String.valueOf(colorSymbol));
        Pattern legacyGradient = Pattern.compile("<" + symbol + "([A-Za-z0-9])>(.*?)</" + symbol + "([A-Za-z0-9])>");
        Pattern rgb = Pattern.compile(symbol + "\\{(#[A-Fa-f0-9]{6})}");

        text = replaceAll(gradient, text, m -> hexSupport
                ? rgbGradient(m.group(2), Color.decode(m.group(1)), Color.decode(m.group(3)), colorSymbol)
                : m.group(2));
        text = replaceAll(legacyGradient, text, m -> hexSupport
                ? rgbGradient(m.group(2), fromLegacyCode(m.group(1)), fromLegacyCode(m.group(3)), colorSymbol)
                : m.group(2));
        text = replaceAll(rgb, text, m -> hexSupport
                ? fromColor(Color.decode(m.group(1))).toString()
                : "");
        return ChatColor.translateAlternateColorCodes(colorSymbol, text);
    }

    public static String removeColors(String text) {
        return ChatColor.stripColor(text);
    }

    public static List<Character> charactersWithoutColors(String text) {
        final List<Character> result = new ArrayList<>();
        if (text == null) return result;
        for (char var : removeColors(text).toCharArray()) {
            result.add(var);
        }
        return result;
    }

    public static List<String> charactersWithColors(String text) {
        return charactersWithColors(text, '§');
    }

    public static List<String> charactersWithColors(String text, char colorSymbol) {
        final List<String> result = new ArrayList<>();
        if (text == null) return result;
        StringBuilder colors = new StringBuilder();
        boolean colorInput = false;
        boolean reading = false;
        for (char var : text.toCharArray()) {
            if (colorInput) {
                colors.append(var);
                colorInput = false;
            } else {
                if (var == colorSymbol) {
                    if (!reading) {
                        colors = new StringBuilder();
                    }
                    colorInput = true;
                    reading = true;
                    colors.append(var);
                } else {
                    reading = false;
                    result.add(colors.toString() + var);
                }
            }
        }
        return result;
    }

    /*
     *
     * Class Utilities
     *
     * */

    private static String replaceAll(Pattern pattern, String text, Function<MatchResult, String> replacer) {
        return pattern.matcher(text).replaceAll(m -> Matcher.quoteReplacement(replacer.apply(m)));
    }

    private static String rgbGradient(String text, Color start, Color end, char colorSymbol) {
        final StringBuilder builder = new StringBuilder();
        text = ChatColor.translateAlternateColorCodes(colorSymbol, text);
        final List<String> characters = charactersWithColors(text);
        final double[] red = linear(start.getRed(), end.getRed(), characters.size());
        final double[] green = linear(start.getGreen(), end.getGreen(), characters.size());
        final double[] blue = linear(start.getBlue(), end.getBlue(), characters.size());
        for (int i = 0; i < characters.size(); i++) {
            String currentText = characters.get(i);
            ChatColor current = fromColor(new Color((int) Math.round(red[i]), (int) Math.round(green[i]), (int) Math.round(blue[i])));
            builder.append(current).append(currentText.replace("§r", ""));
        }
        // Codes after the last visible character belong to no character, but apply to the text that follows.
        int codes = text.length();
        while (codes >= 2 && text.charAt(codes - 2) == '§') {
            codes -= 2;
        }
        return builder.append(text, codes, text.length()).toString();
    }

    private static double[] linear(double from, double to, int max) {
        if (max == 1) return new double[]{to};
        final double[] res = new double[max];
        for (int i = 0; i < max; i++) {
            res[i] = from + i * ((to - from) / (max - 1));
        }
        return res;
    }

    /** Returns white for codes that are not a color, such as {@code l}. */
    private static Color fromLegacyCode(String code) {
        ChatColor chatColor = ChatColor.getByChar(Character.toLowerCase(code.charAt(0)));
        Color color = chatColor == null ? null : fromChatColor(chatColor);
        return color == null ? Color.WHITE : color;
    }

    private static Color fromChatColor(ChatColor color) {
        try {
            return (Color) COLOR_FROM_CHAT_COLOR.invoke(color);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new RuntimeException(e);
        }
    }

    private static ChatColor fromColor(Color color) {
        try {
            return (ChatColor) CHAT_COLOR_FROM_COLOR.invoke(null, color);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new RuntimeException(e);
        }
    }

}
