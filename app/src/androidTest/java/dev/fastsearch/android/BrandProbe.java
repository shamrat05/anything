package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;

public final class BrandProbe extends Instrumentation {
    private int assertions;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Throwable[] failure = new Throwable[1];
        View[] rule = new View[1];
        Context context = getTargetContext();
        runOnMainSync(() -> {
            SharedPreferences prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE);
            boolean hadTheme = prefs.contains("theme");
            int before = prefs.getInt("theme", UiTheme.DEFAULT_MODE);
            try {
                for (int theme : new int[]{1, 2}) {
                    prefs.edit().putInt("theme", theme).apply();
                    check(UiTheme.fileTint(context, 2) == null, "folder artwork keeps its authored neutral tones");
                    check(neutral(UiTheme.fileTint(context, 0).getDefaultColor()), "universal filter is graphite or white");
                    checkFileMarks(context);
                    UiTheme palette=UiTheme.resolve(context);
                    checkGroupedRows(context,palette);
                    android.graphics.drawable.GradientDrawable search=palette.searchFieldBackground(24f,2);
                    for(boolean focused:new boolean[]{false,true,false}){
                        search.setState(focused?new int[]{android.R.attr.state_enabled,android.R.attr.state_focused}
                                :new int[]{android.R.attr.state_enabled});
                        Bitmap field=paint(search,160,48);
                        try{
                            int fill=field.getPixel(80,24),edge=field.getPixel(80,1);
                            check(fill==(theme==2?Color.BLACK:Color.WHITE),"search fill matches theme in both focus states");
                            check(edge==(theme==2&&focused?palette.accent:palette.searchOutline())
                                            &&field.getPixel(1,24)==edge&&field.getPixel(158,24)==edge&&field.getPixel(80,46)==edge,
                                    "search outline is solid and uniform top, bottom, left and right");
                            check(contrast(edge,fill)>=3.0 && contrast(edge,palette.chrome)>=3.0,
                                    "search outline contrasts with fill and surrounding chrome");
                        }finally{field.recycle();}
                    }
                    Bitmap icon = paint(context.getDrawable(UiTheme.fileIcon(context, 2)), 24, 24);
                    check(Color.alpha(icon.getPixel(0,0))==0&&Color.alpha(icon.getPixel(7,5))>200
                            &&Color.alpha(icon.getPixel(19,4))==0,"folder outline has a visible tab");
                    check(Color.alpha(icon.getPixel(11,15))==0&&Color.alpha(icon.getPixel(11,10))>200,
                            "folder center remains clear and its opening line is visible");
                    int border=icon.getPixel(3,14);
                    check(Color.alpha(border)>200&&neutral(border)&&contrast(border,palette.surface)>=3,
                            "folder outline is neutral and visible on the current theme");
                    check(neutral(UiTheme.fileTint(context,1).getDefaultColor()),
                            "generic file outline matches the neutral navigation icons");
                    boolean hadActionColor=prefs.contains(UiTheme.ACTION_COLOR_PREFERENCE);
                    int previousColor=prefs.getInt(UiTheme.ACTION_COLOR_PREFERENCE,0);
                    try{
                        for(int option=0;option<=4;option++){
                            prefs.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,option).apply();
                            UiTheme colors=UiTheme.resolve(context);
                            check(contrast(colors.keyActionFill(),colors.keyActionInk())>=4.5
                                    &&contrast(colors.featuredActionFill(),colors.featuredActionInk())>=4.5,
                                    "each action palette has readable control text");
                            check(colors.surface==palette.surface,"changing action color leaves the page neutral");
                            if(option==0)check(colors.keyActionFill()==colors.accent,
                                    "default tools and review buttons do not use a hardcoded blue");
                            if(option>0){
                                android.view.ContextThemeWrapper toolContext=new android.view.ContextThemeWrapper(context,
                                        colors.dark?R.style.DarkAppTheme:R.style.AppTheme);
                                colors.applyAccent(toolContext);
                                android.util.TypedValue nativeAccent=new android.util.TypedValue();
                                check(toolContext.getTheme().resolveAttribute(android.R.attr.colorControlActivated,nativeAccent,true)
                                        &&nativeAccent.data==colors.glyphInk(),"native tool controls pick up the chosen accent");
                                ToolSurface tool=new ToolSurface(toolContext,colors);
                                android.widget.ImageButton normal=tool.iconButton(R.drawable.ic_options,"Options",()->{});
                                check(normal.getImageTintList().getDefaultColor()==colors.glyphInk(),
                                        "inside-tool action icon follows the chosen accent");
                                Bitmap action=paint(tool.action("Apply",true,()->{}).getBackground(),160,48);
                                check(action.getPixel(80,24)==colors.keyActionFill()
                                        &&colors.primaryFill()==colors.keyActionFill(),"tool primary actions use the accent fill");
                                action.recycle();
                                try(ThumbnailLoader loader=new ThumbnailLoader(context)){
                                    android.widget.ImageView rowIcon=new android.widget.ImageView(context);
                                    rowIcon.setImageTintList(android.content.res.ColorStateList.valueOf(Color.RED));
                                    int edge=DesignSystem.dp(context,48);
                                    for(boolean directory:new boolean[]{true,false}){
                                        String path=directory?"/Download/QA folder":"/Download/QA.zip";
                                        loader.bind(rowIcon,new dev.fastsearch.core.FileEntry(path,directory,0,0),edge,false);
                                        Bitmap bound=paint(rowIcon.getDrawable(),edge,edge);
                                        check(hasColor(bound,colors.glyphInk()),
                                                directory?"real folder placeholder keeps its accent":"real ZIP placeholder keeps its accent");
                                        bound.recycle();
                                    }
                                }
                                Bitmap folderMark=paintBound(context,UiTheme.fileGlyph(context,2));
                                Bitmap fileMark=paintBound(context,UiTheme.fileGlyph(context,1));
                                Bitmap pdfMark=paintBound(context,UiTheme.fileGlyph(context,4,"pdf"));
                                try{
                                    int accent=UiTheme.iconAccent(option,colors.dark);
                                    int silhouettes=0;
                                    boolean pdfTinted=false;
                                    int differentPdf=0;
                                    boolean folderTinted=false,fileTinted=false;
                                    for(int y=0;y<24;y++)for(int x=0;x<24;x++){
                                        int f=folderMark.getPixel(x,y),g=fileMark.getPixel(x,y),p=pdfMark.getPixel(x,y);
                                        if((Color.alpha(f)>127)!=(Color.alpha(g)>127))silhouettes++;
                                        pdfTinted|=p==accent;
                                        if((Color.alpha(p)>127)!=(Color.alpha(g)>127))differentPdf++;
                                        folderTinted|=f==accent;
                                        fileTinted|=g==accent;
                                    }
                                    check(folderTinted&&fileTinted&&contrast(accent,colors.surface)>=3,
                                            "chosen accent reaches both file and folder outlines");
                                    check(silhouettes>50&&pdfTinted&&differentPdf>10,
                                            "file and folder silhouettes and PDF details remain distinguishable");
                                }finally{
                                    folderMark.recycle();fileMark.recycle();pdfMark.recycle();
                                }
                            }
                        }
                    }finally{
                        if(hadActionColor)prefs.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,previousColor).apply();
                        else prefs.edit().remove(UiTheme.ACTION_COLOR_PREFERENCE).apply();
                    }
                    try (java.io.FileOutputStream png = new java.io.FileOutputStream(
                            new java.io.File(context.getCacheDir(), "brand-folder-" + theme + ".png"))) {
                        check(icon.compress(Bitmap.CompressFormat.PNG, 100, png), "24dp folder render captured");
                    }
                    icon.recycle();
                }
                checkLauncher(context);
                rule[0] = BrandAccent.rule(context);
                check(rule[0].getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                        "decorative rule not exposed to TalkBack");
                Bitmap strip = paint(rule[0].getBackground(), 56, 2);
                check(Color.green(strip.getPixel(3, 1)) < Color.green(strip.getPixel(53, 1)),
                        "rule transitions left to right");
                strip.recycle();
                BrandAccent.reveal(rule[0]);
                if (!ValueAnimator.areAnimatorsEnabled())
                    check(settled(rule[0]), "reduced motion settles immediately");
            } catch (Throwable t) {
                failure[0] = t;
            } finally {
                if (hadTheme) prefs.edit().putInt("theme", before).apply();
                else prefs.edit().remove("theme").apply();
            }
        });
        if (failure[0] == null) {
            SystemClock.sleep(450);
            runOnMainSync(() -> {
                try { check(settled(rule[0]), "brief animation settles at full size and opacity"); }
                catch (Throwable t) { failure[0] = t; }
            });
        }
        boolean passed = failure[0] == null;
        result.putBoolean("passed", passed);
        result.putString("stream", passed ? "PASS " + assertions + " brand assertions\n"
                : android.util.Log.getStackTraceString(failure[0]));
        finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void checkGroupedRows(Context context,UiTheme palette){
        View row=new View(context);
        float[] first=GroupedSurface.radii(GroupedSurface.GROUP_EDGE_RADIUS_DP,0,GroupedSurface.START);
        float[] middle=GroupedSurface.radii(GroupedSurface.GROUP_EDGE_RADIUS_DP,0,GroupedSurface.SOFT);
        float[] last=GroupedSurface.radii(GroupedSurface.GROUP_EDGE_RADIUS_DP,0,GroupedSurface.END);
        check(first[0]==10&&first[6]==0&&middle[0]==0&&middle[6]==0&&last[0]==0&&last[6]==10,
                "connected rows round only the outer top and bottom");
        row.setPadding(7,2,9,3);
        GroupedSurface.bind(row,palette,GroupedSurface.START,false);
        Drawable reused=row.getBackground();
        Bitmap normal=paint(reused,160,48);
        check(normal.getPixel(80,24)==GroupedSurface.fill(palette,false)
                &&Color.alpha(normal.getPixel(0,0))==0,"connected row renders theme fill and corner");
        normal.recycle();
        GroupedSurface.bind(row,palette,GroupedSurface.SINGLE,true);
        check(row.getBackground()==reused&&row.getPaddingLeft()==7&&row.getPaddingRight()==9,
                "recycled connected rows retain their drawable and touch padding");
        Bitmap selected=paint(reused,160,48);
        check(selected.getPixel(80,24)==palette.selected,"a rebound selection remains visibly distinct");
        selected.recycle();
        GroupedSurface.fileRow(row,palette,GroupedSurface.SOFT,false);
        Bitmap inner=paint(reused,160,48);
        check(Color.alpha(inner.getPixel(0,0))==255&&Color.alpha(inner.getPixel(159,47))==255,
                "middle rows are square without clipped corners");
        inner.recycle();
        GroupedSurface.fileRow(row,palette,GroupedSurface.START,false);
        Bitmap start=paint(reused,160,48);
        check(Color.alpha(start.getPixel(0,0))==0&&Color.alpha(start.getPixel(0,47))==255,
                "first row rounds only the top");
        start.recycle();
        GroupedSurface.fileRow(row,palette,GroupedSurface.END,true);
        Bitmap end=paint(reused,160,48);
        check(Color.alpha(end.getPixel(0,0))==255&&Color.alpha(end.getPixel(0,47))==0
                        &&end.getPixel(80,24)==palette.selected,
                "last selected row rounds only the bottom");
        end.recycle();
        FileActionCard card = new FileActionCard(context,palette,ignored->{},()->{});
        android.view.Menu menu = new android.widget.PopupMenu(context,new View(context)).getMenu();
        menu.add("Open");menu.add("Copy");menu.add("Delete");
        String fixture="/storage/emulated/0/Download/QA/archive.zip";
        card.bind(new dev.fastsearch.core.FileEntry(fixture,false,86016,0),menu,false);
        android.widget.LinearLayout actionRows=(android.widget.LinearLayout)card.getChildAt(1);
        android.widget.LinearLayout firstRow=(android.widget.LinearLayout)actionRows.getChildAt(0);
        android.widget.LinearLayout shortRow=(android.widget.LinearLayout)actionRows.getChildAt(1);
        check(shortRow.getChildAt(1).getVisibility()==View.GONE,"unoccupied slot gives back its width");
        boolean rtl=card.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
        Bitmap two=paint(firstRow.getChildAt(1).getBackground(),160,48);
        check(Color.alpha(two.getPixel(rtl?0:159,0))==0&&Color.alpha(two.getPixel(rtl?159:0,0))==255,
                "each paired row rounds the outer corner of its last action");
        two.recycle();
        Bitmap one=paint(shortRow.getChildAt(0).getBackground(),160,48);
        check(Color.alpha(one.getPixel(0,0))==0&&Color.alpha(one.getPixel(159,0))==0,
                "a one-action row rounds both ends");
        one.recycle();
        menu.getItem(1).setVisible(false);
        card.bind(new dev.fastsearch.core.FileEntry(fixture,false,86016,0),menu,false);
        check(shortRow.getVisibility()==View.GONE&&firstRow.getChildAt(1).getVisibility()==View.VISIBLE,
                "rebinding a different action count removes stale rows");
        float[] mirrored=GroupedSurface.horizontalRadii(10,GroupedSurface.END,true);
        check(mirrored[0]==10&&mirrored[2]==0,"right-to-left reverses the action end");
    }

    private static boolean hasColor(Bitmap bitmap,int color){
        for(int y=0;y<bitmap.getHeight();y++)for(int x=0;x<bitmap.getWidth();x++)
            if(bitmap.getPixel(x,y)==color)return true;
        return false;
    }

    private static Bitmap paintBound(Context context,Drawable source){
        android.widget.ImageView recycled=new android.widget.ImageView(context);
        recycled.setImageDrawable(context.getDrawable(R.drawable.ic_all));
        recycled.setImageTintList(android.content.res.ColorStateList.valueOf(Color.RED));
        recycled.setImageTintList(null);
        recycled.setImageDrawable(source);
        return paint(recycled.getDrawable(),24,24);
    }

    private static boolean neutral(int color){return Color.red(color)==Color.green(color)&&Color.red(color)==Color.blue(color);}
    private static double contrast(int a,int b){
        double x=luminance(a),y=luminance(b);
        return (Math.max(x,y)+0.05)/(Math.min(x,y)+0.05);
    }
    private static double luminance(int color){
        return 0.2126*linear(Color.red(color))+0.7152*linear(Color.green(color))+0.0722*linear(Color.blue(color));
    }
    private static double linear(int channel){
        double value=channel/255.0;
        return value<=0.04045?value/12.92:Math.pow((value+0.055)/1.055,2.4);
    }

    private void checkFileMarks(Context context) {
        String[] names = {"README", "backup.ZIP", "setup.exe", "install.sh", "Camera.APK", "Camera.apks",
                "image.webp", "video.mkv", "music.opus", "report.PDF", "letter.docx", "letter.DOC", "readme.txt", "notes.md", "cash.xlsx", "pitch.pptx", "reader.epub", "site.html", "App.kt", "data.odd"};
        int[] expected = {R.drawable.ic_type_file, R.drawable.ic_type_archive, R.drawable.ic_type_executable,
                R.drawable.ic_type_executable, R.drawable.ic_type_apk, R.drawable.ic_type_apk,
                R.drawable.ic_type_photo, R.drawable.ic_type_video, R.drawable.ic_type_audio,
                R.drawable.ic_type_pdf, R.drawable.ic_type_word, R.drawable.ic_type_word,
                R.drawable.ic_type_text, R.drawable.ic_type_document, R.drawable.ic_type_sheet, R.drawable.ic_type_slides,
                R.drawable.ic_type_book, R.drawable.ic_type_web, R.drawable.ic_type_code, R.drawable.ic_type_file};
        for (int i = 0; i < names.length; i++) {
            dev.fastsearch.core.FileEntry entry = new dev.fastsearch.core.FileEntry("/Download/" + names[i], false, 100, 0);
            check(UiTheme.fileIcon(context, entry) == expected[i], names[i] + " resolves to its file mark");
        }
        check(UiTheme.fileIcon(context, 9) == R.drawable.ic_type_app
                && UiTheme.fileIcon(context, 10) == R.drawable.ic_type_contact, "distinct installed-app and contact marks");
        for (int type = 1; type < FileTypes.LABELS.length; type++) {
            if(type>1)check(UiTheme.fileTint(context, type) == null, "type " + type + " preserves original color planes");
            Bitmap mark = paint(context.getDrawable(UiTheme.fileIcon(context, type)), 24, 24);
            java.util.HashSet<Integer> colors = new java.util.HashSet<>();
            for (int y = 0; y < 24; y++) for (int x = 0; x < 24; x++) {
                int pixel = mark.getPixel(x, y);
                if (Color.alpha(pixel) == 255) colors.add(pixel);
            }
            check(Color.alpha(mark.getPixel(0, 0)) == 0 && !colors.isEmpty(),
                    "type " + type + " renders on a transparent background");
            mark.recycle();
        }
    }

    private void checkLauncher(Context context) throws Exception {
        LauncherApps launcher = context.getSystemService(LauncherApps.class);
        check(launcher != null, "Android launcher service available");
        java.util.List<LauncherActivityInfo> entries = launcher.getActivityList(
                context.getPackageName(), android.os.Process.myUserHandle());
        LauncherActivityInfo entry = null;
        for (LauncherActivityInfo candidate : entries) {
            if ("dev.fastsearch.android.DefaultLauncher".equals(candidate.getComponentName().getClassName())) {
                entry = candidate;
                break;
            }
        }
        check(entry != null, "installed Anything preview is registered with Android launcher");
        Drawable installed = entry.getIcon(context.getResources().getDisplayMetrics().densityDpi);
        check(installed instanceof AdaptiveIconDrawable, "installed launcher icon uses the native mask");
        AdaptiveIconDrawable adaptive = (AdaptiveIconDrawable) installed;
        check(!adaptive.getIconMask().isEmpty(), "Android provides the device-specific launcher shape");
        if (Build.VERSION.SDK_INT >= 33)
            check(adaptive.getMonochrome() != null, "themed launcher keeps the monochrome search mark");
        checkLauncherRender(context, "adaptive", adaptive, true);
        checkLauncherRender(context, "legacy", context.getDrawable(R.drawable.ic_launcher_legacy), false);
    }

    private void checkLauncherRender(Context context, String type, Drawable drawable, boolean masked)
            throws java.io.IOException {
        Bitmap bitmap = paint(drawable, 108, 108);
        try {
            int left = bitmap.getPixel(9, 54), center = bitmap.getPixel(55, 70), right = bitmap.getPixel(98, 54);
            check(Color.alpha(left) == 255 && Color.alpha(right) == 255,
                    type + " launcher has no edge gaps");
            check(Color.green(left) < Color.green(center) && Color.green(center) < Color.green(right),
                    type + " launcher keeps the subtle indigo-to-cyan transition");
            check(masked || Color.alpha(bitmap.getPixel(0, 0)) == 255, "legacy launcher covers the square fallback");
            int white = 0;
            for (int y = 20; y < 89; y++) for (int x = 20; x < 89; x++) {
                int pixel = bitmap.getPixel(x, y);
                if (Color.red(pixel) > 235 && Color.green(pixel) > 235 && Color.blue(pixel) > 235) white++;
            }
            check(white > 160, type + " launcher keeps the recognizable white search mark");
            try (java.io.FileOutputStream png = new java.io.FileOutputStream(
                    new java.io.File(context.getCacheDir(), "brand-launcher-" + type + ".png"))) {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png), type + " launcher render captured");
            }
        } finally { bitmap.recycle(); }
    }

    private static Bitmap paint(Drawable drawable, int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        drawable.setBounds(0, 0, width, height);
        drawable.draw(new Canvas(bitmap));
        return bitmap;
    }

    private static boolean settled(View rule) {
        return rule.getAlpha() == 1f && rule.getScaleX() == 1f;
    }

    private void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        assertions++;
    }
}
