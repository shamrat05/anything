package dev.fastsearch.android;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Which picture says what a button's words say. Words without a clear picture stay words. */
final class ActionIcon {
    private ActionIcon() {}

    private static final Object[] WORDS = {
            "(delete|remove|erase|move to trash|удал|в корзину|মুছ)", R.drawable.ic_delete,
            "(cancel|close|dismiss|not now|stay here|discard|отмен|закры|не сейчас|остаться|বাতিল|বন্ধ)", R.drawable.ic_close,
            "(share|send|подел|отправ|শেয়ার)", R.drawable.ic_share,
            "(copy|копир|скопир|কপি)", R.drawable.ic_copy,
            "(paste|встав|পেস্ট)", R.drawable.ic_paste,
            "(move here|move files|move \\d|перемест)", R.drawable.ic_cut,
            "(new tab|новая вкладка)", R.drawable.ic_tab_add,
            "(new folder|create folder|новая папка|создать папку)", R.drawable.ic_new_folder,
            "(add|new|create|добав|созда|нов|যোগ|তৈরি)", R.drawable.ic_plus,
            "(save (a )?(copy|zip|m4a|file|text|report|page|video|audio)|download|сохранить (копию|zip|m4a|файл|текст)|скача|загруз|ডাউনলোড)", R.drawable.ic_download,
            "(save|apply|done|ok|okay|allow|confirm|use|accept|got it|finish|сохран|примен|готово|ок|разреш|подтверд|использ|принять|понятно|সংরক্ষণ|সম্পন্ন|প্রয়োগ|অনুমতি)", R.drawable.ic_check,
            "(install|update|установ|обнов(ить|ление) (при|до))", R.drawable.ic_app_update,
            "(reset|restore|undo|сброс|восстанов|вернуть)", R.drawable.ic_undo,
            "(redo|повторить действие)", R.drawable.ic_redo,
            "(retry|try again|refresh|reload|rescan|scan|повтор|обнов|скан|আবার)", R.drawable.ic_refresh,
            "(choose app|open in|open with|choose browser|open site|visit|открыть (в|с помощью|сайт))", R.drawable.ic_browser_external,
            "(extract|unpack|zip|извлеч|распак)", R.drawable.ic_archive,
            "(import|импорт)", R.drawable.ic_download,
            "(choose|browse|pick|выбрать|обзор|বেছে)", R.drawable.ic_folder,
            "(open|show|view|откры|показ|খুল|দেখ)", R.drawable.ic_open_full,
            "(search|find|inspect|найти|поиск|искать|খুঁজ)", R.drawable.ic_search,
            "(replace|swap|замен|поменять)", R.drawable.ic_swap,
            "(rename|переимен)", R.drawable.ic_rename,
            "(edit|adjust|change|измен|редакт|настроить|সম্পাদন)", R.drawable.ic_pencil,
            "(next|continue|review|далее|продолж|провер|পরবর্তী)", R.drawable.ic_viewer_next,
            "(previous|back|назад|предыдущ)", R.drawable.ic_viewer_previous,
            "(preview|предпросмотр)", R.drawable.ic_settings_quick_preview,
            "(play|start|run|resume|запус|воспроизв|начать|возобнов|শুরু|চালান)", R.drawable.ic_play,
            "(unlock|разблок)", R.drawable.ic_check,
            "(pause|пауза|приостан)", R.drawable.ic_pause,
            "(stop|стоп|останов|থামান)", R.drawable.ic_stop,
            "(select|выделить)", R.drawable.ic_select,
            "(clear|очист)", R.drawable.ic_cleaner,
            "(smart select|умный выбор)", R.drawable.ic_menu_auto,
            "(rotate|поверн)", R.drawable.ic_media_rotate,
            "(translate|перевести)", R.drawable.ic_settings_language,
            "(settings|options|настройки|параметры)", R.drawable.ic_options,
    };
    private static final Pattern[] FORMS = new Pattern[WORDS.length / 2];
    static {
        for (int i = 0; i < FORMS.length; i++)
            FORMS[i] = Pattern.compile("^" + WORDS[i * 2], Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }
    private static final Pattern LETTER = Pattern.compile("[a-z]", Pattern.CASE_INSENSITIVE);
    private static final Pattern AMOUNT = Pattern.compile("(?<![\\p{L}\\d.,])(\\d[\\d,.\\u00a0]*)\\s+\\p{L}");

    /** 0 when no picture is clear enough. */
    static int of(CharSequence label) {
        if (label == null) return 0;
        String words = label.toString().trim();
        if (words.length() < 2 || words.length() > 48) return 0;
        for (int i = 0; i < FORMS.length; i++) {
            Matcher found = FORMS[i].matcher(words);
            if (!found.lookingAt()) continue;
            // An English verb has to be the whole word: "Address" is not "Add".
            int end = found.end();
            boolean inside = end < words.length() && LETTER.matcher(words.substring(end - 1, end)).matches() && LETTER.matcher(words.substring(end, end + 1)).matches();
            if (!inside) return (Integer) WORDS[i * 2 + 1];
        }
        return 0;
    }
    /** The number of things an action covers, such as 2 in "Use 2 files". */
    static String amount(CharSequence label) {
        Matcher number = AMOUNT.matcher(label);
        return number.find() ? number.group(1).trim() : "";
    }
}
