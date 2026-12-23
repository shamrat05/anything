package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.os.Build;
import android.view.View;
import android.view.ContextThemeWrapper;
import android.widget.PopupMenu;

final class UiTheme {
    static final int DEFAULT_MODE=2;
    static final String ACTION_COLOR_PREFERENCE="actionColor";
    private final int actionColor;
    private final double decorativeA,decorativeB;
    final boolean dark;
    final int ink, muted, surface, chrome, line, accent, selected, warning, skeleton, highlight;
    static final int AMOLED_BLACK=0xFF000000;
    // Default controls use graphite neutrals; imported themes keep their validated accents.
    static final int LIGHT_SURFACE=0xFFFAFAFA, LIGHT_CHROME=0xFFEDEDED;
    private final ExpressivePalette style;
    private final boolean styleAccent;
    /** Raised surfaces. They equal the chrome and neutral fills in the classic style. */
    final int sheet, card, container;
    final boolean expressive;
    private UiTheme(boolean dark,boolean ambient,int tone,AppThemePackage imported,int actionColor,ExpressivePalette style){
        this.style=style;expressive=style!=null;
        this.actionColor=actionColor(actionColor);this.dark=dark;
        styleAccent=expressive&&this.actionColor==0&&imported==null;
        ink=expressive?style.ink:dark?0xFFF1F1F1:0xFF181818;muted=expressive?style.muted:dark?0xFFB6B6B6:0xFF515151;
        // Dark canvas and chrome are OLED-off black; wallpaper tint remains a Light-theme option.
        surface=expressive?style.surface:dark?AMOLED_BLACK:ambient?AmbientPalette.surface(false,tone):LIGHT_SURFACE;
        chrome=expressive?style.surface:dark?AMOLED_BLACK:ambient?AmbientPalette.chrome(false,tone):LIGHT_CHROME;
        line=expressive?style.line:dark?0xFF383838:0xFFB4B4B4;
        sheet=expressive?style.sheet:chrome;card=expressive?style.card:chrome;
        container=expressive?style.container:dark?0xFF232323:0xFFF2F2F2;
        accent=this.actionColor!=0?iconAccent(this.actionColor,dark):styleAccent?style.accent:imported==null?(dark?0xFFE5E5E5:0xFF343434):(dark?imported.darkAccent:imported.lightAccent);
        selected=expressive?androidx.core.graphics.ColorUtils.blendARGB(style.container,accent,dark?.10f:.12f):this.actionColor==0&&imported==null?(dark?0xFF232323:0xFFE5E5E5):androidx.core.graphics.ColorUtils.blendARGB(surface,accent,0.16f);
        warning=dark?0xFF302820:0xFFF1EEEA;
        skeleton=expressive?style.card:dark?0xFF272727:0xFFE5E5E5;highlight=expressive?style.container:dark?0xFF363636:0xFFE9E9E9;
        if(!styleAccent&&this.actionColor==0||this.actionColor==4){decorativeA=0;decorativeB=0;}
        else{
            double[] lab=new double[3];
            androidx.core.graphics.ColorUtils.colorToLAB(keyActionFill(),lab);
            double chroma=Math.max(.001,Math.hypot(lab[1],lab[2]));
            decorativeA=lab[1]/chroma;decorativeB=lab[2]/chroma;
        }
    }

    /** Recolors authored appearance gradients, never the colors sampled from actual content. */
    int[] decorativeGradient(int... stops){
        if(keepsAuthoredTones())return stops;
        int[] themed=stops.clone();
        for(int i=0;i<themed.length;i++)themed[i]=decorativeColor(themed[i]);
        return themed;
    }

    private boolean keepsAuthoredTones(){return actionColor==0&&!styleAccent;}

    int decorativeColor(int stop){return decorativeColor(stop,0);}

    /** An existing shimmer's neutral glint may borrow a restrained accent at the same brightness. */
    int decorativeHighlight(int stop){return decorativeColor(stop,14);}

    private int decorativeColor(int stop,double minimumChroma){
        if(keepsAuthoredTones())return stop;
        double[] lab=new double[3];
        androidx.core.graphics.ColorUtils.colorToLAB(stop,lab);
        double lightness=lab[0],chroma=Math.hypot(lab[1],lab[2]);
        if(actionColor==4){
            if(chroma<.18)return stop;
            chroma=0;
        }else{
            chroma=Math.max(chroma,minimumChroma);
            if(chroma<.18)return stop;
        }
        // Lower chroma only when necessary to keep high/low stops inside sRGB. Clipping
        // channels would otherwise darken or brighten the existing contrast hierarchy.
        double[] xyz=new double[3];
        if(!decorativeInGamut(lightness,chroma,xyz)){
            double low=0,high=chroma;
            for(int i=0;i<10;i++){
                double test=(low+high)*.5;
                if(decorativeInGamut(lightness,test,xyz))low=test;else high=test;
            }
            chroma=low;
        }
        int rgb=androidx.core.graphics.ColorUtils.LABToColor(
                lightness,chroma*decorativeA,chroma*decorativeB);
        return (stop&0xff000000)|(rgb&0x00ffffff);
    }

    private boolean decorativeInGamut(double lightness,double chroma,double[] xyz){
        androidx.core.graphics.ColorUtils.LABToXYZ(lightness,chroma*decorativeA,chroma*decorativeB,xyz);
        double r=3.2406*xyz[0]-1.5372*xyz[1]-.4986*xyz[2];
        double g=-.9689*xyz[0]+1.8758*xyz[1]+.0415*xyz[2];
        double b=.0557*xyz[0]-.2040*xyz[1]+1.0570*xyz[2];
        return r>=-.01&&r<=100.01&&g>=-.01&&g<=100.01&&b>=-.01&&b<=100.01;
    }
    // Search needs a distinct boundary against OLED black without brightening the rest of the chrome.
    int searchOutline(){return dark?0xFF666666:0xFF818181;}
    android.graphics.drawable.GradientDrawable searchFieldBackground(float radius,int strokeWidth){
        if(expressive){
            // A filled pill carries the boundary; only keyboard focus needs an outline.
            android.graphics.drawable.GradientDrawable field=AppSheet.shape(card,Math.max(radius,strokeWidth*24f));
            field.setStroke(strokeWidth,new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_enabled,android.R.attr.state_focused},new int[0]},
                    new int[]{accent,android.graphics.Color.TRANSPARENT}));
            return field;
        }
        android.graphics.drawable.GradientDrawable drawable=AppSheet.shape(dark?surface:android.graphics.Color.WHITE,radius);
        if(dark){
            // A single stateful stroke keeps all sides one color. Never tint the black fill.
            drawable.setStroke(strokeWidth,new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_enabled,android.R.attr.state_focused},new int[0]},
                    new int[]{accent,searchOutline()}));
        }else drawable.setStroke(strokeWidth,searchOutline());
        return drawable;
    }
    int selectionLine(){return dark&&accent==0xFFE5E5E5?0xFFA1A1A1:accent;}
    static int actionColor(int value){return value>=0&&value<=4?value:0;}
    private int actionFill(boolean featured){
        switch(actionColor){
            case 1:return 0xFFF5C400;
            case 2:return dark?0xFF8DB5FF:0xFF1857C1;
            case 3:return dark?0xFF9FD4AE:0xFF2C6B47;
            case 4:return dark?0xFFE5E5E5:0xFF343434;
            default:
                if(expressive||accent!=(dark?0xFFE5E5E5:0xFF343434))return accent;
                return featured?0xFFF5C400:accent;
        }
    }
    private static int contrastingInk(int fill){
        return androidx.core.graphics.ColorUtils.calculateLuminance(fill)>.179
                ?android.graphics.Color.BLACK:android.graphics.Color.WHITE;
    }
    int featuredActionFill(){return actionFill(true);}
    int featuredActionInk(){return styleAccent?style.onAccent:contrastingInk(featuredActionFill());}
    int keyActionFill(){return actionFill(false);}
    /** A chosen icon colour goes for every icon; otherwise each keeps its own. */
    int iconTone(int own){return actionColor!=0?iconAccent(actionColor,dark):own;}
    boolean sameActionPalette(UiTheme other){
        return other!=null&&dark==other.dark&&expressive==other.expressive&&surface==other.surface&&glyphInk()==other.glyphInk()
                &&keyActionFill()==other.keyActionFill()&&accent==other.accent;
    }
    int keyActionInk(){return styleAccent?style.onAccent:contrastingInk(keyActionFill());}
    int primaryFill(){return actionColor!=0||expressive?keyActionFill():dark?accent:ink;}
    int primaryInk(){return actionColor!=0||expressive?keyActionInk():dark?surface:android.graphics.Color.WHITE;}
    android.graphics.drawable.GradientDrawable primaryAction(float radius) {
        return AppSheet.shape(primaryFill(),radius);
    }
    private static boolean dark(Context context,int setting){
        return setting==2||(setting==0&&(context.getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES);
    }
    private static boolean dark(Context context){
        return dark(context,context.getSharedPreferences("ui",0).getInt("theme",DEFAULT_MODE));
    }
    static UiTheme resolve(Context context){
        android.content.SharedPreferences prefs=context.getSharedPreferences("ui",0);
        boolean ambient=prefs.getBoolean(AmbientPalette.PREFERENCE,true);
        boolean night=dark(context,prefs.getInt("theme",DEFAULT_MODE));
        return new UiTheme(night,ambient,
                ambient?AmbientPalette.systemTone(context):AmbientPalette.COOL_BLUE,AppThemePackage.selected(prefs),
                prefs.getInt(ACTION_COLOR_PREFERENCE,0),
                ExpressivePalette.resolve(context,ExpressivePalette.style(prefs),night));
    }
    void applyAccent(Context context){
        int overlay;
        switch(actionColor){
            case 1:overlay=dark?R.style.AccentGoldDark:R.style.AccentGoldLight;break;
            case 2:overlay=dark?R.style.AccentBlueDark:R.style.AccentBlueLight;break;
            case 3:overlay=dark?R.style.AccentSageDark:R.style.AccentSageLight;break;
            case 4:overlay=dark?R.style.AccentGraphiteDark:R.style.AccentGraphiteLight;break;
            default:overlay=dark?R.style.AccentGraphiteDark:R.style.AccentGraphiteLight;break;
        }
        context.getTheme().applyStyle(overlay,true);
        if(!expressive)return;
        boolean wallpaper=ExpressivePalette.style(context.getSharedPreferences("ui",0))==ExpressivePalette.WALLPAPER;
        // Platform dialogs and fields take their colors from XML, so they need the matching overlay.
        context.getTheme().applyStyle(wallpaper?(dark?R.style.ExpressiveWallpaperDark:R.style.ExpressiveWallpaperLight)
                :dark?R.style.ExpressiveDark:R.style.ExpressiveLight,true);
        if(!styleAccent)context.getTheme().applyStyle(overlay,true);
    }
    static UiTheme apply(Activity activity){
        UiTheme theme=resolve(activity);
        activity.setTheme(theme.dark?R.style.DarkAppTheme:R.style.AppTheme);
        theme.applyAccent(activity);
        return theme;
    }
    PopupMenu popup(Context context,View anchor){return new PopupMenu(new ContextThemeWrapper(context,dark?R.style.DarkPopupTheme:R.style.LightPopupTheme),anchor);}
    /** Watched from a sofa and moved through with a remote. */
    static boolean television(Context context){return context.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
            &&context.getResources().getConfiguration().screenWidthDp>context.getResources().getConfiguration().screenHeightDp;}
    void bars(Activity activity){FocusRing.install(activity.getWindow(),this);
        if(television(activity)&&!(activity instanceof BrowserPlaybackActivity)){
            // Many televisions cut off the outer edge of the picture.
            float density=activity.getResources().getDisplayMetrics().density;int side=Math.round(28*density),top=Math.round(16*density);
            View content=activity.findViewById(android.R.id.content);
            if(content!=null)content.setPadding(side,top,side,top);
            // A remote moves to a field and presses it to type; opening a screen never brings up the keyboard.
            activity.getWindow().setSoftInputMode(activity.getWindow().getAttributes().softInputMode&~android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE|android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }activity.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(surface));activity.getWindow().setStatusBarColor(chrome);activity.getWindow().setNavigationBarColor(surface);
        int flags=activity.getWindow().getDecorView().getSystemUiVisibility();
        flags=dark?flags&~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR:flags|View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if(Build.VERSION.SDK_INT>=27)flags=dark?flags&~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR:flags|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        activity.getWindow().getDecorView().setSystemUiVisibility(flags);}
    static int fileIcon(Context context,int type){return fileIcon(context,type,"");}
    int glyphInk(){return actionColor!=0?iconAccent(actionColor,dark):expressive?style.glyph:ink;}
    static int iconAccent(int color,boolean dark){
        switch(actionColor(color)){
            case 1:return dark?0xFFE8B840:0xFF805500;
            case 2:return dark?0xFF9BBEFF:0xFF24569C;
            case 3:return dark?0xFFA1CFAD:0xFF366D48;
            default:return dark?0xFFF1F1F1:0xFF292929;
        }
    }
    static android.graphics.drawable.Drawable fileGlyph(Context context,int type){
        return fileGlyph(context,type,"");
    }
    static android.graphics.drawable.Drawable fileGlyph(Context context,dev.fastsearch.core.FileEntry entry){
        int type=FileTypes.category(entry);
        return fileGlyph(context,type,(type==1||type==4||type==5)?FileSubtypes.extension(entry):"");
    }
    static android.graphics.drawable.Drawable fileGlyph(Context context,int type,String extension){
        return styleFileGlyph(context,context.getDrawable(fileIcon(context,type,extension)),type);
    }
    static android.graphics.drawable.Drawable styleFileGlyph(Context context,
            android.graphics.drawable.Drawable artwork,int type){
        if(artwork==null)return null;
        artwork=artwork.mutate();
        ColorStateList tint=displayGlyphTint(context,type);
        if(tint!=null)artwork.setColorFilter(new android.graphics.PorterDuffColorFilter(
                tint.getDefaultColor(),android.graphics.PorterDuff.Mode.SRC_IN));
        return artwork;
    }
    static int fileIcon(Context context,int type,String extension){
        return type!=2?FileTypes.icon(type,extension)
                :ExpressivePalette.style(context.getSharedPreferences("ui",0))!=ExpressivePalette.CLASSIC?R.drawable.ic_folder:dark(context)?R.drawable.ic_folder_brand_dark:R.drawable.ic_folder_brand;
    }
    static int fileIcon(Context context,dev.fastsearch.core.FileEntry entry){
        int type=FileTypes.category(entry);
        return fileIcon(context,type,(type==1||type==4||type==5)?FileSubtypes.extension(entry):"");
    }
    static ColorStateList displayGlyphTint(Context context,int type){
        android.content.SharedPreferences prefs=context.getSharedPreferences("ui",0);
        int color=actionColor(prefs.getInt(ACTION_COLOR_PREFERENCE,0));
        int style=ExpressivePalette.style(prefs);
        if(color==0&&style!=ExpressivePalette.CLASSIC)
            // Folders carry the accent. Files keep their own colors, which is how a long list is scanned.
            return type==2?ColorStateList.valueOf(ExpressivePalette.resolve(context,style,dark(context)).accent):fileTint(context,type);
        return color==0?fileTint(context,type):ColorStateList.valueOf(iconAccent(color,dark(context)));
    }
    static android.content.res.ColorStateList fileTint(Context context,int type){
        // File vectors have authored colors. Only the universal filter glyph is tinted.
        return type==0||type==1?ColorStateList.valueOf(dark(context)?0xFFF1F1F1:0xFF292929):null;
    }
    static int fileColor(Context context,int type){int color=FileTypes.COLORS[type];if(!dark(context))return color;
        int red=(color>>16)&255,green=(color>>8)&255,blue=color&255;return 0xFF000000|((red+(255-red)/3)<<16)|((green+(255-green)/3)<<8)|(blue+(255-blue)/3);}
}
