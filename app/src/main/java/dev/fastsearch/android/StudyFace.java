package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.ImageSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.fastsearch.core.StudyHtml;

/** One side of a formatted card, drawn with its own style sheet, pictures and sounds. Nothing is loaded from the web and no script runs. */
@SuppressLint("ViewConstructor")
final class StudyFace extends WebView {
    private static final String HOST = "study.card", ROOT = "https://" + HOST + "/";
    private final UiTheme theme;
    private final Runnable tapped;
    private File shelf;
    private MediaPlayer player;
    private final ArrayDeque<String> queue = new ArrayDeque<>();

    StudyFace(Activity activity, UiTheme theme, Runnable tapped) {
        super(activity);
        this.theme = theme; this.tapped = tapped;
        WebSettings settings = getSettings();
        settings.setJavaScriptEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setTextZoom(Math.round(100 * getResources().getConfiguration().fontScale));
        setBackgroundColor(Color.TRANSPARENT);
        setVerticalScrollBarEnabled(false);
        setHorizontalScrollBarEnabled(false);
        // A remote goes from the card straight to its buttons.
        setFocusable(false);
        setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (HOST.equals(uri.getHost()) && uri.getPath() != null && uri.getPath().startsWith("/play/")) { queue.clear(); queue.add(uri.getPath().substring(6)); play(); }
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                // The card itself arrives as data, not from an address.
                if ("data".equals(uri.getScheme())) return null;
                String name = HOST.equals(uri.getHost()) && uri.getPath() != null && uri.getPath().length() > 1 ? uri.getPath().substring(1) : null;
                File folder = shelf;
                if (name != null && folder != null && AnkiPackage.safe(name)) {
                    File file = new File(folder, name);
                    if (file.isFile()) try { return new WebResourceResponse(kind(name), null, new FileInputStream(file)); } catch (IOException gone) { /* Shown as a missing picture. */ }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Missing", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) getParent()).removeView(view);
                destroy();
                return true;
            }
        });
        GestureDetector taps = new GestureDetector(activity, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapUp(MotionEvent event) {
                if (StudyFace.this.tapped != null && getHitTestResult().getType() != HitTestResult.SRC_ANCHOR_TYPE) StudyFace.this.tapped.run();
                return false;
            }
        });
        setOnTouchListener((view, event) -> { taps.onTouchEvent(event); return false; });
    }
    private static String kind(String name) {
        String type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        return type != null ? type : name.toLowerCase(Locale.ROOT).endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
    }

    void show(StudyStore.Note note, int ord, String side, boolean sounds) {
        shelf = note.media.isEmpty() ? null : new File(AnkiPackage.mediaRoot(getContext()), note.media);
        stop();
        Matcher found = StudyHtml.SOUND.matcher(side);
        StringBuffer body = new StringBuffer();
        while (found.find()) {
            if (sounds) queue.add(found.group(1));
            found.appendReplacement(body, Matcher.quoteReplacement("<a class=\"anyplay\" href=\"" + ROOT + "play/" + Uri.encode(found.group(1)) + "\">&#9654;&#xFE0E;</a>"));
        }
        found.appendTail(body);
        String shown = dev.fastsearch.core.TexMath.html(body.toString());
        String ink = String.format(Locale.ROOT, "#%06X", theme.ink & 0xFFFFFF), accent = String.format(Locale.ROOT, "#%06X", IconShape.solid(theme, IconShape.TEAL) & 0xFFFFFF);
        String on = String.format(Locale.ROOT, "#%06X", IconShape.onSolid(theme, IconShape.TEAL) & 0xFFFFFF);
        String css = note.kind.css;
        // The usual white page takes the colour of this app's card; a colour that a deck chose itself stays.
        boolean plain = !Pattern.compile("\\.card[^{]*\\{[^}]*background(-color)?\\s*:(?!\\s*(white|#fff(fff)?)\\b)", Pattern.CASE_INSENSITIVE).matcher(css).find();
        String page = "<!DOCTYPE html><html class=\"mobile android" + (theme.dark ? " night_mode" : "") + "\"><head><meta name=\"viewport\" content=\"width=device-width\"><base href=\"" + ROOT + "\"><style>"
                + "html{overflow-wrap:break-word;min-height:" + least + "px;display:grid;grid-template-columns:minmax(0,1fr);align-content:center}body{margin:0;padding:26px 18px;box-sizing:border-box}img,video{max-width:100%;height:auto}hr{border:0;border-top:1px solid;opacity:.25;margin:18px 0}math{font-size:1.1em}math[display=block]{margin:.6em 0;overflow-x:auto}"
                + ".cloze{font-weight:bold;color:blue}.night_mode .cloze{color:lightblue}.hint summary{opacity:.7;padding:8px}"
                + ".anyplay{display:inline-block;width:44px;height:44px;line-height:44px;border-radius:16px;text-align:center;text-decoration:none;font-size:18px;margin:6px;color:" + on + ";background:" + accent + "}"
                + "</style><style>" + css.replace("</", "<\\/") + "</style>" + (plain ? "<style>body.card{background:transparent!important" + (theme.dark ? ";color:" + ink : "") + "}</style>" : "")
                + "</head><body class=\"card card" + (ord + 1) + (theme.dark ? " nightMode night_mode" : "") + "\">" + shown + "</body></html>";
        setContentDescription(StudyHtml.words(side));
        loadDataWithBaseURL(ROOT, page, "text/html", "UTF-8", null);
        play();
    }
    private int least = 300;
    /** How tall the card is at least, in dp; a short text stands in its middle. */
    void least(int height) { least = height; }
    private void play() {
        if (player != null) { player.release(); player = null; }
        String name = queue.poll();
        if (name == null || shelf == null || !AnkiPackage.safe(name)) return;
        File file = new File(shelf, name);
        if (!file.isFile()) { play(); return; }
        MediaPlayer next = player = new MediaPlayer();
        try {
            next.setDataSource(file.getPath());
            next.setOnCompletionListener(done -> { if (player == done) play(); });
            next.setOnErrorListener((broken, what, extra) -> { if (player == broken) play(); return true; });
            next.setOnPreparedListener(MediaPlayer::start);
            next.prepareAsync();
        } catch (IOException | RuntimeException unplayable) { play(); }
    }
    void stop() { queue.clear(); if (player != null) { player.release(); player = null; } }
    @Override protected void onDetachedFromWindow() { stop(); super.onDetachedFromWindow(); }

    // ---- Formatted text in the editor

    private static final Pattern PART = Pattern.compile("<(/?)([a-zA-Z][a-zA-Z0-9]*)([^>]*)>|&nbsp;|\\r?\\n|[^<\\r\\n]+?(?=&nbsp;|<|\\r|\\n|$)|<");
    private static final Pattern COLOR = Pattern.compile("(?i)(?:^|[^-])color\\s*[:=]\\s*[\"']?\\s*(#[0-9a-f]{6}|#[0-9a-f]{3}|rgb\\(\\s*\\d+\\s*,\\s*\\d+\\s*,\\s*\\d+\\s*\\)|[a-z]+)");
    private static final Pattern SOURCE = Pattern.compile("(?i)\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    static final class Picture extends ImageSpan {
        final String name;
        Picture(BitmapDrawable picture, String name) { super(picture); this.name = name; }
    }
    /** The text with its formatting, or null when it uses more than the editor can show; then the source itself is edited. */
    static SpannableStringBuilder open(Context context, String html, File shelf) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        ArrayDeque<Object[]> stack = new ArrayDeque<>();
        Matcher parts = PART.matcher(html);
        int end = 0;
        while (parts.find()) {
            if (parts.start() != end) return null;
            end = parts.end();
            String all = parts.group(), name = parts.group(2) == null ? null : parts.group(2).toLowerCase(Locale.ROOT);
            if (name == null) {
                if (all.equals("&nbsp;")) out.append('\u00a0');
                else if (all.equals("\n") || all.equals("\r\n")) { if (out.length() > 0 && out.charAt(out.length() - 1) > ' ') out.append(' '); }
                else out.append(all.indexOf('&') < 0 ? all : android.text.Html.fromHtml(all.replace(" ", "&#32;"), 0).toString());
                continue;
            }
            boolean close = !parts.group(1).isEmpty();
            String more = parts.group(3);
            if (name.equals("br")) { out.append('\n'); continue; }
            if (name.equals("img")) {
                Matcher source = SOURCE.matcher(more);
                if (!source.find()) return null;
                String file = Uri.decode(source.group(1) != null ? source.group(1) : source.group(2) != null ? source.group(2) : source.group(3));
                Picture picture = picture(context, shelf, file);
                if (picture == null) return null;
                int from = out.length();
                out.append('\ufffc').setSpan(picture, from, from + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }
            Object style = null;
            switch (name) {
                case "b": case "strong": style = new StyleSpan(Typeface.BOLD); break;
                case "i": case "em": style = new StyleSpan(Typeface.ITALIC); break;
                case "u": style = new UnderlineSpan(); break;
                case "div": case "p": break;
                case "span": case "font":
                    if (!close) {
                        Matcher color = COLOR.matcher(more);
                        String rest = more.replaceAll("(?i)style\\s*=|color|[\"';:\\s]", "");
                        if (!color.find()) { if (!rest.isEmpty()) return null; }
                        else { Integer value = color(color.group(1)); if (value == null || !rest.replace("=", "").equalsIgnoreCase(color.group(1).replaceAll("\\s", ""))) return null; style = new ForegroundColorSpan(value); }
                    }
                    break;
                default: return null;
            }
            boolean block = name.equals("div") || name.equals("p");
            if (block && out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
            if (!close) { if (block && !more.trim().isEmpty()) return null; stack.push(new Object[]{name, out.length(), style}); continue; }
            if (stack.isEmpty() || !stack.peek()[0].equals(name)) return null;
            Object[] opened = stack.pop();
            if (opened[2] != null && (int) opened[1] < out.length()) out.setSpan(opened[2], (int) opened[1], out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (end != html.length() || !stack.isEmpty()) return null;
        while (out.length() > 0 && out.charAt(out.length() - 1) == '\n') out.delete(out.length() - 1, out.length());
        return out;
    }
    private static Integer color(String text) {
        try {
            if (text.startsWith("rgb")) { String[] part = text.replaceAll("[^0-9,]", "").split(","); return Color.rgb(Integer.parseInt(part[0]), Integer.parseInt(part[1]), Integer.parseInt(part[2])); }
            if (text.length() == 4 && text.charAt(0) == '#') text = "#" + text.charAt(1) + text.charAt(1) + text.charAt(2) + text.charAt(2) + text.charAt(3) + text.charAt(3);
            return Color.parseColor(text) | 0xFF000000;
        } catch (IllegalArgumentException unknown) { return null; }
    }
    static Picture picture(Context context, File shelf, String name) {
        if (shelf == null || !AnkiPackage.safe(name)) return null;
        String path = new File(shelf, name).getPath();
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, size);
        if (size.outWidth <= 0) return null;
        size.inJustDecodeBounds = false;
        size.inSampleSize = Math.max(1, Math.max(size.outWidth, size.outHeight) / 600);
        Bitmap image = BitmapFactory.decodeFile(path, size);
        if (image == null) return null;
        BitmapDrawable drawable = new BitmapDrawable(context.getResources(), image);
        float scale = 120 * context.getResources().getDisplayMetrics().density / Math.max(image.getHeight(), image.getWidth() * .6f);
        drawable.setBounds(0, 0, Math.round(image.getWidth() * scale), Math.round(image.getHeight() * scale));
        return new Picture(drawable, name);
    }
    static boolean formatted(Spanned text) {
        return text.getSpans(0, text.length(), Picture.class).length + text.getSpans(0, text.length(), ForegroundColorSpan.class).length
                + text.getSpans(0, text.length(), StyleSpan.class).length + lines(text, 0, text.length()).size() > 0;
    }
    /** Keyboards underline the word that is being typed; that is not formatting. */
    private static List<UnderlineSpan> lines(Spanned text, int from, int to) {
        List<UnderlineSpan> real = new ArrayList<>();
        for (UnderlineSpan span : text.getSpans(from, to, UnderlineSpan.class)) if ((text.getSpanFlags(span) & Spanned.SPAN_COMPOSING) == 0) real.add(span);
        return real;
    }
    static String close(Spanned text) {
        StringBuilder out = new StringBuilder();
        for (int at = 0, next; at < text.length(); at = next) {
            next = text.nextSpanTransition(at, text.length(), Object.class);
            Picture[] picture = text.getSpans(at, next, Picture.class);
            if (picture.length > 0) { out.append("<img src=\"").append(StudyHtml.escape(picture[0].name).replace("\"", "&quot;")).append("\">"); continue; }
            boolean bold = false, italic = false, line = !lines(text, at, next).isEmpty();
            for (StyleSpan style : text.getSpans(at, next, StyleSpan.class)) { bold |= (style.getStyle() & Typeface.BOLD) != 0; italic |= (style.getStyle() & Typeface.ITALIC) != 0; }
            ForegroundColorSpan[] colors = text.getSpans(at, next, ForegroundColorSpan.class);
            String words = StudyHtml.escape(text.subSequence(at, next).toString().replace("\ufffc", "")).replace("\u00a0", "&nbsp;");
            if (colors.length > 0) words = String.format(Locale.ROOT, "<span style=\"color: #%06x;\">%s</span>", colors[colors.length - 1].getForegroundColor() & 0xFFFFFF, words);
            if (line) words = "<u>" + words + "</u>";
            if (italic) words = "<i>" + words + "</i>";
            if (bold) words = "<b>" + words + "</b>";
            out.append(words);
        }
        return out.toString().replaceAll("</b><b>|</i><i>|</u><u>", "");
    }
    /** Puts a style on the selected words, or takes it away when all of them have it. */
    static void mark(Editable text, int from, int to, Object style) {
        if (from >= to) return;
        boolean covered = false;
        for (Object old : text.getSpans(from, to, style.getClass())) {
            if (old instanceof StyleSpan && ((StyleSpan) old).getStyle() != ((StyleSpan) style).getStyle()) continue;
            if ((text.getSpanFlags(old) & Spanned.SPAN_COMPOSING) != 0) continue;
            int start = text.getSpanStart(old), end = text.getSpanEnd(old);
            covered |= start <= from && end >= to && !(style instanceof ForegroundColorSpan);
            text.removeSpan(old);
            if (start < from) text.setSpan(copy(old), start, from, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (end > to) text.setSpan(copy(old), to, end, Spanned.SPAN_EXCLUSIVE_INCLUSIVE);
        }
        if (!covered && !(style instanceof ForegroundColorSpan && ((ForegroundColorSpan) style).getForegroundColor() == 0)) text.setSpan(style, from, to, Spanned.SPAN_EXCLUSIVE_INCLUSIVE);
    }
    private static Object copy(Object style) {
        return style instanceof StyleSpan ? new StyleSpan(((StyleSpan) style).getStyle()) : style instanceof ForegroundColorSpan ? new ForegroundColorSpan(((ForegroundColorSpan) style).getForegroundColor()) : new UnderlineSpan();
    }
}
