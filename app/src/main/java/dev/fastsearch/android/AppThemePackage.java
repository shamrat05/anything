package dev.fastsearch.android;

import android.content.SharedPreferences;
import android.util.JsonReader;
import android.util.JsonToken;

import androidx.core.graphics.ColorUtils;

import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

/** A user-selected palette with no assets, executable content, or external references. */
final class AppThemePackage {
    static final int MAX_BYTES = 4096;
    static final String PREFERENCE = "importedTheme";
    private static final String FORMAT = "anything-theme-v1";
    private static final int LIGHT_CONTRAST_BACKGROUND = 0xFFE7E7E7;

    final String name;
    final int lightAccent;
    final int darkAccent;
    final String source;

    private AppThemePackage(String name, int lightAccent, int darkAccent, String source) {
        this.name = name;
        this.lightAccent = lightAccent;
        this.darkAccent = darkAccent;
        this.source = source;
    }

    static AppThemePackage selected(SharedPreferences preferences) {
        return parse(preferences.getString(PREFERENCE, null));
    }

    static AppThemePackage parse(String source) {
        if (source == null || source.length() > MAX_BYTES) return null;
        try (JsonReader reader = new JsonReader(new StringReader(source))) {
            Map<String,String> data = new HashMap<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (data.size() == 4 || reader.peek() != JsonToken.STRING
                        || data.put(key, reader.nextString()) != null) return null;
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || data.size() != 4 || !FORMAT.equals(data.get("format"))) return null;
            String label = data.get("name");
            if (label == null) return null;
            String name = label.trim();
            if (name.isEmpty() || name.length() > 48 || name.matches("(?s).*[\\p{Cc}\\p{Cf}].*")) return null;
            int light = color(data.get("lightAccent"));
            int dark = color(data.get("darkAccent"));
            if (ColorUtils.calculateContrast(light, LIGHT_CONTRAST_BACKGROUND) < 4.5
                    || ColorUtils.calculateContrast(dark, UiTheme.AMOLED_BLACK) < 4.5) return null;
            return new AppThemePackage(name, light, dark, source);
        } catch (IOException | IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    private static int color(String value) {
        if (value == null || !value.matches("#[0-9a-fA-F]{6}")) {
            throw new IllegalArgumentException("Expected an opaque RGB color.");
        }
        return 0xFF000000 | Integer.parseInt(value.substring(1), 16);
    }
}
