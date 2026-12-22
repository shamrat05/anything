package dev.fastsearch.android;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Learns which tab follows what the user just did. Each choice is counted against the action or tab
 * before it; older choices fade, so a changed habit wins after a few uses. Kept on the device only.
 */
final class TabForecast {
    /** A choice counts half as much after this many later choices from the same place. */
    private static final double KEEP = Math.pow(.5, 1 / 12.0);
    private static final double PRIOR = 2, SURE = .42, SEEN = 1.6;
    private static final int LIMIT = 40;
    private final Map<String, Map<String, Double>> from = new HashMap<>();

    void record(String before, String chosen) {
        if (before == null || chosen == null || before.equals(chosen)) return;
        Map<String, Double> row = from.computeIfAbsent(before, key -> new HashMap<>());
        row.replaceAll((key, weight) -> weight * KEEP);
        row.merge(chosen, 1.0, Double::sum);
        row.values().removeIf(weight -> weight < .05);
        if (from.size() > LIMIT) from.keySet().removeIf(key -> !key.equals(before) && total(from.get(key)) < 1);
    }

    /** The likely next tab, or null while the habit is not clear enough to act on. */
    String next(String before, List<String> available) {
        Map<String, Double> row = from.get(before);
        if (row == null) return null;
        String best = null;
        double top = 0;
        for (String name : available) {
            double weight = row.getOrDefault(name, 0.0);
            if (weight > top && !name.equals(before)) { top = weight; best = name; }
        }
        return top >= SEEN && top / (total(row) + PRIOR) >= SURE ? best : null;
    }

    private static double total(Map<String, Double> row) {
        double sum = 0;
        for (double weight : row.values()) sum += weight;
        return sum;
    }

    String write() {
        StringBuilder out = new StringBuilder();
        from.forEach((before, row) -> row.forEach((chosen, weight) ->
                out.append(before).append('\t').append(chosen).append('\t').append(Math.round(weight * 1000)).append('\n')));
        return out.toString();
    }

    static TabForecast read(String saved) {
        TabForecast forecast = new TabForecast();
        for (String line : saved.split("\n")) {
            String[] part = line.split("\t");
            if (part.length != 3) continue;
            try {
                double weight = Long.parseLong(part[2]) / 1000.0;
                if (weight > 0 && weight < 1000) forecast.from.computeIfAbsent(part[0], key -> new HashMap<>()).put(part[1], weight);
            } catch (NumberFormatException damaged) { /* Skip the line. */ }
        }
        return forecast;
    }
}
