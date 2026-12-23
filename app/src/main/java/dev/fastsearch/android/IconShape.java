package dev.fastsearch.android;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.ImageButton;
import java.util.Map;

/**
 * An icon in a soft shape. The colour and the shape say what kind of thing it is; under a finger the
 * shape turns, changes and fills with the full colour.
 */
final class IconShape extends Drawable {
    static final int SLATE = 0, BLUE = 1, TEAL = 2, GREEN = 3, AMBER = 4, ORANGE = 5, PINK = 6, VIOLET = 7, RED = 8, CYAN = 9;
    private static final int[] BASE = {0xFF9AA4B8, 0xFF7C9CFF, 0xFF3FCDB9, 0xFF6BD487, 0xFFF6BE4B, 0xFFFF9562, 0xFFFF86BA, 0xFFB794FF, 0xFFFF8080, 0xFF55C7F5};

    private static final int STEPS = 144, CIRCLE = 0, SQUIRCLE = 1, COOKIE = 2, CLOVER = 3, SUN = 4, PENTAGON = 5;
    private static final float[][] SHAPES = shapes();
    private static final int[] SHAPE = {SQUIRCLE, COOKIE, SQUIRCLE, CLOVER, SQUIRCLE, PENTAGON, SUN, CLOVER, COOKIE, PENTAGON};

    /** Every outline as a distance from the middle for each direction, so any two can be mixed. */
    private static float[][] shapes() {
        float[][] all = new float[6][STEPS];
        for (int i = 0; i < STEPS; i++) {
            double at = 2 * Math.PI * i / STEPS;
            all[CIRCLE][i] = .96f;
            all[SQUIRCLE][i] = polygon(at, 4, 5) * .9f;
            all[COOKIE][i] = (float) (.94 + .055 * Math.cos(9 * at));
            double quarter = Math.PI / 2, off = (at % quarter) - quarter / 2, d = .5, r = .49;
            all[CLOVER][i] = (float) (d * Math.cos(off) + Math.sqrt(Math.max(0, r * r - d * d * Math.sin(off) * Math.sin(off))));
            all[SUN][i] = (float) (.93 + .068 * Math.cos(8 * at));
            all[PENTAGON][i] = polygon(at + Math.PI / 2 + Math.PI / 5, 5, 11) * .97f;
        }
        return all;
    }
    private static float polygon(double at, int sides, double hardness) {
        double sum = 0;
        for (int i = 0; i < sides; i++) sum += Math.pow(Math.max(0, Math.cos(at - 2 * Math.PI * i / sides)), hardness);
        return (float) Math.pow(sum, -1 / hardness);
    }

    static Path path(Path into, int from, int to, float mix, float x, float y, float radius, float turn) {
        into.rewind();
        float[] a = SHAPES[from], b = SHAPES[to];
        for (int i = 0; i < STEPS; i++) {
            double at = 2 * Math.PI * i / STEPS + Math.toRadians(turn);
            float r = radius * (a[i] + (b[i] - a[i]) * mix), px = x + r * (float) Math.cos(at), py = y + r * (float) Math.sin(at);
            if (i == 0) into.moveTo(px, py); else into.lineTo(px, py);
        }
        into.close();
        return into;
    }
    static int shape(int tone) { return SHAPE[tone]; }

    /** What an icon is about, from its name. */
    private static int tone(String name) {
        String n = name.startsWith("ic_") ? name.substring(3) : name;
        switch (n) {
            case "delete": case "stop": case "type_pdf": case "support_heart": return RED;
            case "folder": case "new_folder": case "archive": case "type_archive": case "storage_drawer_folder": case "folder_brand":
            case "folder_brand_dark": case "locations": case "connected_folder": case "rename": case "brightness": case "bookmark": case "bookmark_add": case "sort": return AMBER;
            case "history": case "type_slides": case "scripts_run": case "root": case "duplicate_finder": case "settings_touch": return ORANGE;
            case "audio": case "type_audio": case "volume": case "type_video": case "video": case "play": case "pause": case "media_speed": case "pip": case "preview_focus": return PINK;
            case "windows": case "photo": case "type_photo": case "viewer_photo_edit": case "settings_theme": case "settings_wallpaper": case "settings_accent": case "widgets":
            case "edit_text": case "type_book": case "guided_tour": case "settings_launcher": case "storage_drawer_tools": case "terminal_lab": return VIOLET;
            case "all": case "cleaner": case "download": case "app_update": case "type_sheet": case "type_apk": case "app": case "type_app": case "select": case "check":
            case "call": case "refresh": case "paste": return GREEN;
            case "storage_map": case "widget_storage": case "menu_size": case "device_info": case "map_results": case "storage_map_guide": case "settings_index":
            case "type_code": case "terminal_prompt": case "two_pane_files": case "drawer_settings": case "options": case "swap": case "panes_side": case "panes_stacked": case "settings_status": return TEAL;
            case "web_search": case "navigation_globe": case "type_web": case "browser_external": case "browser_desktop": case "share": case "mail": case "message":
            case "type_message": case "settings_language": case "help_center": case "support_guide": return CYAN;
            case "sidebar": case "list": case "compact": case "search": case "type_document": case "type_word": case "type_text": case "document": case "copy": case "file": case "file_manager_outline":
            case "workspaces": case "navigation_home": case "grid": case "type_contact": case "subtype": return BLUE;
            case "alarm": case "cut": case "steps": return ORANGE;
            case "torch": case "pencil": return AMBER;
            case "news": case "calculator": case "viewer_replay10": case "viewer_forward10": case "viewer_next": case "viewer_previous": return BLUE;
            case "viewer_fit": case "media_fill": case "media_stretch": case "media_rotate": case "close": return VIOLET;
            case "settings_quick_preview": case "open_full": return CYAN;
            case "bold": case "italic": case "strike": case "underline": case "blank": return VIOLET;
            case "palette": return PINK;
            case "undo": case "redo": return TEAL;
            case "calendar": return RED;
            case "note": return AMBER;
            case "place": return GREEN;
            case "container": return VIOLET;
            case "plus": return BLUE;
            case "battery": return GREEN;
            default: return SLATE;
        }
    }
    static int tone(Context context, int resource) {
        try { return resource == 0 ? SLATE : tone(context.getResources().getResourceEntryName(resource)); }
        catch (android.content.res.Resources.NotFoundException unknown) { return SLATE; }
    }

    // A menu keeps the drawable and forgets where it came from, so its outline is what identifies it.
    private static final Map<Integer, Integer> KNOWN = new java.util.HashMap<>();
    private static final Map<Drawable.ConstantState, Integer> SEEN = new java.util.WeakHashMap<>();
    private static int outline(Drawable drawable) {
        android.graphics.Bitmap small = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ALPHA_8);
        Rect before = drawable.copyBounds();
        drawable.setBounds(0, 0, 24, 24);
        drawable.draw(new Canvas(small));
        drawable.setBounds(before);
        java.nio.ByteBuffer dots = java.nio.ByteBuffer.allocate(small.getByteCount());
        small.copyPixelsToBuffer(dots);
        small.recycle();
        return java.util.Arrays.hashCode(dots.array());
    }
    private static int tone(Context context, Drawable drawable) {
        Drawable.ConstantState state = drawable.getConstantState();
        Integer seen = state == null ? null : SEEN.get(state);
        if (seen != null) return seen;
        if (KNOWN.isEmpty()) for (int resource : ICONS) {
            Drawable icon = context.getDrawable(resource);
            if (icon != null) KNOWN.put(outline(icon.getConstantState() == null ? icon : icon.getConstantState().newDrawable(context.getResources())), tone(context, resource));
        }
        Integer found = KNOWN.get(outline(state == null ? drawable : state.newDrawable(context.getResources())));
        int tone = found == null ? SLATE : found;
        if (state != null) SEEN.put(state, tone);
        return tone;
    }
    private static final int[] ICONS = {
            R.drawable.ic_alarm, R.drawable.ic_all, R.drawable.ic_calendar, R.drawable.ic_container, R.drawable.ic_note, R.drawable.ic_place, R.drawable.ic_app, R.drawable.ic_app_update, R.drawable.ic_archive, R.drawable.ic_audio, R.drawable.ic_bookmark,
            R.drawable.ic_bookmark_add, R.drawable.ic_brightness, R.drawable.ic_browser_desktop, R.drawable.ic_browser_external, R.drawable.ic_browser_private,
            R.drawable.ic_call, R.drawable.ic_check, R.drawable.ic_cleaner, R.drawable.ic_compact, R.drawable.ic_connected_folder, R.drawable.ic_copy,
            R.drawable.ic_cut, R.drawable.ic_delete, R.drawable.ic_device_info, R.drawable.ic_document, R.drawable.ic_download, R.drawable.ic_drawer_settings,
            R.drawable.ic_duplicate_finder, R.drawable.ic_edit_text, R.drawable.ic_file, R.drawable.ic_file_manager_outline, R.drawable.ic_folder,
            R.drawable.ic_folder_brand, R.drawable.ic_folder_brand_dark, R.drawable.ic_grid, R.drawable.ic_guided_tour, R.drawable.ic_help_center,
            R.drawable.ic_history, R.drawable.ic_list, R.drawable.ic_locations, R.drawable.ic_mail, R.drawable.ic_map_results, R.drawable.ic_media_fill,
            R.drawable.ic_media_rotate, R.drawable.ic_media_speed, R.drawable.ic_media_stretch, R.drawable.ic_menu_ascending, R.drawable.ic_menu_auto,
            R.drawable.ic_menu_size, R.drawable.ic_message, R.drawable.ic_more, R.drawable.ic_more_vertical, R.drawable.ic_navigation_globe,
            R.drawable.ic_navigation_home, R.drawable.ic_new_folder, R.drawable.ic_open_full, R.drawable.ic_options, R.drawable.ic_panes_side,
            R.drawable.ic_panes_stacked, R.drawable.ic_paste, R.drawable.ic_pause, R.drawable.ic_photo, R.drawable.ic_pip, R.drawable.ic_play,
            R.drawable.ic_preview_exit_focus, R.drawable.ic_preview_focus, R.drawable.ic_refresh, R.drawable.ic_rename, R.drawable.ic_root,
            R.drawable.ic_scripts_run, R.drawable.ic_search, R.drawable.ic_select, R.drawable.ic_settings_accent, R.drawable.ic_settings_auto_hide,
            R.drawable.ic_settings_index, R.drawable.ic_settings_language, R.drawable.ic_settings_launcher, R.drawable.ic_settings_quick_preview,
            R.drawable.ic_settings_status, R.drawable.ic_settings_theme, R.drawable.ic_settings_touch, R.drawable.ic_settings_wallpaper, R.drawable.ic_share,
            R.drawable.ic_sidebar, R.drawable.ic_sort, R.drawable.ic_stop, R.drawable.ic_storage_drawer_folder, R.drawable.ic_storage_drawer_grid,
            R.drawable.ic_storage_drawer_tools, R.drawable.ic_storage_map, R.drawable.ic_storage_map_guide, R.drawable.ic_subtype, R.drawable.ic_support_guide,
            R.drawable.ic_support_heart, R.drawable.ic_swap, R.drawable.ic_tab_add, R.drawable.ic_tab_background, R.drawable.ic_terminal_lab,
            R.drawable.ic_terminal_prompt, R.drawable.ic_two_pane_files, R.drawable.ic_type_apk, R.drawable.ic_type_app, R.drawable.ic_type_archive,
            R.drawable.ic_type_audio, R.drawable.ic_type_book, R.drawable.ic_type_code, R.drawable.ic_type_contact, R.drawable.ic_type_document,
            R.drawable.ic_type_executable, R.drawable.ic_type_file, R.drawable.ic_type_message, R.drawable.ic_type_pdf, R.drawable.ic_type_photo,
            R.drawable.ic_type_sheet, R.drawable.ic_type_slides, R.drawable.ic_type_text, R.drawable.ic_type_video, R.drawable.ic_type_web,
            R.drawable.ic_type_word, R.drawable.ic_video, R.drawable.ic_viewer_fit, R.drawable.ic_viewer_forward10, R.drawable.ic_viewer_next,
            R.drawable.ic_viewer_photo_edit, R.drawable.ic_viewer_previous, R.drawable.ic_viewer_replay10, R.drawable.ic_viewer_zoom_in,
            R.drawable.ic_viewer_zoom_out, R.drawable.ic_volume, R.drawable.ic_web_search, R.drawable.ic_widget_storage, R.drawable.ic_widgets,
            R.drawable.ic_windows, R.drawable.ic_workspace_grip, R.drawable.ic_workspaces

    };

    private static int blend(int over, int under, float part) {
        return Color.rgb(Math.round(Color.red(over) * part + Color.red(under) * (1 - part)),
                Math.round(Color.green(over) * part + Color.green(under) * (1 - part)),
                Math.round(Color.blue(over) * part + Color.blue(under) * (1 - part)));
    }
    static int base(UiTheme theme, int tone) { return theme.iconTone(tone == BLUE && theme.expressive ? theme.accent : BASE[tone]); }
    /** The quiet fill behind a resting icon, and the colour of a card about it. */
    static int container(UiTheme theme, int tone) { return theme.dark ? blend(base(theme, tone), theme.card, .24f) : blend(base(theme, tone), 0xFFFFFFFF, .26f); }
    static int card(UiTheme theme, int tone) { return theme.dark ? blend(base(theme, tone), theme.card, .10f) : blend(base(theme, tone), 0xFFFFFFFF, .13f); }
    static int glyph(UiTheme theme, int tone) { return theme.dark ? blend(base(theme, tone), 0xFFFFFFFF, .72f) : blend(base(theme, tone), 0xFF101418, .48f); }
    static int solid(UiTheme theme, int tone) { return theme.dark ? base(theme, tone) : blend(base(theme, tone), 0xFF101418, .74f); }
    static int onSolid(UiTheme theme, int tone) { return Color.luminance(solid(theme, tone)) > .3f ? 0xFF14171C : 0xFFFFFFFF; }

    static IconShape of(Context context, UiTheme theme, int resource, float sizeDp) {
        return new IconShape(context, theme, context.getDrawable(resource), tone(context, resource), sizeDp);
    }
    static IconShape toned(Context context, UiTheme theme, int resource, int tone, float sizeDp) {
        IconShape shape = new IconShape(context, theme, resource == 0 ? null : context.getDrawable(resource), tone, sizeDp);
        shape.resting |= resource == 0;
        return shape;
    }
    static IconShape of(Context context, UiTheme theme, Drawable icon, float sizeDp) {
        return new IconShape(context, theme, icon, tone(context, icon), sizeDp);
    }
    /** A plain icon button that gets its shape only while it is pressed. */
    static void quiet(ImageButton button, UiTheme theme, int resource, int resting) {
        int tone = tone(button.getContext(), resource);
        IconShape press = new IconShape(button.getContext(), theme, null, tone, 40);
        button.setBackground(press);
        int[][] states = {{android.R.attr.state_pressed}, {}};
        button.setImageTintList(new ColorStateList(states, new int[]{onSolid(theme, tone), resting}));
    }
    /** A bar icon that rests in its own tinted shape and fills when pressed or switched on. */
    static void tonal(ImageButton button, UiTheme theme, int resource) {
        int tone = tone(button.getContext(), resource);
        IconShape shape = new IconShape(button.getContext(), theme, null, tone, 38);
        shape.resting = true;
        button.setBackground(shape);
        int[][] states = {{android.R.attr.state_pressed}, {android.R.attr.state_activated}, {}};
        button.setImageTintList(new ColorStateList(states, new int[]{onSolid(theme, tone), onSolid(theme, tone), glyph(theme, tone)}));
    }
    /** The same over a picture or a video, where the colours stay the dark ones in every theme. */
    static void tonal(ImageButton button, UiTheme theme, int resource, boolean night, float sizeDp) {
        int tone = tone(button.getContext(), resource);
        IconShape shape = night && !theme.dark ? new IconShape(button.getContext(), null, night(theme, tone), SHAPE[tone], sizeDp)
                : new IconShape(button.getContext(), theme, null, tone, sizeDp);
        shape.resting = true;
        button.setBackground(shape);
        int[][] states = {{android.R.attr.state_pressed}, {android.R.attr.state_activated}, {}};
        button.setImageTintList(new ColorStateList(states, new int[]{shape.onSolid, shape.onSolid, shape.glyph}));
    }
    private static int[] night(UiTheme theme, int tone) {
        int base = theme.iconTone(BASE[tone]);
        return new int[]{blend(base, 0xFF1B1E24, .24f), base, blend(base, 0xFFFFFFFF, .72f), Color.luminance(base) > .3f ? 0xFF14171C : 0xFFFFFFFF};
    }
    /** An action by itself: quiet, or already filled when it is the main one. */
    static IconShape act(Context context, UiTheme theme, int resource, boolean strong) {
        int tone = tone(context, resource);
        int solid = solid(theme, tone), on = onSolid(theme, tone);
        return new IconShape(context, context.getDrawable(resource), new int[]{strong ? solid : container(theme, tone), solid, strong ? on : glyph(theme, tone), on}, SHAPE[tone], 46);
    }
    /** Cards and tiles give a little under the finger and spring back. */
    static void springy(View view) {
        StateListAnimator states = new StateListAnimator();
        states.addState(new int[]{android.R.attr.state_pressed}, scale(view, .955f, 110, new DecelerateInterpolator()));
        states.addState(new int[]{}, scale(view, 1f, 340, new OvershootInterpolator(2.2f)));
        view.setStateListAnimator(states);
    }
    private static ObjectAnimator scale(View view, float to, long time, android.animation.TimeInterpolator curve) {
        ObjectAnimator move = ObjectAnimator.ofPropertyValuesHolder(view, PropertyValuesHolder.ofFloat(View.SCALE_X, to), PropertyValuesHolder.ofFloat(View.SCALE_Y, to));
        move.setDuration(time);
        move.setInterpolator(curve);
        return move;
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Drawable icon;
    private final int rest, solid, glyph, onSolid, shape, size;
    private final boolean quiet;
    private float fill;
    private boolean filled, resting;
    private int alpha = 255;
    private ValueAnimator change;

    private IconShape(Context context, UiTheme theme, Drawable icon, int tone, float sizeDp) {
        this(context, icon, new int[]{container(theme, tone), solid(theme, tone), glyph(theme, tone), onSolid(theme, tone)}, SHAPE[tone], sizeDp);
    }
    private IconShape(Context context, Drawable icon, int[] colors, int shape, float sizeDp) {
        this.icon = icon == null ? null : icon.getConstantState() == null ? icon.mutate()
                : icon.getConstantState().newDrawable(context.getResources(), context.getTheme()).mutate();
        if (this.icon != null) this.icon.clearColorFilter();
        quiet = icon == null;
        rest = colors[0]; solid = colors[1]; glyph = colors[2]; onSolid = colors[3];
        this.shape = shape;
        size = Math.round(sizeDp * context.getResources().getDisplayMetrics().density);
    }

    @Override public int getIntrinsicWidth() { return quiet ? -1 : size; }
    @Override public int getIntrinsicHeight() { return quiet ? -1 : size; }
    @Override public boolean isStateful() { return true; }
    @Override protected boolean onStateChange(int[] state) {
        boolean on = false;
        for (int one : state) on |= one == android.R.attr.state_pressed || (!quiet || resting) && (one == android.R.attr.state_selected || one == android.R.attr.state_activated);
        if (on == filled) return false;
        filled = on;
        if (change != null) change.cancel();
        if (!isVisible() || getCallback() == null || !ValueAnimator.areAnimatorsEnabled()) { fill = on ? 1 : 0; invalidateSelf(); return true; }
        change = ValueAnimator.ofFloat(fill, on ? 1 : 0);
        change.setDuration(on ? 170 : 380);
        change.setInterpolator(on ? new DecelerateInterpolator(1.6f) : new DecelerateInterpolator(2.2f));
        change.addUpdateListener(step -> { fill = (float) step.getAnimatedValue(); invalidateSelf(); });
        change.start();
        return true;
    }
    @Override public void jumpToCurrentState() {
        if (change != null) change.cancel();
        fill = filled ? 1 : 0;
        invalidateSelf();
    }

    @Override public void draw(Canvas canvas) {
        Rect box = getBounds();
        float radius = Math.min(quiet ? size : Integer.MAX_VALUE, Math.min(box.width(), box.height())) / 2f, x = box.exactCenterX(), y = box.exactCenterY();
        if (radius <= 0 || quiet && !resting && fill == 0) return;
        paint.setColor(quiet && !resting ? solid : blend(solid, rest, fill));
        paint.setAlpha(Math.round(alpha * (quiet && !resting ? fill : 1)));
        float grown = quiet && !resting ? radius * (.6f + .4f * fill) : radius * (1 - .03f * (1 - fill));
        canvas.drawPath(path(path, shape, shape == COOKIE ? CLOVER : COOKIE, fill, x, y, grown, 40 * fill), paint);
        if (icon == null) return;
        int half = Math.round(radius * .56f);
        icon.setBounds(Math.round(x) - half, Math.round(y) - half, Math.round(x) + half, Math.round(y) + half);
        icon.setTint(blend(onSolid, glyph, fill));
        icon.setAlpha(alpha);
        icon.draw(canvas);
    }
    @Override public void setAlpha(int value) { alpha = value; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { /* The colours carry the meaning. */ }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
