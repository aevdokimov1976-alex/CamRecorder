package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Keeps existing recorder status strings stable and translates them for display. */
final class UiLanguage {
    private static final String KEY = "language";
    private static volatile boolean english;
    private static volatile Catalog catalog;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("recorder", Context.MODE_PRIVATE);
    }

    static boolean selected(Context context) { return prefs(context).contains(KEY); }
    static boolean english() { return english; }

    static void initialize(Context context) {
        english = "en".equals(prefs(context).getString(KEY, "ru"));
        if (english) load(context);
    }

    static boolean select(Context context, boolean useEnglish) {
        if (useEnglish) load(context);
        if (!prefs(context).edit().putString(KEY, useEnglish ? "en" : "ru").commit()) return false;
        english = useEnglish;
        return true;
    }

    static Context localized(Context base) {
        if (!selected(base)) return base;
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(Locale.forLanguageTag(prefs(base).getString(KEY,"ru")));
        return base.createConfigurationContext(config);
    }

    static String show(String text) {
        Catalog current = catalog;
        if (!english || current == null || text == null || text.isEmpty()) return text;
        String exact = current.entries.get(text);
        if (exact != null) return exact;
        Matcher match = current.fragments.matcher(text);
        if (!match.find()) return text;
        StringBuffer output = new StringBuffer(text.length());
        do {
            match.appendReplacement(output, Matcher.quoteReplacement(current.entries.get(match.group())));
        } while (match.find());
        return match.appendTail(output).toString();
    }

    private static synchronized void load(Context context) {
        if (catalog != null) return;
        Map<String,String> entries = new HashMap<>();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                context.getAssets().open("recorder-en.tsv"),StandardCharsets.UTF_8))) {
            for (String line; (line=lines.readLine())!=null;) {
                int tab = line.indexOf('\t');
                if (tab > 0) entries.put(unescape(line.substring(0,tab)),unescape(line.substring(tab+1)));
            }
        } catch (IOException e) {
            Log.e("CamRecorder","Could not load UI translations",e);
            return;
        }
        List<String> phrases = new ArrayList<>(entries.keySet());
        phrases.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        List<String> alternatives = new ArrayList<>();
        for (String phrase : phrases) {
            String prefix = cyrillic(phrase.charAt(0)) ? "(?<![А-Яа-яЁё])" : "";
            String suffix = cyrillic(phrase.charAt(phrase.length()-1)) ? "(?![А-Яа-яЁё])" : "";
            alternatives.add(prefix+Pattern.quote(phrase)+suffix);
        }
        catalog = new Catalog(entries,Pattern.compile(String.join("|",alternatives)));
    }

    private static boolean cyrillic(char value) {
        return (value >= 'А' && value <= 'я') || value == 'Ё' || value == 'ё';
    }

    private static String unescape(String value) { return value.replace("\\n","\n"); }

    private static final class Catalog {
        final Map<String,String> entries;
        final Pattern fragments;

        Catalog(Map<String,String> entries, Pattern fragments) {
            this.entries = entries;
            this.fragments = fragments;
        }
    }
}
