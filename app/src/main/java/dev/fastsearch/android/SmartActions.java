package dev.fastsearch.android;

import android.app.Activity;
import android.app.SearchManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.provider.ContactsContract;
import android.telephony.PhoneNumberUtils;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** What can be done with a few words, the likeliest first. Nothing leaves the phone before one of these is tapped. */
final class SmartActions {
    static final class Act {
        final String id, label;
        final Drawable icon;
        final Runnable run;
        Act(String id, String label, Drawable icon, Runnable run) { this.id = id; this.label = label; this.icon = icon; this.run = run; }
    }
    private static final String USED = "smartUsed:";
    private static final String[][] MINDS = {{"chatgpt", "ChatGPT", "com.openai.chatgpt", "https://chatgpt.com/?q="}, {"claude", "Claude", "com.anthropic.claude", "https://claude.ai/new?q="},
            {"gemini", "Gemini", "com.google.android.apps.bard", null}, {"perplexity", "Perplexity", "ai.perplexity.app.android", null}, {"copilot", "Copilot", "com.microsoft.copilot", null}, {"deepseek", "DeepSeek", "com.deepseek.chat", null}};

    private final Activity activity;
    private final UiTheme theme;
    private final SharedPreferences prefs;
    private final Runnable changed;
    private final List<Act> acts = new ArrayList<>();

    SmartActions(Activity activity, UiTheme theme, Runnable changed) {
        this.activity = activity; this.theme = theme; this.changed = changed;
        prefs = activity.getSharedPreferences("ui", Context.MODE_PRIVATE);
    }

    /** known: a contact with this number is already on the screen. */
    List<Act> of(SmartText text, boolean known) {
        acts.clear();
        String kind;
        if (text.onlyPhone) { kind = "phone"; number(text.phone, known); }
        else if (text.onlyMail) { kind = "mail"; mail(text.mail); }
        else if (text.meeting) { kind = "meeting"; plan(text); if (text.link != null) link(text.link); keep(text); }
        else if (text.when != null || text.asked) { kind = "time"; plan(text); keep(text); web(text); minds(text); }
        else if (text.onlyLink) { kind = "link"; link(text.link); keep(text); }
        else if (text.question) { kind = "ask"; minds(text); web(text); keep(text); more(text); }
        else {
            kind = "text";
            web(text); keep(text);
            add("remind", R.string.plan_remind, R.drawable.ic_alarm, () -> plan(text, false));
            minds(text); more(text);
        }
        if (!text.onlyPhone && text.phone != null) number(text.phone, known);
        if (!text.onlyMail && text.mail != null) mail(text.mail);
        if (!text.onlyLink && !text.meeting && text.link != null) link(text.link);
        add("copy", R.string.menu_copy, R.drawable.ic_copy, () -> copy(activity, text.text));
        add("share", R.string.menu_share, R.drawable.ic_share, () -> open(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.text), null)));
        // What is really used moves forward, for each kind of text by itself.
        List<Act> sorted = new ArrayList<>();
        for (Act act : acts) {
            boolean twice = false;
            for (Act old : sorted) twice |= old.id.equals(act.id);
            if (!twice) sorted.add(new Act(act.id, act.label, act.icon, () -> { String key = USED + kind + ":" + act.id; prefs.edit().putInt(key, Math.min(1000, prefs.getInt(key, 0) + 1)).apply(); act.run.run(); }));
        }
        sorted.sort((a, b) -> Integer.compare(prefs.getInt(USED + kind + ":" + b.id, 0), prefs.getInt(USED + kind + ":" + a.id, 0)));
        return sorted;
    }

    // ---- what there is

    private void number(String phone, boolean known) {
        String plain = phone.replaceAll("[^+\\d]", "");
        add("call", R.string.device_details_call, R.drawable.ic_call, () -> call(activity, plain));
        add("whatsapp", "WhatsApp", app("com.whatsapp", "com.whatsapp.w4b"), R.drawable.ic_type_message, () -> whatsapp(activity, plain));
        add("sms", R.string.device_details_message, R.drawable.ic_message, () -> message(activity, plain));
        if (!known) add("contact", R.string.find_save_contact, R.drawable.ic_type_contact, () -> open(new Intent(Intent.ACTION_INSERT_OR_EDIT).setType(ContactsContract.Contacts.CONTENT_ITEM_TYPE).putExtra(ContactsContract.Intents.Insert.PHONE, plain)));
        Drawable telegram = app("org.telegram.messenger");
        if (telegram != null) add("telegram", "Telegram", telegram, 0, () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?phone=" + international(activity, plain)))));
        add("whois", R.string.find_web, R.drawable.ic_web_search, () -> search(phone));
    }
    private void mail(String mail) {
        add("mail", R.string.device_details_send_email, R.drawable.ic_mail, () -> open(new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(mail, "@")))));
        add("mailcontact", R.string.find_save_contact, R.drawable.ic_type_contact, () -> open(new Intent(Intent.ACTION_INSERT_OR_EDIT).setType(ContactsContract.Contacts.CONTENT_ITEM_TYPE).putExtra(ContactsContract.Intents.Insert.EMAIL, mail)));
    }
    private void link(String link) {
        URI address = NewsReader.address(link);
        if (address == null) return;
        add("open", R.string.find_open_here, R.drawable.ic_navigation_globe, () -> activity.startActivity(BrowserActivity.openAddress(activity, address)));
        add("outside", R.string.find_open_app, R.drawable.ic_browser_external, () -> open(Reminders.link(link)));
        add("pin", R.string.today_pin_add, R.drawable.ic_bookmark_add, () -> { TodayPage.pin(prefs, address); say(R.string.find_saved); changed.run(); });
    }
    private void plan(SmartText text) {
        String when = text.when == null ? "" : Reminders.time(activity, text.when.start);
        if (text.meeting) add("meeting", when.isEmpty() ? activity.getString(R.string.plan_meeting) : when, null, R.drawable.ic_calendar, () -> plan(text, true));
        add("remind", when.isEmpty() || text.meeting ? activity.getString(R.string.plan_remind) : when, null, R.drawable.ic_alarm, () -> plan(text, false));
        if (!text.meeting) add("meeting", R.string.plan_meeting, R.drawable.ic_calendar, () -> plan(text, true));
    }
    private void plan(SmartText text, boolean meeting) {
        Reminders.Item item = PlanSheet.draft(text, meeting);
        if (!meeting) { item.meeting = false; item.before = 0; }
        AppSheet sheet = PlanSheet.open(activity, item, saved -> changed.run());
        if (activity instanceof ShareTextActivity) sheet.setOnDismissListener(closed -> ((ShareTextActivity) activity).leave());
    }
    private void keep(SmartText text) {
        add("note", R.string.notes_new, R.drawable.ic_note, () -> {
            NoteStore notes = new NoteStore(activity);
            java.io.File file = notes.create("");
            try { notes.save(file, text.text); activity.startActivity(NotesActivity.note(activity, file)); changed.run(); }
            catch (java.io.IOException failed) { say(R.string.notes_not_saved); }
        });
        if (text.text.length() < 200) add("task", R.string.find_task, R.drawable.ic_check, () -> {
            try { new NoteStore(activity).addTask(text.text); say(R.string.find_saved); changed.run(); }
            catch (java.io.IOException failed) { say(R.string.notes_not_saved); }
        });
    }
    private void web(SmartText text) { add("web", R.string.find_web, R.drawable.ic_web_search, () -> search(text.text)); }
    private void minds(SmartText text) {
        for (String[] mind : MINDS) {
            Drawable icon = app(mind[2]);
            if (icon == null && mind[3] == null) continue;
            add(mind[0], mind[1], icon, R.drawable.ic_type_message, () -> {
                if (icon != null) try { activity.startActivity(new Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(mind[2]).putExtra(Intent.EXTRA_TEXT, text.text)); return; }
                catch (RuntimeException closed) { /* It takes no text from outside; its page does. */ }
                if (mind[3] == null) { copy(activity, text.text); Intent launch = activity.getPackageManager().getLaunchIntentForPackage(mind[2]); if (launch != null) open(launch); return; }
                page(mind[3] + Uri.encode(text.text.length() > 1500 ? text.text.substring(0, 1500) : text.text));
            });
        }
    }
    private void more(SmartText text) {
        String words = text.text;
        if (words.length() > 200) return;
        add("youtube", "YouTube", app("com.google.android.youtube"), R.drawable.ic_type_video, () -> {
            try { activity.startActivity(new Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra(SearchManager.QUERY, words)); }
            catch (RuntimeException missing) { page("https://www.youtube.com/results?search_query=" + Uri.encode(words)); }
        });
        add("map", R.string.today_map, R.drawable.ic_place, () -> {
            try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(words)))); }
            catch (RuntimeException missing) { page("https://www.openstreetmap.org/search?query=" + Uri.encode(words)); }
        });
        add("translate", R.string.find_translate, R.drawable.ic_settings_language, () -> page("https://translate.google.com/?sl=auto&tl=" + Locale.getDefault().getLanguage() + "&text=" + Uri.encode(words)));
        Drawable store = app("com.android.vending");
        if (store != null) add("store", "Play Store", store, 0, () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(words)))));
    }

    // ---- how it is done

    static void call(Activity activity, String number) { TodayFeed.open(activity, new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))); }
    static void message(Activity activity, String number) { TodayFeed.open(activity, new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))); }
    static void whatsapp(Activity activity, String number) {
        // Without the app its page still opens the chat, or offers the app.
        String to = international(activity, number);
        for (String app : new String[]{"com.whatsapp", "com.whatsapp.w4b"})
            try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=" + to)).setPackage(app)); return; } catch (RuntimeException missing) { /* The next one. */ }
        activity.startActivity(BrowserActivity.openAddress(activity, URI.create("https://wa.me/" + to)));
    }
    /** Digits with the country in front, as chat apps want them; the country is the one of the SIM card. */
    static String international(Context context, String number) {
        String plain = number.replaceAll("[^+\\d]", "");
        if (plain.startsWith("+")) return plain.substring(1);
        if (plain.startsWith("00")) return plain.substring(2);
        TelephonyManager phone = context.getSystemService(TelephonyManager.class);
        String country = phone == null ? "" : phone.getSimCountryIso();
        if (country == null || country.isEmpty()) country = phone == null ? "" : phone.getNetworkCountryIso();
        if (country == null || country.isEmpty()) country = Locale.getDefault().getCountry();
        String full = PhoneNumberUtils.formatNumberToE164(plain, country.toUpperCase(Locale.ROOT));
        return full == null ? plain : full.substring(1);
    }
    static void copy(Activity activity, String text) {
        activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", text));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, R.string.device_details_copied, Toast.LENGTH_SHORT).show();
    }
    void search(String words) { page("https://www.google.com/search?q=" + Uri.encode(words)); }
    private void page(String address) { activity.startActivity(BrowserActivity.openAddress(activity, URI.create(address))); }
    private void open(Intent intent) { TodayFeed.open(activity, intent); }
    private void say(int words) { Toast.makeText(activity, words, Toast.LENGTH_SHORT).show(); }
    private Drawable app(String... names) {
        for (String name : names) try { return activity.getPackageManager().getApplicationIcon(name); } catch (android.content.pm.PackageManager.NameNotFoundException missing) { /* Not here. */ }
        return null;
    }
    private void add(String id, int label, int icon, Runnable run) { add(id, activity.getString(label), null, icon, run); }
    private void add(String id, String label, Drawable own, int icon, Runnable run) { acts.add(new Act(id, label, own != null ? own : IconShape.of(activity, theme, icon, 48), run)); }

    /** An icon over one or two short words. */
    static View cell(Context context, ToolScreenStyle ui, UiTheme theme, Drawable icon, String label, Runnable run) {
        LinearLayout cell = ui.column();
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView mark = ui.shape(icon);
        if (!(icon instanceof IconShape)) mark.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        cell.addView(mark, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        TextView name = ui.text(label, 12, theme.ink);
        name.setGravity(Gravity.CENTER); name.setMaxLines(2); name.setEllipsize(TextUtils.TruncateAt.END); name.setPadding(ui.dp(2), ui.dp(6), ui.dp(2), 0);
        cell.addView(name, new LinearLayout.LayoutParams(-1, -2));
        cell.setFocusable(true); cell.setContentDescription(label);
        IconShape.springy(cell);
        cell.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); run.run(); });
        return cell;
    }
}
