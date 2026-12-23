package dev.fastsearch.android;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads what a few words are about: a number, an address, a time, a meeting. Works on the phone alone and knows nothing of Android. */
final class SmartText {
    private static final int I = Pattern.CASE_INSENSITIVE;
    private static final String MONTH = "(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?", DAY = "(mon|tue|wed|thu|fri|sat|sun)(?:day|sday|nesday|rsday|urday|s|r|rs)?";
    private static final Pattern
            LINK = Pattern.compile("\\bhttps?://[^\\s<>\"']+|\\b(?:www\\.)?[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:com|org|net|io|app|dev|ai|co|me|bd|uk|us|in|edu|gov|info|tv|gg|xyz|de|fr|ru|jp)(?:/[^\\s<>\"']*)?(?![\\w@])", I),
            MAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+"),
            PHONE = Pattern.compile("(?<![\\w/.:-])\\+?\\(?\\d[\\d\\s().-]{6,18}\\d(?![\\w/:-])"),
            MEETING_HOST = Pattern.compile("(?:^|\\.)(?:meet\\.google\\.com|zoom\\.us|zoom\\.com|teams\\.microsoft\\.com|teams\\.live\\.com|webex\\.com|whereby\\.com|meet\\.jit\\.si|gotomeeting\\.com|gotomeet\\.me|calendly\\.com|cal\\.com|join\\.skype\\.com|chime\\.aws|bluejeans\\.com|meet\\.zoho\\.com)$", I),
            MEETING = Pattern.compile("\\b(?:meeting|meet with|meet up|appointment|interview|call with|stand-?up|webinar|conference|demo with|invitation|invited you)\\b", I),
            ASK = Pattern.compile("^(?:remind me(?: to| about| that)?|set (?:a |an )?reminder(?: to| for| about)?|reminder(?: to| for)?:?|(?:book|schedule|plan|set up|add) (?:a |an )?(?=meeting|call|appointment|interview))\\s*", I),
            QUESTION = Pattern.compile("^(?:how|what|why|who|where|when|which|can|could|should|is|are|does|do|did|will|explain|write|translate|summari[sz]e|compare|tell me|give me|help me|make me|create)\\b.*\\s", I);

    final String text;
    /** Null when there is none in the text. */
    String phone, mail, link, meetingLink, place;
    When when;
    boolean onlyPhone, onlyMail, onlyLink, question, meeting, asked;
    /** The text without its time and without "remind me to". */
    String title;

    static final class When {
        long start, end;
        /** A day without a time gets nine in the morning, which nobody typed. */
        boolean timed;
    }

    private SmartText(String text) { this.text = text; }

    static SmartText read(String typed, long now) { return read(typed, now, TimeZone.getDefault(), Locale.getDefault()); }
    static SmartText read(String typed, long now, TimeZone zone, Locale here) {
        String text = typed.trim();
        if (text.length() > 20_000) text = text.substring(0, 20_000);
        SmartText found = new SmartText(text);
        found.title = text;
        if (text.isEmpty()) return found;
        if (text.regionMatches(true, 0, "BEGIN:VCALENDAR", 0, 15)) { found.calendarFile(zone); return found; }
        Matcher links = LINK.matcher(MAIL.matcher(text).replaceAll(" "));
        while (links.find()) {
            String link = links.group().replaceAll("[.,;:!?)\\]]+$", "");
            if (!link.contains("://")) link = "https://" + link;
            if (found.link == null) found.link = link;
            if (found.meetingLink == null && meets(link)) found.meetingLink = link;
        }
        found.onlyLink = found.link != null && !text.contains(" ") && !text.contains("\n");
        Matcher mail = MAIL.matcher(text);
        if (mail.find()) { found.mail = mail.group(); found.onlyMail = found.mail.length() == text.length(); if (found.onlyMail) { found.link = null; found.onlyLink = false; } }
        if (!found.onlyLink && !found.onlyMail) found.time(LINK.matcher(text).replaceAll(" "), now, zone, here);
        Matcher phone = PHONE.matcher(LINK.matcher(text).replaceAll(" "));
        while (found.phone == null && phone.find()) {
            String number = phone.group().trim();
            int digits = number.replaceAll("\\D", "").length();
            boolean alone = number.length() == text.length();
            // "10 - 11 2025" and "2025-12-25" are times, "300 - 20" is a sum.
            if (digits < 7 || digits > 15 || !number.startsWith("+") && (number.matches("\\d{4}[-.]\\d\\d?[-.]\\d\\d?") || number.matches("\\d\\d?[-.]\\d\\d?[-.]\\d{4}") || number.matches("\\d{1,3}(?:\\.\\d{3})+") || number.matches("\\d+ - \\d+"))) continue;
            found.phone = number;
            found.onlyPhone = alone;
        }
        if (found.onlyPhone) found.when = null;
        found.meeting = found.meetingLink != null || found.when != null && MEETING.matcher(text).find();
        found.question = text.endsWith("?") || QUESTION.matcher(text).find();
        Matcher asked = ASK.matcher(found.title);
        if (asked.find()) { found.asked = true; found.title = found.title.substring(asked.end()); }
        found.title = tidy(found.title);
        return found;
    }
    static boolean meets(String link) {
        try { String host = java.net.URI.create(link).getHost(); return host != null && MEETING_HOST.matcher(host).find(); }
        catch (IllegalArgumentException odd) { return false; }
    }
    /** The first address of a meeting in a text, or null. */
    static String meeting(String text) {
        Matcher links = LINK.matcher(text.length() > 20_000 ? text.substring(0, 20_000) : text);
        while (links.find()) { String link = links.group().replaceAll("[.,;:!?)>\\]]+$", ""); if (link.startsWith("http") && meets(link)) return link; }
        return null;
    }
    private static String tidy(String title) {
        String line = "";
        for (String each : title.split("\n")) if (!each.trim().isEmpty()) { line = each; break; }
        line = LINK.matcher(line).replaceAll(" ").replaceAll("\\s+", " ").replaceAll("(?i)\\s+(?:on|at|by|from|the|for|,|-|\u00b7)+\\s*$", "").replaceAll("(?i)\\b(?:on|at|by)\\s*(?=[,.;-]|$)", "").replaceAll("^[\\s,;:.\u00b7-]+|[\\s,;:\u00b7-]+$", "").trim();
        return line.length() > 120 ? line.substring(0, 120).trim() : line;
    }

    // ---- time

    private static final Pattern
            IN = Pattern.compile("\\b(?:in|after)\\s+(\\d{1,3}|an?|half an)\\s*(min(?:ute)?s?|h(?:ou)?rs?|days?|weeks?)\\b", I),
            RELATIVE = Pattern.compile("\\b(?:day after tomorrow|tomorrow|tmrw|today|tonight|next week)\\b", I),
            WEEKDAY = Pattern.compile("\\b(?:on\\s+|this\\s+|next\\s+)?" + DAY + "\\b\\.?,?", I),
            DAY_MONTH = Pattern.compile("\\b(?:on\\s+)?(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?" + MONTH + "(?:,?\\s+(\\d{4}))?\\b", I),
            MONTH_DAY = Pattern.compile("\\b(?:on\\s+)?" + MONTH + "\\s+(\\d{1,2})(?:st|nd|rd|th)?(?![:\\d])(?:,?\\s+(\\d{4}))?\\b", I),
            ISO = Pattern.compile("\\b(\\d{4})-(\\d\\d)-(\\d\\d)(?:[T ]?)"),
            SLASHED = Pattern.compile("\\b(\\d{1,2})[/.](\\d{1,2})(?:[/.](\\d{4}|\\d\\d))?\\b"),
            SPAN = Pattern.compile("\\b(?:from\\s+|at\\s+)?(\\d{1,2})(?:[:.](\\d\\d))?\\s*([ap]\\.?m\\b\\.?)?\\s*(?:-|\u2013|\u2014|to|until)\\s*(\\d{1,2})(?:[:.](\\d\\d))?\\s*([ap]\\.?m\\b\\.?)?", I),
            CLOCK = Pattern.compile("(?:\\bat\\s+|@\\s*|\\b)(\\d{1,2}):(\\d\\d)(?::\\d\\d)?\\s*([ap]\\.?m\\b\\.?)?|(?:\\bat\\s+|@\\s*|\\b)(\\d{1,2})(?:\\.(\\d\\d))?\\s*([ap]\\.?m\\b\\.?)|(?:\\bat\\s+|@\\s*)(\\d{1,2})\\b(?!\\s*%)", I),
            PART = Pattern.compile("\\b(?:in the\\s+|this\\s+|at\\s+)?(morning|noon|afternoon|evening|night|midnight)\\b", I),
            ZONE = Pattern.compile("\\btime\\s?zone:?\\s*([A-Za-z]+/[A-Za-z_/]+)", I);

    private void time(String words, long now, TimeZone zone, Locale here) {
        Matcher named = ZONE.matcher(words);
        if (named.find() && java.util.Arrays.asList(TimeZone.getAvailableIDs()).contains(named.group(1))) zone = TimeZone.getTimeZone(named.group(1));
        Calendar day = Calendar.getInstance(zone, here), clock = Calendar.getInstance(zone, here);
        day.setTimeInMillis(now); clock.setTimeInMillis(now);
        StringBuilder rest = new StringBuilder(words);
        Matcher in = IN.matcher(rest);
        if (in.find()) {
            String count = in.group(1).toLowerCase(Locale.ROOT), unit = in.group(2).toLowerCase(Locale.ROOT);
            int number = Character.isDigit(count.charAt(0)) ? Integer.parseInt(count) : 1;
            if (unit.startsWith("m")) day.add(Calendar.MINUTE, number);
            else if (unit.startsWith("h")) day.add(Calendar.MINUTE, count.startsWith("half") ? 30 : number * 60);
            else day.add(Calendar.DAY_OF_MONTH, unit.startsWith("w") ? number * 7 : number);
            cut(rest, in);
            if (unit.startsWith("m") || unit.startsWith("h")) {
                day.set(Calendar.SECOND, 0); day.set(Calendar.MILLISECOND, 0);
                when = new When(); when.timed = true; when.start = day.getTimeInMillis(); when.end = when.start + 1_800_000;
                title = rest.toString();
                return;
            }
        }
        boolean dated = in.reset(words).find(), chosen = dated;
        int hour = -1, minute = 0, endHour = -1, endMinute = 0;
        Matcher at;
        if (!dated && (at = ISO.matcher(rest)).find() && date(day, number(at.group(3)), number(at.group(2)) - 1, at.group(1), clock)) { dated = chosen = true; cut(rest, at); }
        if (!dated && (at = DAY_MONTH.matcher(rest)).find() && date(day, number(at.group(1)), month(at.group(2)), at.group(3), clock)) { dated = chosen = true; cut(rest, at); }
        if (!dated && (at = MONTH_DAY.matcher(rest)).find() && date(day, number(at.group(2)), month(at.group(1)), at.group(3), clock)) { dated = chosen = true; cut(rest, at); }
        if (!dated && (at = SLASHED.matcher(rest)).find() && (at.group(3) != null || at.group().contains("/"))) {
            int first = number(at.group(1)), second = number(at.group(2));
            boolean monthFirst = second > 12 || "US".equals(here.getCountry()) && first <= 12;
            String year = at.group(3) == null ? null : at.group(3).length() == 2 ? "20" + at.group(3) : at.group(3);
            if (date(day, monthFirst ? second : first, (monthFirst ? first : second) - 1, year, clock)) { dated = chosen = true; cut(rest, at); }
        }
        if ((at = RELATIVE.matcher(rest)).find()) {
            String word = at.group().toLowerCase(Locale.ROOT);
            if (!dated) day.add(Calendar.DAY_OF_MONTH, word.startsWith("day") ? 2 : word.startsWith("tom") || word.startsWith("tm") ? 1 : word.startsWith("next") ? 7 : 0);
            if (word.equals("tonight")) hour = 20;
            dated = chosen = true;
            cut(rest, at);
        }
        at = WEEKDAY.matcher(rest);
        while (at.find()) {
            String said = at.group().toLowerCase(Locale.ROOT).trim();
            // "sat" and "sun" are words as well, and "wed" may be a wish.
            if (!dated && !said.matches(".*(?:day)[.,]*") && !said.startsWith("on ") && !said.startsWith("next ") && !said.startsWith("this ") && !CLOCK.matcher(rest).find()) continue;
            if (!dated) {
                int wanted = "sunmontuewedthufrisat".indexOf(at.group(1).toLowerCase(Locale.ROOT)) / 3 + 1, ahead = Math.floorMod(wanted - day.get(Calendar.DAY_OF_WEEK), 7);
                day.add(Calendar.DAY_OF_MONTH, ahead == 0 && said.startsWith("next") ? 7 : ahead);
                dated = true;
            }
            cut(rest, at);
            break;
        }
        at = SPAN.matcher(rest);
        while (at.find()) {
            // Two bare numbers are a score or a sum, not a time.
            if (at.group(2) == null && at.group(3) == null && at.group(5) == null && at.group(6) == null) continue;
            int from = number(at.group(1)), to = number(at.group(4));
            if (from > 23 || to > 24) continue;
            String late = at.group(6), early = at.group(3);
            endHour = half(to, late); endMinute = at.group(5) == null ? 0 : number(at.group(5));
            hour = half(from, early != null ? early : late != null && half(from, late) <= endHour ? late : null); minute = at.group(2) == null ? 0 : number(at.group(2));
            cut(rest, at);
            break;
        }
        if (endHour < 0 && (at = CLOCK.matcher(rest)).find()) {
            int group = at.group(1) != null ? 1 : at.group(4) != null ? 4 : 7, said = number(at.group(group));
            int past = group == 7 || at.group(group + 1) == null ? 0 : number(at.group(group + 1));
            if (said < 24 && past < 60) {
                // "at 5" is said about an afternoon.
                hour = group == 7 ? said > 0 && said < 8 ? said + 12 : said : half(said, at.group(group + 2)); minute = past;
                cut(rest, at);
            }
        }
        at = PART.matcher(rest);
        if (hour < 0 || hour == 20) if (at.find()) {
            String part = at.group(1).toLowerCase(Locale.ROOT);
            if (dated || !part.equals("night") && at.group().contains(" ") || part.equals("noon") || part.equals("midnight")) {
                hour = part.equals("morning") ? 9 : part.equals("noon") ? 12 : part.equals("afternoon") ? 15 : part.equals("evening") ? 18 : part.equals("night") ? 20 : 0;
                if (part.equals("midnight") && !dated) day.add(Calendar.DAY_OF_MONTH, 1);
                cut(rest, at);
            }
        }
        if (!dated && hour < 0) return;
        when = new When();
        when.timed = hour >= 0;
        day.set(Calendar.HOUR_OF_DAY, hour < 0 ? 9 : hour % 24); day.set(Calendar.MINUTE, minute); day.set(Calendar.SECOND, 0); day.set(Calendar.MILLISECOND, 0);
        // A time that has passed is meant for tomorrow, a weekday for the next week.
        if (day.getTimeInMillis() <= now && !chosen) day.add(Calendar.DAY_OF_MONTH, dated ? 7 : 1);
        else if (day.getTimeInMillis() <= now && hour < 0) { day.setTimeInMillis(now + 3_600_000); day.set(Calendar.MINUTE, 0); day.set(Calendar.SECOND, 0); day.set(Calendar.MILLISECOND, 0); }
        when.start = day.getTimeInMillis();
        if (endHour >= 0) {
            Calendar end = (Calendar) day.clone();
            end.set(Calendar.HOUR_OF_DAY, endHour % 24); end.set(Calendar.MINUTE, endMinute);
            if (!end.after(day)) end.add(Calendar.DAY_OF_MONTH, 1);
            when.end = end.getTimeInMillis();
        } else when.end = when.start + 1_800_000;
        title = rest.toString();
    }
    private static void cut(StringBuilder text, Matcher found) { int from = found.start(), to = found.end(); text.replace(from, to, " "); }
    private static int number(String digits) { return Integer.parseInt(digits); }
    private static int month(String name) { return "janfebmaraprmayjunjulaugsepoctnovdec".indexOf(name.toLowerCase(Locale.ROOT)) / 3; }
    private static int half(int hour, String half) { return half == null ? hour : Character.toLowerCase(half.charAt(0)) == 'p' ? hour < 12 ? hour + 12 : hour : hour == 12 ? 0 : hour; }
    private static boolean date(Calendar day, int number, int month, String year, Calendar now) {
        if (month < 0 || month > 11 || number < 1 || number > 31) return false;
        int in = year == null ? now.get(Calendar.YEAR) : number(year);
        // Without a year the next such day is meant.
        if (year == null && (month < now.get(Calendar.MONTH) || month == now.get(Calendar.MONTH) && number < now.get(Calendar.DAY_OF_MONTH))) in++;
        day.set(Calendar.DAY_OF_MONTH, 1);
        day.set(in, month, 1);
        if (number > day.getActualMaximum(Calendar.DAY_OF_MONTH)) { day.setTimeInMillis(now.getTimeInMillis()); return false; }
        day.set(Calendar.DAY_OF_MONTH, number);
        return true;
    }

    // ---- an invitation file

    private void calendarFile(TimeZone here) {
        boolean inside = false;
        when = new When();
        meeting = true; title = "";
        for (String line : text.replace("\r\n", "\n").replaceAll("\n[ \t]", "").split("\n")) {
            if (line.equals("BEGIN:VEVENT")) { inside = true; continue; }
            if (line.equals("END:VEVENT")) break;
            int colon = colon(line);
            if (!inside || colon < 0) continue;
            String head = line.substring(0, colon).toUpperCase(Locale.ROOT), name = head.split(";", 2)[0], value = line.substring(colon + 1).replace("\\n", "\n").replace("\\N", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\");
            switch (name) {
                case "SUMMARY": title = value.trim(); break;
                case "LOCATION": place = value.trim(); break;
                case "DTSTART": when.start = stamp(line.substring(0, colon), value, here); when.timed = value.contains("T"); break;
                case "DTEND": when.end = stamp(line.substring(0, colon), value, here); break;
                default:
            }
            if (name.equals("LOCATION") || name.equals("URL") || name.equals("DESCRIPTION") || name.startsWith("X-")) {
                Matcher links = LINK.matcher(value);
                while (meetingLink == null && links.find()) if (links.group().contains("://") && meets(links.group())) meetingLink = links.group().replaceAll("[.,;:!?)>\\]]+$", "");
            }
        }
        link = meetingLink;
        if (place != null && place.contains("://")) place = null;
        if (when.start == 0) when = null;
        else if (when.end <= when.start) when.end = when.start + 1_800_000;
    }
    private static int colon(String line) {
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) { char c = line.charAt(i); if (c == '"') quoted = !quoted; else if (c == ':' && !quoted) return i; }
        return -1;
    }
    private static long stamp(String head, String value, TimeZone here) {
        Matcher parts = Pattern.compile("(\\d{4})(\\d\\d)(\\d\\d)(?:T(\\d\\d)(\\d\\d)(\\d\\d)?(Z)?)?").matcher(value.trim());
        if (!parts.find()) return 0;
        TimeZone zone = here;
        Matcher named = Pattern.compile("TZID=\"?([^\";:]+)", I).matcher(head);
        if (named.find() && java.util.Arrays.asList(TimeZone.getAvailableIDs()).contains(named.group(1))) zone = TimeZone.getTimeZone(named.group(1));
        if (parts.group(7) != null) zone = TimeZone.getTimeZone("UTC");
        Calendar time = Calendar.getInstance(zone, Locale.ROOT);
        time.clear();
        time.set(number(parts.group(1)), number(parts.group(2)) - 1, number(parts.group(3)), parts.group(4) == null ? 9 : number(parts.group(4)), parts.group(5) == null ? 0 : number(parts.group(5)));
        return time.getTimeInMillis();
    }

    // ---- a question about files

    /** "Videos from yesterday", "big pdf", "screenshots this week". Null when the words are only a name. */
    static final class Files {
        /** Extensions that fit, null for any; the folder word is for screenshots and the like. */
        String kinds, folder;
        long after, before = Long.MAX_VALUE, least;
        /** What is left to look for in the name. */
        String name = "";
        boolean largest;
        boolean fits(String fileName, String parent, long size, long modified) {
            if (modified < after || modified >= before || size < least) return false;
            if (folder != null && !(parent + "/" + fileName).toLowerCase(Locale.ROOT).contains(folder)) return false;
            if (kinds == null) return true;
            int dot = fileName.lastIndexOf('.');
            return dot >= 0 && kinds.contains(" " + fileName.substring(dot + 1).toLowerCase(Locale.ROOT) + " ");
        }
    }
    private static final String PHOTOS = " jpg jpeg png gif webp heic heif avif bmp ", VIDEOS = " mp4 mkv webm mov avi 3gp m4v mpg mpeg ts flv ", MUSIC = " mp3 m4a flac wav ogg opus aac amr ",
            DOCS = " pdf doc docx odt txt md rtf ppt pptx xls xlsx csv epub ";
    static Files files(String typed, long now) {
        Files asked = new Files();
        StringBuilder rest = new StringBuilder();
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(now);
        day.set(Calendar.HOUR_OF_DAY, 0); day.set(Calendar.MINUTE, 0); day.set(Calendar.SECOND, 0); day.set(Calendar.MILLISECOND, 0);
        long midnight = day.getTimeInMillis(), whole = 86_400_000L;
        boolean any = false, typedKind = false;
        String[] words = typed.trim().toLowerCase(Locale.ROOT).split("\\s+");
        for (int i = 0; i < words.length; i++) {
            String word = words[i], next = i + 1 < words.length ? words[i + 1] : "";
            boolean known = true;
            switch (word) {
                case "photo": case "photos": case "image": case "images": case "picture": case "pictures": case "pics": asked.kinds = PHOTOS; typedKind = true; break;
                case "video": case "videos": case "movie": case "movies": asked.kinds = VIDEOS; typedKind = true; break;
                case "song": case "songs": case "music": case "audio": asked.kinds = MUSIC; typedKind = true; break;
                case "document": case "documents": case "docs": asked.kinds = DOCS; typedKind = true; break;
                case "pdf": case "pdfs": asked.kinds = " pdf "; typedKind = true; break;
                case "apk": case "apks": asked.kinds = " apk apks xapk apkm "; typedKind = true; break;
                case "zip": case "zips": case "archives": asked.kinds = " zip rar 7z tar gz "; typedKind = true; break;
                case "screenshot": case "screenshots": asked.folder = "screenshot"; asked.kinds = PHOTOS; typedKind = true; break;
                case "whatsapp": if (words.length > 1) asked.folder = "whatsapp"; else known = false; break;
                case "today": case "today's": asked.after = midnight; break;
                case "yesterday": case "yesterday's": asked.after = midnight - whole; asked.before = midnight; break;
                case "recent": case "latest": case "new": asked.after = now - 3 * whole; break;
                case "big": case "large": case "huge": case "biggest": case "largest": asked.largest = true; asked.least = 50L << 20; break;
                case "from": case "in": case "of": case "the": case "my": case "all": case "files": case "file": known = i > 0 || word.equals("my") || word.equals("all"); if (known) continue; break;
                case "this": case "last":
                    if (next.equals("week")) { asked.after = midnight - 6 * whole - (word.equals("last") ? 7 * whole : 0); if (word.equals("last")) asked.before = midnight - 6 * whole; }
                    else if (next.equals("month")) { asked.after = midnight - 30 * whole - (word.equals("last") ? 30 * whole : 0); if (word.equals("last")) asked.before = midnight - 30 * whole; }
                    else { known = false; break; }
                    i++;
                    break;
                default: known = false;
            }
            if (known) any = true; else rest.append(rest.length() == 0 ? "" : " ").append(word);
        }
        asked.name = rest.toString();
        // One word with a day needs the kind as well, or "new york" would become a filter.
        return any && (typedKind || asked.name.isEmpty() && words.length > 1) ? asked : null;
    }
}
