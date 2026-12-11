package dev.fastsearch.android;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conservative orientation estimate on an OCR-only thumbnail; zero means leave pixels alone. */
final class OcrDeskew {
    static final int SIDE = 640;
    static final int MAX_COMPARE_CHARS = 16_000;
    private static final int STEPS = 16; // quarter-degree steps, ±4 degrees
    private static final int PAD = 32; // half of SIDE × tan(4°) rounds to at most 23
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{Nd}][\\p{L}\\p{M}\\p{Nd}]*");
    private static final double[] SLOPE = new double[2 * STEPS + 1];
    static {
        for (int k = -STEPS; k <= STEPS; k++) SLOPE[k + STEPS] = Math.tan(Math.toRadians(k / 4.0));
    }

    private OcrDeskew() {}

    /** Consumes an ARGB scratch buffer and returns text tilt in clockwise screen coordinates. */
    static float estimate(int[] pixels, int width, int height) {
        if (width < 128 || height < 100 || width > SIDE || height > SIDE
                || pixels.length < width * height) return 0;
        int[] histogram = new int[256];
        for (int i = 0; i < width * height; i++) {
            pixels[i] = light(pixels[i]);
            histogram[pixels[i]]++;
        }
        int paper = 255, count = 0, area = width * height;
        while (paper > 0 && (count += histogram[paper]) < area / 5) paper--;
        if (paper < 155) return 0;
        int dark = Math.min(175, paper - 57);
        int xMin = width, xMax = -1, ink = 0, mids = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int value = pixels[y * width + x];
                if (value < dark) {
                    ink++;
                    xMin = Math.min(xMin, x);
                    xMax = Math.max(xMax, x);
                } else if (value < paper - 25) mids++;
            }
        }
        if (ink < Math.max(150, area / 220) || ink > area * .18 || mids > area * .19
                || xMax - xMin < width * .35) return 0;

        // Look for horizontal alignment independently in both sides and together.
        int split = xMin + (xMax - xMin + 1) / 2;
        int[] xs = new int[ink], ys = new int[ink];
        int left = 0, right = ink;
        for (int y = 0; y < height; y++) {
            for (int x = xMin; x <= xMax; x++) {
                if (pixels[y * width + x] >= dark) continue;
                int i = x < split ? left++ : --right;
                xs[i] = x - split;
                ys[i] = y + PAD;
            }
        }
        if (left < ink * .19 || left > ink * .81) return 0;
        int rows = height + PAD * 2;
        int[] a = new int[rows], b = new int[rows], shifts = new int[width];
        double[][] scores = new double[3][SLOPE.length];
        for (int k = 0; k < SLOPE.length; k++) {
            if (Thread.currentThread().isInterrupted()) return 0;
            project(xs, ys, left, xMin - split, xMax - split, SLOPE[k], a, b, shifts);
            for (int y = 1; y < rows - 1; y++) {
                // Three-row smoothing limits angle aliasing from rounding onto integer rows.
                int aa = a[y - 1] + 2 * a[y] + a[y + 1];
                int bb = b[y - 1] + 2 * b[y] + b[y + 1];
                scores[0][k] += (aa + bb) * (aa + bb);
                scores[1][k] += aa * aa;
                scores[2][k] += bb * bb;
            }
        }
        int best = peak(scores[0]), l = peak(scores[1]), r = peak(scores[2]);
        if (Math.abs(best - STEPS) < 3 || best == 0 || best == 2 * STEPS
                || Math.abs(l - best) > 4 || Math.abs(r - best) > 4
                || scores[0][best] < scores[0][STEPS] * 1.07) return 0;

        for (int k = 0; k < SLOPE.length; k++)
            if (Math.abs(k - best) >= 6 && scores[0][k] * 1.015 > scores[0][best]) return 0;

        // Check for distinct text baselines and reject long, nearly solid rules/grid edges.
        project(xs, ys, left, xMin - split, xMax - split, SLOPE[best], a, b, shifts);
        int extent = xMax - xMin + 1;
        int[] columns = new int[width + PAD * 2];
        int minY = rows, maxY = 0;
        // A near-continuous upright rule in the corrected view is a table/page-edge signal.
        for (int i = 0; i < ink; i++) {
            minY = Math.min(minY, ys[i]);
            maxY = Math.max(maxY, ys[i]);
            int x = xs[i] + split
                    + (int) Math.round((ys[i] - PAD - height / 2) * SLOPE[best]);
            columns[x + PAD]++;
        }
        for (int column : columns)
            if (column > height * .34 && column > (maxY - minY + 1) * .63) return 0;
        int den = 0;
        for (int y = 0; y < rows; y++) {
            int n = a[y] + b[y];
            if (n >= extent * .96) return 0;
            den = Math.max(den, n);
        }
        int bands = 0, previousBandEnd = -4, run = 0;
        for (int y = 1; y < rows - 1; y++) {
            if ((a[y] + b[y]) >= den * .19) {
                run++;
            } else {
                if (run >= 5) {
                    if (y - run >= previousBandEnd + 3) bands++;
                    previousBandEnd = y;
                }
                run = 0;
            }
        }
        return bands >= 2 ? (best - STEPS) / 4f : 0;
    }

    private static int peak(double[] scores) {
        int best = STEPS;
        for (int k = 0; k < scores.length; k++)
            if (scores[k] > scores[best]) best = k;
        return best;
    }

    private static void project(int[] xs, int[] ys, int left, int lo, int hi, double slope,
            int[] a, int[] b, int[] shifts) {
        Arrays.fill(a, 0);
        Arrays.fill(b, 0);
        for (int x = lo; x <= hi; x++) shifts[x - lo] = (int) Math.round(x * slope);
        for (int i = 0; i < left; i++) a[ys[i] - shifts[xs[i] - lo]]++;
        for (int i = left; i < xs.length; i++) b[ys[i] - shifts[xs[i] - lo]]++;
    }

    // OCR confidence is a heuristic, not a correctness score. Look for substantial new
    // material AND the old printed words mostly intact/in order; ties stay with the original.
    static boolean preferRetry(String original, int originalConfidence, String retry, int retryConfidence) {
        if (retryConfidence < 80 || retryConfidence + 5 < originalConfidence
                || original.length() > MAX_COMPARE_CHARS || retry.length() > MAX_COMPARE_CHARS) return false;
        Matcher candidate = tokens(retry);
        Map<String, List<Integer>> positions = new HashMap<>();
        int target = 0, index = 0;
        while (candidate.find()) {
            String token = candidate.group();
            target += token.codePointCount(0, token.length());
            positions.computeIfAbsent(token, key -> new ArrayList<>()).add(index++);
        }
        Matcher baseline = tokens(original);
        int source = 0, retained = 0, next = 0;
        while (baseline.find()) {
            String token = baseline.group();
            int n = token.codePointCount(0, token.length());
            source += n;
            List<Integer> indexes = positions.get(token);
            if (indexes == null) continue;
            int at = Collections.binarySearch(indexes, next);
            if (at < 0) at = -at - 1;
            if (at < indexes.size()) {
                next = indexes.get(at) + 1;
                retained += n;
            }
        }
        return target - source >= Math.max(6, (source * 12 + 99) / 100)
                && retained * 100 >= source * 85;
    }

    private static Matcher tokens(String text) {
        // NFKC also folds conventional ligatures/width differences; recognition strings are
        // otherwise untouched. Normalize after lowercasing to keep comparison deterministic.
        return TOKEN.matcher(Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFKC));
    }

    private static int light(int p) {
        int y = (((p >>> 16) & 255) * 77 + ((p >>> 8) & 255) * 150 + (p & 255) * 29) >>> 8;
        int alpha = p >>> 24;
        return 255 - (255 - y) * alpha / 255;
    }
}
