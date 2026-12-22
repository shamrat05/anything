package dev.fastsearch.android;

import android.content.Context;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Reads RSS and Atom feeds the owner chose. Nothing is fetched until a feed is turned on, and no cookies are sent. */
final class NewsReader {
    static final class Story {
        final String title, source, link;
        final long time;
        /** Null when the feed names none; the width is 0 when it does not say. */
        final String picture;
        final int width;
        Story(String title, String source, String link, long time, String picture, int width) {
            this.title = title; this.source = source; this.link = link; this.time = time; this.picture = picture; this.width = width;
        }
    }
    private static final int LIMIT = 2 * 1024 * 1024;

    /** Google News in the phone's language; a topic is empty for the front page. */
    static String google(String topic) {
        Locale here = Locale.getDefault();
        String language = here.getLanguage(), country = here.getCountry().isEmpty() ? "US" : here.getCountry();
        String edition = "hl=" + (language.equals("en") ? "en-" + country : language) + "&gl=" + country + "&ceid=" + country + ":" + language;
        return "https://news.google.com/rss" + (topic.isEmpty() ? "?" : "/headlines/section/topic/" + topic + "?") + edition;
    }
    static String googleSearch(String words) throws IOException {
        return google("").replace("/rss?", "/rss/search?q=" + java.net.URLEncoder.encode(words, "UTF-8") + "&");
    }

    private static File kept(Context context, String address) { return new File(context.getCacheDir(), "news-" + Integer.toHexString(address.hashCode()) + ".xml"); }
    static long age(Context context, String address) { File file = kept(context, address); return file.exists() ? System.currentTimeMillis() - file.lastModified() : Long.MAX_VALUE; }
    static List<Story> kept(Context context, String address, int most) throws IOException {
        File file = kept(context, address);
        return file.exists() ? parse(Files.readAllBytes(file.toPath()), most) : new ArrayList<>();
    }
    static List<Story> fetch(Context context, String address, int most) throws IOException {
        byte[] data = download(address);
        List<Story> stories = parse(data, most);
        if (stories.isEmpty()) throw new IOException("This address has no feed.");
        Files.write(kept(context, address).toPath(), data);
        return stories;
    }
    private static byte[] download(String address) throws IOException {
        return download(address, "application/rss+xml, application/atom+xml, application/xml, text/xml, */*;q=0.5", LIMIT);
    }
    static byte[] download(String address, String kinds, int limit) throws IOException {
        String next = address;
        for (int hop = 0; hop < 5; hop++) {
            if (!next.startsWith("https://")) throw new IOException("Only secure addresses can be read.");
            HttpURLConnection connection = (HttpURLConnection) new URL(next).openConnection();
            connection.setConnectTimeout(12_000);
            connection.setReadTimeout(12_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (feed reader)");
            connection.setRequestProperty("Accept", kinds);
            try {
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400 && connection.getHeaderField("Location") != null) {
                    next = new URL(new URL(next), connection.getHeaderField("Location")).toString();
                    continue;
                }
                if (status != 200) throw new IOException("The site answered " + status + ".");
                try (InputStream input = connection.getInputStream()) {
                    ByteArrayOutputStream data = new ByteArrayOutputStream();
                    byte[] buffer = new byte[16_384];
                    for (int read; (read = input.read(buffer)) >= 0; ) {
                        data.write(buffer, 0, read);
                        if (data.size() > limit) throw new IOException("This is too large.");
                    }
                    return data.toByteArray();
                }
            } finally { connection.disconnect(); }
        }
        throw new IOException("The site redirects too often.");
    }

    static List<Story> parse(byte[] data, int most) throws IOException {
        List<Story> stories = new ArrayList<>();
        try {
            XmlPullParser xml = Xml.newPullParser();
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            xml.setInput(new ByteArrayInputStream(data), null);
            String site = "", title = null, link = null, source = null, date = null, picture = null, body = null;
            int width = 0;
            boolean inside = false;
            for (int event = xml.getEventType(); event != XmlPullParser.END_DOCUMENT && stories.size() < most; event = xml.next()) {
                String tag = xml.getName();
                if (event == XmlPullParser.START_TAG) {
                    if (tag.equals("item") || tag.equals("entry")) { inside = true; title = link = source = date = picture = body = null; width = 0; }
                    else if (inside && (tag.equals("thumbnail") || tag.equals("content") || tag.equals("enclosure")) && xml.getAttributeValue(null, "url") != null) {
                        String address = xml.getAttributeValue(null, "url"), type = xml.getAttributeValue(null, "type"), medium = xml.getAttributeValue(null, "medium");
                        boolean image = tag.equals("thumbnail") || type != null && type.startsWith("image/") || "image".equals(medium)
                                || type == null && medium == null && !tag.equals("enclosure");
                        int wide = number(xml.getAttributeValue(null, "width"));
                        // The largest that a phone still makes use of.
                        if (image && (picture == null || wide > width && wide <= 1300)) { picture = address; width = wide; }
                    }
                    else if (inside && tag.equals("Image") && picture == null) picture = text(xml);
                    else if (inside && tag.equals("encoded")) body = text(xml);
                    else if (!xml.getNamespace().isEmpty() && !xml.getNamespace().contains("Atom")) { /* Media and other additions. */ }
                    else if (!inside && tag.equals("title") && site.isEmpty()) site = text(xml);
                    else if (inside) switch (tag) {
                        case "title": title = text(xml); break;
                        case "source": if (xml.getAttributeCount() > 0) source = text(xml); break;
                        case "pubDate": case "published": case "updated": if (date == null) date = text(xml); break;
                        case "description": case "summary": case "content": if (body == null) body = text(xml); break;
                        case "link":
                            String target = xml.getAttributeValue(null, "href"), kind = xml.getAttributeValue(null, "rel");
                            if (target == null) link = text(xml);
                            else if (link == null || kind == null || kind.equals("alternate")) link = target;
                            break;
                        default:
                    }
                } else if (event == XmlPullParser.END_TAG && inside && (tag.equals("item") || tag.equals("entry"))) {
                    inside = false;
                    if (title == null || link == null || !link.startsWith("http")) continue;
                    title = plain(title);
                    // Google repeats the paper's name at the end of every headline.
                    if (source != null && title.endsWith(" - " + source)) title = title.substring(0, title.length() - source.length() - 3);
                    if (picture == null) picture = inBody(body);
                    if (picture != null) picture = picture.trim().replaceFirst("^(http:)?//", "https://");
                    if (picture != null && !picture.startsWith("https://")) picture = null;
                    if (!title.isEmpty()) stories.add(new Story(title, source == null ? plain(site) : source, link.replaceFirst("^http://", "https://"), time(date), picture, width));
                }
            }
        } catch (org.xmlpull.v1.XmlPullParserException | RuntimeException broken) {
            if (stories.isEmpty()) throw new IOException("This address has no feed.");
        }
        return stories;
    }
    private static String text(XmlPullParser xml) throws IOException, org.xmlpull.v1.XmlPullParserException {
        StringBuilder all = new StringBuilder();
        int depth = xml.getDepth();
        for (int event = xml.next(); !(event == XmlPullParser.END_TAG && xml.getDepth() == depth) && event != XmlPullParser.END_DOCUMENT; event = xml.next())
            if (event == XmlPullParser.TEXT) all.append(xml.getText());
        return all.toString().trim();
    }
    private static String plain(String text) {
        return text.indexOf('<') < 0 && text.indexOf('&') < 0 ? text.trim() : android.text.Html.fromHtml(text, 0).toString().trim();
    }
    private static int number(String text) { try { return text == null ? 0 : Integer.parseInt(text.trim()); } catch (NumberFormatException other) { return 0; } }
    private static final java.util.regex.Pattern IMAGE = java.util.regex.Pattern.compile("<img\\b[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE),
            ADDRESS = java.util.regex.Pattern.compile("\\bsrc\\s*=\\s*[\"']([^\"']+)", java.util.regex.Pattern.CASE_INSENSITIVE);
    /** The first picture inside the text of a story, past banners and counting pixels. */
    private static String inBody(String body) {
        if (body == null) return null;
        java.util.regex.Matcher images = IMAGE.matcher(body);
        while (images.find()) {
            String image = images.group(), low = image.toLowerCase(Locale.ROOT);
            java.util.regex.Matcher address = ADDRESS.matcher(image);
            if (low.contains("advertisement") || low.contains("banner") || low.contains("width=\"1\"") || !address.find()) continue;
            String found = address.group(1).replace("&amp;", "&");
            if (!found.startsWith("data:")) return found;
        }
        return null;
    }
    /** Feeds that carry pictures, as name and address; the reader's language and country come first. */
    static List<String[]> pictured() {
        Locale here = Locale.getDefault();
        List<String[]> feeds = new ArrayList<>();
        String[][] bbc = {{"bn", "bengali"}, {"ru", "russian"}, {"ar", "arabic"}, {"hi", "hindi"}, {"es", "mundo"}, {"pt", "portuguese"}, {"fr", "afrique"}, {"tr", "turkce"}, {"ur", "urdu"}, {"in", "indonesia"}, {"id", "indonesia"}, {"vi", "vietnamese"}, {"uk", "ukrainian"}, {"fa", "persian"}};
        for (String[] language : bbc) if (language[0].equals(here.getLanguage())) feeds.add(new String[]{"BBC " + here.getDisplayLanguage(), "https://feeds.bbci.co.uk/" + language[1] + "/rss.xml"});
        if (here.getCountry().equals("BD") || here.getLanguage().equals("bn")) {
            feeds.add(new String[]{"Prothom Alo", "https://www.prothomalo.com/feed/"});
            feeds.add(new String[]{"BBC \u09ac\u09be\u0982\u09b2\u09be", "https://feeds.bbci.co.uk/bengali/rss.xml"});
        }
        feeds.add(new String[]{"BBC News", "https://feeds.bbci.co.uk/news/rss.xml"});
        feeds.add(new String[]{"BBC World", "https://feeds.bbci.co.uk/news/world/rss.xml"});
        feeds.add(new String[]{"BBC Technology", "https://feeds.bbci.co.uk/news/technology/rss.xml"});
        feeds.add(new String[]{"The Guardian", "https://www.theguardian.com/world/rss"});
        feeds.add(new String[]{"Guardian Sport", "https://www.theguardian.com/sport/rss"});
        feeds.add(new String[]{"New York Times", "https://rss.nytimes.com/services/xml/rss/nyt/World.xml"});
        feeds.add(new String[]{"Wired", "https://www.wired.com/feed/rss"});
        feeds.add(new String[]{"Ars Technica", "https://feeds.arstechnica.com/arstechnica/index"});
        List<String[]> once = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String[] feed : feeds) if (seen.add(feed[1])) once.add(feed);
        return once;
    }
    private static long time(String date) {
        if (date == null) return 0;
        for (String pattern : new String[]{"EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss z", "yyyy-MM-dd'T'HH:mm:ssX", "yyyy-MM-dd'T'HH:mm:ss.SSSX"}) {
            java.util.Date parsed = new SimpleDateFormat(pattern, Locale.US).parse(date, new ParsePosition(0));
            if (parsed != null) return parsed.getTime();
        }
        return 0;
    }
    /** Null when it cannot be a web address. */
    static URI address(String typed) {
        String text = typed.trim();
        if (!text.contains("://")) text = "https://" + text;
        try {
            URI address = new URI(text.replaceFirst("^http://", "https://"));
            return "https".equals(address.getScheme()) && address.getHost() != null && address.getHost().contains(".") ? address : null;
        } catch (java.net.URISyntaxException wrong) { return null; }
    }
    private NewsReader() {}
}
