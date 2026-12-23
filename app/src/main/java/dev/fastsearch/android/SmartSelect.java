package dev.fastsearch.android;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.DuplicateFinder;
import dev.fastsearch.core.FileEntry;

import java.io.File;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Sorts a list into reasons a file can go. Every file has exactly one reason, clear cases start
 * ticked, and nothing is selected until the plan is accepted. Selecting never removes anything.
 */
final class SmartSelect {
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final int MOST_INSTALLERS = 80;

    /** Files that share one reason. */
    static final class Reason {
        final int title, why;
        final boolean clear;
        final List<FileEntry> files = new ArrayList<>();
        long bytes;
        Reason(int title, int why, boolean clear) { this.title = title; this.why = why; this.clear = clear; }
        void add(FileEntry file) { files.add(file); bytes = DuplicateReview.add(bytes, Math.max(0, file.size)); }
    }

    private static final class Plan {
        private final Map<Integer, Reason> reasons = new LinkedHashMap<>();
        void put(int title, int why, boolean clear, FileEntry file) {
            Reason reason = reasons.get(title);
            if (reason == null) reasons.put(title, reason = new Reason(title, why, clear));
            reason.add(file);
        }
        List<Reason> ordered() {
            List<Reason> list = new ArrayList<>(reasons.values());
            list.sort(Comparator.comparing((Reason reason) -> !reason.clear)
                    .thenComparing(Comparator.comparingLong((Reason reason) -> reason.bytes).reversed()));
            return list;
        }
    }

    /** Background only: installers are compared with the apps on this phone. */
    static List<Reason> files(Activity activity, CleanerSheet.Mode mode, List<CleanerSheet.Row> rows) {
        Plan plan = new Plan();
        PackageManager packages = activity.getPackageManager();
        long now = System.currentTimeMillis();
        int installers = 0;
        for (CleanerSheet.Row row : rows) {
            FileEntry file = row.entry;
            String name = file.name.toLowerCase(Locale.ROOT);
            long age = file.modified > 0 && file.modified <= now ? (now - file.modified) / DAY : 0;
            if (name.endsWith(".crdownload") || name.endsWith(".opdownload"))
                plan.put(R.string.smart_partial, R.string.smart_partial_why, age >= 7, file);
            else if (row.suggestedReview && age >= 14) plan.put(R.string.smart_temp, R.string.smart_temp_why, true, file);
            else if (row.suggestedReview) plan.put(R.string.smart_temp_recent, R.string.smart_temp_recent_why, false, file);
            else if (file.generatedThumbnail()) plan.put(R.string.smart_thumbs, R.string.smart_thumbs_why, true, file);
            else if (name.endsWith(".apk") && installers++ < MOST_INSTALLERS && installed(packages, file))
                plan.put(R.string.smart_installed, R.string.smart_installed_why, true, file);
            else if (name.endsWith(".zip") || name.endsWith(".rar") || name.endsWith(".7z")) {
                if (extracted(file)) plan.put(R.string.smart_extracted, R.string.smart_extracted_why, false, file);
                else other(plan, file, age);
            } else if (mode == CleanerSheet.Mode.SCREENSHOTS && age >= 90)
                plan.put(R.string.smart_old_shots, R.string.smart_old_shots_why, true, file);
            else if (mode == CleanerSheet.Mode.SOCIAL && age >= 180)
                plan.put(R.string.smart_old_chat, R.string.smart_old_chat_why, true, file);
            else other(plan, file, age);
        }
        return plan.ordered();
    }

    private static void other(Plan plan, FileEntry file, long age) {
        if (age >= 365) plan.put(R.string.smart_year, R.string.smart_year_why, false, file);
        else if (age >= 90) plan.put(R.string.smart_quarter, R.string.smart_quarter_why, false, file);
        else plan.put(R.string.smart_recent, R.string.smart_recent_why, false, file);
    }

    private static boolean installed(PackageManager packages, FileEntry file) {
        try {
            PackageInfo installer = packages.getPackageArchiveInfo(file.path(), 0);
            if (installer == null) return false;
            PackageInfo app = packages.getPackageInfo(installer.packageName, 0);
            return version(app) >= version(installer);
        } catch (PackageManager.NameNotFoundException | RuntimeException notInstalled) { return false; }
    }
    @SuppressWarnings("deprecation")
    private static long version(PackageInfo info) {
        return android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }
    private static boolean extracted(FileEntry file) {
        String[] inside = new File(file.parent, file.name.substring(0, file.name.lastIndexOf('.'))).list();
        return inside != null && inside.length > 0;
    }

    /** Which copy of a file stays: where people keep things, then the original name, then the first one made. */
    static final Comparator<DuplicateFinder.Member> BEST = Comparator
            .comparing((DuplicateFinder.Member copy) -> !copy.protectedCopy)
            .thenComparingInt(copy -> place(copy.entry.parent))
            .thenComparing(copy -> copy.looksRenamedCopy)
            .thenComparingLong(copy -> copy.entry.modified <= 0 ? Long.MAX_VALUE : copy.entry.modified)
            .thenComparing((a, b) -> a.entry.comparePath(b.entry));
    static final Comparator<DuplicateFinder.Member> NEWEST = Comparator.comparingLong(copy -> -copy.entry.modified);
    static final Comparator<DuplicateFinder.Member> OLDEST = Comparator.comparingLong(
            copy -> copy.entry.modified <= 0 ? Long.MAX_VALUE : copy.entry.modified);

    /** 0 camera, 1 own media and documents, 2 elsewhere, 3 downloads, 4 chat apps, 5 temporary. */
    static int place(String folder) {
        String path = folder.toLowerCase(Locale.ROOT) + "/";
        if (path.contains("/tmp/") || path.contains("/temp/") || path.contains("/cache/") || path.contains("/.cache/")) return 5;
        if (path.contains("whatsapp") || path.contains("telegram") || path.contains("/signal/")
                || path.contains("/messenger/") || path.contains("/viber/")) return 4;
        if (path.contains("/dcim/")) return 0;
        if (path.contains("/download/") || path.contains("/downloads/")) return 3;
        return path.contains("/pictures/") || path.contains("/documents/") || path.contains("/music/")
                || path.contains("/movies/") ? 1 : 2;
    }

    static List<Reason> copies(DuplicateReview review, Comparator<DuplicateFinder.Member> keep, Set<String> shown) {
        Plan plan = new Plan();
        review.extras(keep, (kept, copy) -> {
            FileEntry file = copy.entry;
            if (!shown.contains(file.path())) return;
            int place = place(file.parent);
            if (copy.looksRenamedCopy) plan.put(R.string.smart_named, R.string.smart_named_why, true, file);
            else if (place == 5) plan.put(R.string.smart_copy_temp, R.string.smart_copy_temp_why, true, file);
            else if (place == 4 && place(kept.entry.parent) != 4) plan.put(R.string.smart_copy_chat, R.string.smart_copy_chat_why, true, file);
            else if (place == 3 && place(kept.entry.parent) != 3) plan.put(R.string.smart_copy_downloads, R.string.smart_copy_downloads_why, true, file);
            else if (file.parent.equals(kept.entry.parent)) plan.put(R.string.smart_copy_same, R.string.smart_copy_same_why, true, file);
            else plan.put(R.string.smart_copy_other, R.string.smart_copy_other_why, false, file);
        });
        return plan.ordered();
    }

    interface Copies { List<Reason> plan(Comparator<DuplicateFinder.Member> keep); }
    interface Accept { void selected(Set<String> paths, Comparator<DuplicateFinder.Member> keep); }

    private final Activity activity;
    private final AppSheet sheet;
    private final LinearLayout list;
    private final Button accept;
    private final int limit;
    private final Set<Integer> ticked = new HashSet<>();
    private List<Reason> reasons;
    private Comparator<DuplicateFinder.Member> keep = BEST;

    /** Copies is null for ordinary files. */
    static AppSheet show(Activity activity, List<Reason> found, Copies copies, int leftOut, int limit, Accept accepted) {
        return new SmartSelect(activity, found, copies, leftOut, limit, accepted).sheet;
    }

    private SmartSelect(Activity activity, List<Reason> found, Copies copies, int leftOut, int limit, Accept accepted) {
        this.activity = activity;
        this.limit = limit;
        sheet = new AppSheet(activity, activity.getString(R.string.cleaner_smart_select));
        if (copies != null) sheet.content.addView(keepChoice(copies));
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(list, new LinearLayout.LayoutParams(-1, -2));
        String note = activity.getString(copies != null ? R.string.cleaner_smart_dup_note : R.string.smart_review_note);
        if (leftOut > 0) note = activity.getString(R.string.smart_left_out, count(leftOut)) + " " + note;
        TextView notes = sheet.text(note, 13, sheet.theme.muted);
        notes.setPaddingRelative(dp(8), dp(10), dp(8), dp(10));
        sheet.content.addView(notes);
        accept = sheet.action("", true, false, null);
        accept.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(52)));
        accept.setOnClickListener(view -> {
            // The biggest files first when there are more than one clean-up can take.
            List<FileEntry> chosen = new ArrayList<>();
            for (Reason reason : reasons) if (ticked.contains(reason.title)) chosen.addAll(reason.files);
            chosen.sort(Comparator.comparingLong((FileEntry file) -> file.size).reversed());
            Set<String> paths = new HashSet<>();
            for (FileEntry file : chosen.subList(0, Math.min(limit, chosen.size()))) paths.add(file.path());
            sheet.dismiss();
            accepted.selected(paths, keep);
        });
        use(found);
    }

    private void use(List<Reason> found) {
        reasons = found;
        ticked.clear();
        for (Reason reason : found) if (reason.clear) ticked.add(reason.title);
        list.removeAllViews();
        for (Reason reason : found) list.addView(line(reason), new LinearLayout.LayoutParams(-1, -2));
        total();
    }

    private View line(Reason reason) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPaddingRelative(0, dp(6), dp(8), dp(6));
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(sheet.theme.ink & 0x00FFFFFF | 0x1F000000), null, AppSheet.shape(-1, dp(14))));
        CheckBox tick = new Controls.Tick(activity);
        tick.setButtonTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{sheet.theme.accent, sheet.theme.muted}));
        tick.setClickable(false);
        tick.setFocusable(false);
        tick.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tick.setChecked(ticked.contains(reason.title));
        row.addView(tick, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPaddingRelative(dp(2), 0, dp(12), 0);
        TextView title = sheet.text(activity.getString(reason.title), 15, sheet.theme.ink);
        title.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        words.addView(title);
        TextView why = sheet.text(activity.getString(reason.why), 13, sheet.theme.muted);
        why.setPadding(0, dp(2), 0, 0);
        words.addView(why);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout amount = new LinearLayout(activity);
        amount.setOrientation(LinearLayout.VERTICAL);
        amount.setGravity(Gravity.END);
        TextView size = sheet.text(MainActivity.size(reason.bytes), 15, sheet.theme.ink);
        size.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        amount.addView(size, new LinearLayout.LayoutParams(-2, -2));
        amount.addView(sheet.text(count(reason.files.size()), 13, sheet.theme.muted), new LinearLayout.LayoutParams(-2, -2));
        row.addView(amount);
        row.setOnClickListener(view -> {
            if (!ticked.remove(reason.title)) ticked.add(reason.title);
            tick.setChecked(ticked.contains(reason.title));
            row.setSelected(tick.isChecked());
            TouchFeedback.play(view, TouchFeedback.Cue.TAP);
            total();
        });
        row.setSelected(tick.isChecked());
        return row;
    }

    private void total() {
        int files = 0;
        long bytes = 0;
        for (Reason reason : reasons) if (ticked.contains(reason.title)) {
            files += reason.files.size();
            bytes = DuplicateReview.add(bytes, reason.bytes);
        }
        accept.setEnabled(files > 0);
        accept.setText(files == 0 ? activity.getString(R.string.smart_pick_reason)
                : files > limit ? activity.getString(R.string.smart_accept_most, number(limit))
                : activity.getString(R.string.smart_accept, count(files), MainActivity.size(bytes)));
    }

    /** Which copy stays, as one three-part switch. */
    private View keepChoice(Copies copies) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        bar.setBackground(AppSheet.shape(sheet.theme.container, dp(16)));
        int[] labels = {R.string.smart_keep_best, R.string.smart_keep_newest, R.string.smart_keep_oldest};
        List<Comparator<DuplicateFinder.Member>> orders = new ArrayList<>();
        orders.add(BEST); orders.add(NEWEST); orders.add(OLDEST);
        TextView[] parts = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            TextView part = parts[i] = sheet.text(activity.getString(labels[i]), 14, sheet.theme.ink);
            part.setTypeface(activity.getResources().getFont(R.font.inter_medium));
            part.setGravity(Gravity.CENTER);
            part.setFocusable(true);
            part.setOnClickListener(view -> {
                keep = orders.get(index);
                paint(parts, index);
                use(copies.plan(keep));
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
            });
            bar.addView(part, new LinearLayout.LayoutParams(0, dp(44), 1));
        }
        paint(parts, 0);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.bottomMargin = dp(8);
        bar.setLayoutParams(place);
        return bar;
    }
    private void paint(TextView[] parts, int chosen) {
        for (int i = 0; i < parts.length; i++) {
            parts[i].setSelected(i == chosen);
            parts[i].setTextColor(i == chosen ? sheet.theme.keyActionInk() : sheet.theme.ink);
            parts[i].setBackground(i == chosen ? AppSheet.shape(sheet.theme.keyActionFill(), dp(20)) : null);
        }
    }

    private String count(int files) {
        return activity.getResources().getQuantityString(R.plurals.cleaner_file_count, files, number(files));
    }
    private static String number(int value) { return NumberFormat.getIntegerInstance().format(value); }
    private int dp(int value) { return sheet.dp(value); }
}
