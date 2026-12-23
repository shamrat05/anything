package dev.fastsearch.android;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;

/** One bounded native menu window. Back pops a level before dismissing the root. */
final class MenuDialog extends Dialog {
    private final UiTheme theme;
    private final View anchor;
    private final Consumer<String> action;
    private java.util.function.BiPredicate<Menu,MenuItem> liveAction;
    private final ArrayList<Menu> levels=new ArrayList<>();
    private final ArrayList<String> titles=new ArrayList<>();
    private final ArrayList<int[]> parentPositions=new ArrayList<>();
    private java.util.function.Predicate<String> opensPage=label->false;
    private boolean openingPage;
    private MenuDialog navigationParent;
    private static final int COVER_FLAGS=WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            |WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
    private boolean coveredByChild;
    private int uncoveredFlags,coveredPosition,coveredTop,coverGeneration;
    private Runnable rootBack;
    void setRootBack(Runnable action){rootBack=action;}
    void keepOpenFor(java.util.function.Predicate<String> routes){opensPage=routes;}
    boolean openingPage(){return openingPage;}
    private Runnable pageOpened=()->{};
    /** Runs after a page was opened from this menu. */
    void whenPageOpened(Runnable next){pageOpened=next;}
    MenuDialog navigationParent(){return navigationParent;}
    void setNavigationParent(MenuDialog parent){navigationParent=parent;}

    void coverForChild(){
        if(coveredByChild||!isShowing())return;
        Window window=getWindow();if(window==null)return;
        coveredByChild=true;coverGeneration++;
        uncoveredFlags=window.getAttributes().flags;
        View first=list.getChildAt(0);
        coveredPosition=first==null?-1:list.getFirstVisiblePosition();
        coveredTop=first==null?0:first.getTop();
        clearPick();
        window.addFlags(COVER_FLAGS);
        hide(); // Keep the same decor, menu levels, and adapter attached.
    }

    boolean revealFromChild(){
        if(!coveredByChild)return isShowing();
        Window window=getWindow();
        View decor=window==null?null:window.peekDecorView();
        if(decor==null||!decor.isAttachedToWindow())return false;
        int position=coveredPosition,top=coveredTop,generation=coverGeneration;
        releaseCover();
        show(); // Dialog.show() only makes the existing decor visible after hide().
        if(position>=0)list.post(()->{
            if(coveredByChild||generation!=coverGeneration||!isShowing()||!list.isAttachedToWindow())return;
            View first=list.getChildAt(0);
            if(first!=null&&list.getFirstVisiblePosition()==position&&first.getTop()==top)return;
            if(list instanceof ListView)((ListView)list).setSelectionFromTop(position,top-list.getListPaddingTop());
            else list.setSelection(position);
        });
        return isShowing();
    }

    private void releaseCover(){
        if(!coveredByChild)return;
        coveredByChild=false;
        Window window=getWindow();
        if(window!=null)window.setFlags(uncoveredFlags,COVER_FLAGS);
    }
    private final ArrayList<MenuItem> items=new ArrayList<>();
    private LinearLayout header;
    private ImageButton back;
    private TextView title, empty;
    private Typeface regular, medium;
    private int rowHeight;
    private AbsListView list;
    private final int columns;
    private boolean verticalColumnGroups;
    private boolean tiles;
    private View strip;
    /** Icons over short names, for a menu that is a set of actions and not a list of choices. */
    MenuDialog tiles(){tiles=true;return this;}
    /** A row of its own above the actions. */
    MenuDialog strip(View view){strip=view;return this;}
    private Runnable allAction,clearAction,applyAction;
    private java.util.function.BooleanSupplier canApply;
    private Button applyButton;
    private int maxHeight;
    private GradientDrawable glassFrame;
    private WindowManager glassManager;
    private final Consumer<Boolean> glassListener=this::setGlassEnabled;
    private android.window.OnBackInvokedCallback backCallback;
    private final BaseAdapter adapter=new BaseAdapter(){
        @Override public int getCount(){return items.size();}
        @Override public MenuItem getItem(int position){return items.get(position);}
        @Override public long getItemId(int position){return position;}
        @Override public boolean areAllItemsEnabled(){return false;}
        @Override public boolean isEnabled(int position){return getItem(position).isEnabled();}
        @Override public View getView(int position,View recycled,ViewGroup parent){
            MenuRow row=recycled==null?new MenuRow():(MenuRow)recycled;MenuItem item=getItem(position);
            if(row.item!=item){
                row.setPressed(false);
                row.setSelected(false);
                // A RippleDrawable keeps an exiting ripple across a recycled row unless replaced.
                row.setBackground(null);
            }
            boolean start=position==0||items.get(position-1).getGroupId()!=item.getGroupId();
            boolean end=position==items.size()-1||items.get(position+1).getGroupId()!=item.getGroupId();
            int edges=verticalColumnGroups?GroupedSurface.columnPosition(position,items.size(),columns)
                    :(start?GroupedSurface.START:0)|(end?GroupedSurface.END:0);
            row.bind(item,edges);
            if(tiles&&row.getLayoutParams().height!=rowHeight)row.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,rowHeight));
            return row;
        }
    };

    // Leave ListView's accessibility delegate in place so ACTION_CLICK still invokes onItemClick.
    private final class MenuRow extends LinearLayout {
        final TextView label;
        final ImageView leading, mark;
        MenuItem item;

        MenuRow(){
            super(MenuDialog.this.getContext());
            setGravity(Gravity.CENTER_VERTICAL);
            setPaddingRelative(dp(10),dp(3),dp(8),dp(3));
            setLayoutParams(new AbsListView.LayoutParams(LayoutParams.MATCH_PARENT,rowHeight));
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

            leading=menuIcon();
            LinearLayout.LayoutParams iconSize=new LinearLayout.LayoutParams(dp(34),dp(34));
            iconSize.setMarginEnd(dp(12));addView(leading,iconSize);
            label=label(14);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.setMaxLines(2);
            addView(label,new LinearLayout.LayoutParams(0,LayoutParams.MATCH_PARENT,1));
            mark=menuIcon();
            LinearLayout.LayoutParams markSize=new LinearLayout.LayoutParams(dp(18),dp(18));
            markSize.setMarginStart(dp(6));addView(mark,markSize);
            if(tiles){
                setOrientation(VERTICAL);setGravity(Gravity.CENTER);setPadding(dp(3),dp(9),dp(3),dp(5));
                iconSize.width=iconSize.height=dp(38);iconSize.setMarginEnd(0);iconSize.bottomMargin=dp(5);
                label.setTextSize(11.5f);label.setGravity(Gravity.CENTER_HORIZONTAL);
                label.setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
                mark.setVisibility(GONE);
            }
        }
        void bind(MenuItem item,int edges){
            this.item=item;
            boolean enabled=item.isEnabled(), active=item.isChecked();
            GroupedSurface.bind(this,theme,columns==1||verticalColumnGroups?edges:GroupedSurface.SINGLE,active);
            label.setText(display(item.getTitle()));
            label.setTypeface(active?medium:regular);
            label.setEnabled(enabled);
            String text=item.getTitle()==null?"":item.getTitle().toString();
            String normalized=text.toLowerCase(Locale.ROOT);
            boolean destructive=normalized.equals("delete")||normalized.contains("trash");
            int danger=theme.dark?0xFFFFA5A5:0xFF9C2424;
            label.setTextColor(destructive?danger:theme.ink);
            int iconColor=destructive?danger:theme.glyphInk();

            Drawable supplied=item.getIcon();
            if(supplied!=null){
                Drawable.ConstantState state=supplied.getConstantState();
                if(item.getIconTintList()==null&&supplied instanceof android.graphics.drawable.VectorDrawable)
                    leading.setImageDrawable(IconShape.of(getContext(),theme,supplied,38));
                else{
                Drawable icon=state==null?supplied:state.newDrawable(getResources(),getContext().getTheme()).mutate();
                ColorStateList suppliedTint=item.getIconTintList();
                if(suppliedTint!=null)icon.setTintList(suppliedTint);
                else if(supplied.getColorFilter()!=null)icon.setColorFilter(supplied.getColorFilter());
                else if((columns==1||verticalColumnGroups||tiles)&&supplied instanceof android.graphics.drawable.VectorDrawable)icon.setTint(iconColor);
                // The category grid supplies real file artwork. Keeping tint on the individual
                // drawable (not on the recycled ImageView) also preserves authored folds and marks.
                leading.setImageDrawable(icon);
                }
            }else leading.setImageDrawable(IconShape.of(getContext(),theme,menuResource(text,titles.get(titles.size()-1)),38));
            mark.setImageResource(item.hasSubMenu()?R.drawable.ic_chevron_right:R.drawable.ic_check);
            mark.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
            // Two narrow columns keep the space for the words; one column keeps its marks in line.
            mark.setVisibility(tiles?View.GONE:item.hasSubMenu()||active?View.VISIBLE:columns>1?View.GONE:View.INVISIBLE);
            if(tiles)setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),
                    rounded(destructive?(danger&0x00FFFFFF)|0x1F000000:GroupedSurface.fill(theme,active),16),rounded(Color.WHITE,16)));
            setEnabled(enabled);setActivated(active);setAlpha(enabled?1f:.45f);
        }
        @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info){
            super.onInitializeAccessibilityNodeInfo(info);
            if(item==null)return;
            info.setText(display(item.getTitle()));info.setEnabled(item.isEnabled());
            info.setCanOpenPopup(item.hasSubMenu());
            info.setCheckable(item.isCheckable());info.setChecked(item.isChecked());
        }
    }

    private ImageView menuIcon(){
        ImageView icon=new ImageView(getContext());icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    void setVerticalColumnGroups(boolean enabled){verticalColumnGroups=enabled;}
    MenuDialog(Context context,UiTheme theme,View anchor,Menu root,String rootTitle,Consumer<String> action){
        this(context,theme,anchor,root,rootTitle,1,action);
    }
    MenuDialog(Context context,UiTheme theme,View anchor,Menu root,String rootTitle,int columns,Consumer<String> action){
        super(context,theme.dark?R.style.DarkMenuDialog:R.style.LightMenuDialog);
        if(DesignSystem.allowsFloatingChrome(context))getContext().getTheme().applyStyle(R.style.AnythingCompactGlassSheet,true);
        this.theme=theme;this.anchor=anchor;this.action=action;this.columns=columns;levels.add(root);titles.add(rootTitle);
        setCanceledOnTouchOutside(true);
    }
    void setLiveAction(java.util.function.BiPredicate<Menu,MenuItem> handler){liveAction=handler;}
    void setFilterFooter(Runnable all,Runnable clear,Runnable apply,java.util.function.BooleanSupplier ready){
        allAction=all;clearAction=clear;applyAction=apply;canApply=ready;
    }
    private void filterChanged(){
        adapter.notifyDataSetChanged();
        if(applyButton!=null)applyButton.setEnabled(canApply.getAsBoolean());
    }
    @Override protected void onCreate(Bundle saved){super.onCreate(saved);
        Window window=getWindow();window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setWindowAnimations(0);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        regular=getContext().getResources().getFont(R.font.inter);
        medium=getContext().getResources().getFont(R.font.inter_medium);
        rowHeight=Math.max(dp(48),(int)Math.ceil(2*label(14).getPaint().getFontSpacing())+dp(8));
        if(tiles)rowHeight=dp(44)+(int)Math.ceil(2*label(12).getPaint().getFontSpacing());
        GradientDrawable surface=rounded(theme.sheet,14);if(!theme.expressive)surface.setStroke(dp(1),theme.line);
        if(DesignSystem.allowsFloatingChrome(getContext())){
            glassFrame=surface;
            window.setBackgroundDrawable(surface);
        }else window.setBackgroundDrawableResource(android.R.color.transparent);
        LinearLayout content=new LinearLayout(getContext());content.setOrientation(LinearLayout.VERTICAL);
        content.setPaddingRelative(dp(5),dp(5),dp(5),dp(5));
        content.setBackground(glassFrame!=null?rounded(Color.TRANSPARENT,14):surface);
        content.setElevation(0);content.setClipToOutline(true);window.setElevation(dp(5));
        header=new LinearLayout(getContext());header.setGravity(Gravity.CENTER_VERTICAL);
        back=new ImageButton(getContext());back.setId(R.id.menu_back);back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));back.setPadding(dp(14),dp(14),dp(14),dp(14));
        back.setBackground(rowFeedback());back.setOnClickListener(v->goBack());
        header.addView(back,new LinearLayout.LayoutParams(dp(48),rowHeight));title=label(14);title.setId(R.id.menu_title);
        title.setTypeface(medium);title.setMaxLines(2);if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        header.addView(title,new LinearLayout.LayoutParams(0,tiles?dp(48):rowHeight,1));content.addView(header);
        if(tiles)content.setPadding(dp(10),dp(6),dp(10),dp(10));
        if(strip!=null){
            LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.bottomMargin=dp(8);
            content.addView(strip,place);
        }
        list=columns==1?new MenuDragList(getContext()):new MenuDragGrid(getContext(),columns);
        if(list instanceof ListView)GroupedSurface.list((ListView)list,theme);
        else if(list instanceof android.widget.GridView){
            ((android.widget.GridView)list).setHorizontalSpacing(dp(tiles?6:3));
            ((android.widget.GridView)list).setVerticalSpacing(dp(tiles?6:3));
        }
        list.setVerticalScrollBarEnabled(false);
        // A ListView selector keeps drawing at the old position after the submenu replaces its items.
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));list.setAdapter(adapter);content.addView(list);
        empty=label(14);empty.setText(R.string.ui_no_actions_available);empty.setTextColor(theme.muted);
        empty.setPaddingRelative(dp(10),0,dp(10),0);
        content.addView(empty,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,rowHeight));
        if(applyAction!=null){
            LinearLayout footer=new LinearLayout(getContext());footer.setGravity(Gravity.CENTER_VERTICAL);
            footer.addView(footerButton(MenuDialog.this.getContext().getString(R.string.menu_dialog_all),()->{allAction.run();filterChanged();}),new LinearLayout.LayoutParams(0,dp(48),1));
            footer.addView(footerButton(MenuDialog.this.getContext().getString(R.string.menu_dialog_clear),()->{clearAction.run();filterChanged();}),new LinearLayout.LayoutParams(0,dp(48),1));
            applyButton=footerButton(MenuDialog.this.getContext().getString(R.string.menu_dialog_apply),()->{if(canApply.getAsBoolean()){dismiss();applyAction.run();}});
            footer.addView(applyButton,new LinearLayout.LayoutParams(0,dp(48),1));
            content.addView(footer,new LinearLayout.LayoutParams(-1,dp(48)));
            applyButton.setEnabled(canApply.getAsBoolean());
        }
        list.setOnItemClickListener((parent,view,position,id)->{if(coveredByChild)return;MenuItem item=items.get(position);if(!item.isEnabled())return;
            if(item.hasSubMenu()){
                int top=list.getChildCount()==0?0:list.getChildAt(0).getTop();
                parentPositions.add(new int[]{list.getFirstVisiblePosition(),top});
                levels.add(item.getSubMenu());titles.add(item.getTitle().toString());render();
            }
            else if(liveAction!=null&&liveAction.test(levels.get(levels.size()-1),item)){
                filterChanged();
                if(item.isCheckable())list.announceForAccessibility(getContext().getString(item.isChecked()?R.string.menu_checked_on:R.string.menu_checked_off,display(item.getTitle())));
            }else{
                String value=item.getTitle().toString();
                if(!opensPage.test(value)){dismiss();action.accept(value);return;}
                openingPage=true;
                try{action.accept(value);}finally{openingPage=false;}
                pageOpened.run();
            }});
        setContentView(content);window.setElevation(dp(5));render();
        if(android.animation.ValueAnimator.areAnimatorsEnabled())animateFromAnchor(content);
    }
    private Button footerButton(String label,Runnable click){
        Button button=new Controls.Key(getContext());button.setAllCaps(false);button.setText(label);
        button.setTypeface(medium);button.setTextColor(theme.ink);button.setTextSize(13);
        button.setMinWidth(0);button.setMinimumWidth(0);button.setStateListAnimator(null);
        button.setBackground(rowFeedback());button.setOnClickListener(view->click.run());return button;
    }
    private void animateFromAnchor(View content){
        content.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener(){
            @Override public boolean onPreDraw(){
                content.getViewTreeObserver().removeOnPreDrawListener(this);
                // Do not animate the row geometry while a finger may already be down.
                content.setAlpha(0);
                content.animate().alpha(1).setDuration(120).start();
                return true;
            }
        });
    }
    private int accentAlpha(int alpha){
        return Color.argb(alpha,Color.red(theme.accent),Color.green(theme.accent),Color.blue(theme.accent));
    }
    private GradientDrawable rounded(int color,int radius){
        GradientDrawable shape=new GradientDrawable();shape.setColor(color);shape.setCornerRadius(ExpressivePalette.corner(dp(radius)));return shape;
    }
    private StateListDrawable rowFeedback(){
        StateListDrawable feedback=new StateListDrawable();
        feedback.addState(new int[]{android.R.attr.state_enabled,android.R.attr.state_pressed},
                rounded(accentAlpha(45),10));
        feedback.addState(new int[]{android.R.attr.state_enabled,android.R.attr.state_focused},
                rounded(accentAlpha(35),10));
        feedback.addState(new int[]{android.R.attr.state_enabled,android.R.attr.state_selected},
                rounded(accentAlpha(35),10));
        feedback.addState(new int[]{android.R.attr.state_activated},rounded(accentAlpha(theme.dark?26:17),10));
        feedback.addState(new int[0],new ColorDrawable(Color.TRANSPARENT));
        return feedback;
    }
    private TextView label(int size){
        TextView label=new TextView(getContext());
        label.setTextColor(theme.ink);label.setTextSize(size);label.setTypeface(regular);
        label.setIncludeFontPadding(false);label.setGravity(Gravity.CENTER_VERTICAL);
        label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }

    private CharSequence display(CharSequence command){
        return MenuLabels.display(getContext(),command);
    }

    private static int menuResource(String label,String level){
        String name=label.trim().toLowerCase(Locale.ROOT);
        switch(name){
            // The three different comparisons are deliberately not variations on the sort arrow.
            case "name": case "file name": case "filename": return R.drawable.ic_rename;
            case "path": case "file path": return R.drawable.ic_locations;
            case "size": case "file size": return R.drawable.ic_menu_size;
            case "modified": case "date modified": case "date": return R.drawable.ic_history;
            case "ascending": return R.drawable.ic_menu_ascending;
            case "descending": case "reverse order": return R.drawable.ic_sort;
            case "auto": case "automatic": return R.drawable.ic_menu_auto;
            case "list": case "file list": case "show file list": return R.drawable.ic_list;
            case "compact": case "compact list": case "details": return R.drawable.ic_compact;
            case "grid": case "tiles": return R.drawable.ic_grid;
            case "storage map": case "show storage map": return R.drawable.ic_storage_map;
            case "map results": return R.drawable.ic_map_results;
            case "display": case "view": case "change view": return R.drawable.ic_grid;
            case "search": return R.drawable.ic_search;
            case "clear search": case "clear search and folder": case "clear folder": case "clear both": case "close tab": return R.drawable.ic_close;
            case "search options": case "file actions": case "index scope": return R.drawable.ic_options;
            case "match case": case "whole word": case "whole words": return R.drawable.ic_rename;
            case "match path": case "include folder paths": return R.drawable.ic_locations;
            case "reset matching options": return R.drawable.ic_refresh;
            case "regular expressions": case "filters": case "file types": return R.drawable.ic_subtype;
            case "recent searches": case "recent folders": case "folder history": return R.drawable.ic_history;
            case "save search": case "saved searches": case "bookmarked folders": return R.drawable.ic_document;
            case "storage": case "shared storage": case "start location": return R.drawable.ic_locations;
            case "root folders": return R.drawable.ic_root;
            case "check for updates": return R.drawable.ic_app_update;
            case "refresh": case "reload": return R.drawable.ic_refresh;
            case "index statistics": case "show status": return R.drawable.ic_menu_size;
            case "export results": return R.drawable.ic_share;
            case "appearance": case "theme": case "wallpaper tint": case "system": case "dark": case "light": return R.drawable.ic_brightness;
            case "touch feedback": return R.drawable.ic_volume;
            case "new tab": return R.drawable.ic_tab_add;
            case "move earlier": return R.drawable.ic_back;
            case "move later": return R.drawable.ic_chevron_right;
            case "two-pane files": case "open two-pane files": case "resume two-pane files": return R.drawable.ic_two_pane_files;
            case "workspace tabs": return R.drawable.ic_workspaces;
            case "file access": case "hidden files": return R.drawable.ic_folder;
            case "help": return R.drawable.ic_help_center;
            case "guided tour": case "viewer guide": return R.drawable.ic_guided_tour;
            case "support development": return R.drawable.ic_message;
            case "hex view": case "syntax": case "dex": return R.drawable.ic_type_code;
            case "export page table to excel": return R.drawable.ic_type_sheet;
            case "open in pdf to word": return R.drawable.ic_type_word;
            case "cleaner": return R.drawable.ic_cleaner;
            case "duplicate finder": return R.drawable.ic_duplicate_finder;
            case "compare files": return R.drawable.ic_two_pane_files;
            case "compress to zip": return R.drawable.ic_archive;
            case "edit pcm wav": return R.drawable.ic_type_audio;
            case "edit text": return R.drawable.ic_edit_text;
            case "make a study card": return R.drawable.ic_note;
            case "undo last batch edit": return R.drawable.ic_undo;
            case "batch edit pages": case "find smart crops": return R.drawable.ic_viewer_photo_edit;
            case "home screen widgets": return R.drawable.ic_widgets;
            case "auto-hide controls": return R.drawable.ic_settings_auto_hide;
            case "anything tools": return R.drawable.ic_storage_drawer_tools;
            case "switch windows": return R.drawable.ic_windows;
            case "sort": return R.drawable.ic_sort;
            case "recently added": case "saved scan drafts": return R.drawable.ic_history;
            case "show in anything files": case "choose from android files": case "other files": return R.drawable.ic_folder;
            case "search file paths": return R.drawable.ic_locations;
            case "file category": case "file types.": case "compatible file type": case "regular expression": return R.drawable.ic_subtype;
            case "tolerate typos": case "typo-tolerant search": return R.drawable.ic_search;
            case "scanner options": case "scan and export limits": return R.drawable.ic_options;
            case "cancel": case "clear": return R.drawable.ic_close;
        }
        if(name.contains("delete")||name.contains("trash"))return R.drawable.ic_delete;
        if(name.contains("paste"))return R.drawable.ic_paste;
        if(name.contains("copy"))return R.drawable.ic_copy;
        if(name.contains("move")||name.contains("cut"))return R.drawable.ic_cut;
        if(name.contains("rename"))return R.drawable.ic_rename;
        if(name.contains("share"))return R.drawable.ic_share;
        if(name.contains("select"))return R.drawable.ic_select;
        if(name.contains("properties")||name.contains("info"))return R.drawable.ic_document;
        if(name.contains("open with"))return R.drawable.ic_app;
        if(name.contains("archive")||name.contains("extract"))return R.drawable.ic_archive;
        if(name.contains("folder")||name.contains("location"))return R.drawable.ic_folder;
        if(name.contains("open")||name.contains("preview"))return R.drawable.ic_file;
        if("Workspace tabs".equals(level))return R.drawable.ic_workspaces;
        if(name.startsWith("/")||"Folder history".equals(level))return R.drawable.ic_folder;
        return R.drawable.ic_more_vertical;
    }
    private int dp(int value){return Math.round(value*getContext().getResources().getDisplayMetrics().density);}
    // Anchor bounds and params.x are physical left-based window coordinates in any locale.
    @SuppressWarnings("RtlHardcoded")
    private void position(int desiredHeight,int usefulHeight){
        Rect frame=new Rect();anchor.getWindowVisibleDisplayFrame(frame);
        int[] at=new int[2];anchor.getLocationOnScreen(at);
        int margin=dp(8),top=frame.top+margin,bottom=Math.max(top+1,frame.bottom-margin);
        int edgeTop=Math.max(top,Math.min(at[1],bottom));
        int edgeBottom=Math.max(top,Math.min(at[1]+anchor.getHeight(),bottom));
        int above=edgeTop-top,below=bottom-edgeBottom;
        // Prefer the anchored side that fits. Near the bottom the menu opens upward,
        // and only overlaps the anchor if neither side can show a useful number of rows.
        boolean opensBelow=below>=desiredHeight||above<desiredHeight&&below>=above;
        int available=opensBelow?below:above;
        int height=Math.min(desiredHeight,available);
        int y;
        if(available<Math.min(desiredHeight,usefulHeight)){
            height=Math.min(desiredHeight,bottom-top);
            y=opensBelow?Math.min(edgeBottom,bottom-height):Math.max(top,edgeTop-height);
        }else{
            y=opensBelow?edgeBottom:edgeTop-height;
        }
        maxHeight=Math.max(1,height);
        int width=Math.max(1,Math.min(dp(columns>1?380:272),frame.width()-margin*2));
        int aligned=at[0]+anchor.getWidth()/2<frame.centerX()?at[0]:at[0]+anchor.getWidth()-width;
        int left=Math.max(frame.left+margin,Math.min(aligned,frame.right-width-margin));
        WindowManager.LayoutParams params=getWindow().getAttributes();params.gravity=Gravity.TOP|Gravity.LEFT;
        params.x=left-frame.left;
        params.y=y-frame.top;params.width=width;params.height=WindowManager.LayoutParams.WRAP_CONTENT;
        getWindow().setAttributes(params);
    }
    private void render(){clearPick();boolean nested=levels.size()>1;header.setVisibility(tiles||nested||applyAction!=null?View.VISIBLE:View.GONE);back.setVisibility(nested?View.VISIBLE:View.GONE);
        title.setText(display(titles.get(titles.size()-1)));back.setContentDescription(MenuDialog.this.getContext().getString(R.string.menu_dialog_back_to, display(titles.get(Math.max(0,titles.size()-2)))));
        items.clear();Menu current=levels.get(levels.size()-1);for(int n=0;n<current.size();n++)if(current.getItem(n).isVisible())items.add(current.getItem(n));
        int rows=(items.size()+columns-1)/columns;
        if(tiles){
            // A long name takes a second line; the tiles grow for it instead of cutting it.
            android.text.TextPaint words=new android.text.TextPaint(label(12).getPaint());
            words.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,11.5f,getContext().getResources().getDisplayMetrics()));words.setTypeface(medium);
            int across=Math.min(dp(380),getContext().getResources().getDisplayMetrics().widthPixels-dp(16)),lines=1;
            float room=(across-dp(20)-dp(6)*(columns-1))/(float)columns-dp(7);
            for(MenuItem item:items)if(words.measureText(String.valueOf(display(item.getTitle())))>room)lines=2;
            rowHeight=dp(60)+(int)Math.ceil(lines*words.getFontSpacing());
        }
        int chrome=dp(10)+(nested||applyAction!=null?rowHeight:0)+(applyAction!=null?dp(48):0);
        if(tiles)chrome+=dp(54)+dp(6)*Math.max(0,rows-1)+(strip!=null?dp(58):0);
        int gaps=(tiles?dp(6):columns>1?dp(3):theme.expressive?dp(2):dp(1))*Math.max(0,rows-1);
        position(chrome+Math.max(1,rows)*rowHeight+(tiles?0:gaps),chrome+4*rowHeight);
        int space=Math.max(1,maxHeight-chrome);
        list.setLayoutParams(new LinearLayout.LayoutParams(-1,Math.min(rowHeight*rows+gaps,space+gaps)));
        list.setVisibility(items.isEmpty()?View.GONE:View.VISIBLE);empty.setVisibility(items.isEmpty()?View.VISIBLE:View.GONE);
        adapter.notifyDataSetChanged();
        if(list instanceof ListView)((ListView)list).setSelectionFromTop(0,0);
        else list.setSelection(list.isInTouchMode()?android.widget.AdapterView.INVALID_POSITION:0);
        setTitle(display(titles.get(titles.size()-1)));
        if(!list.isInTouchMode()){
            if(nested)back.requestFocus();else if(!items.isEmpty())list.requestFocus();
        }
    }
    private void goBack(){
        if(coveredByChild)return;
        if(levels.size()==1){dismiss();if(rootBack!=null)rootBack.run();return;}
        levels.remove(levels.size()-1);titles.remove(titles.size()-1);
        int[] previous=parentPositions.remove(parentPositions.size()-1);
        render();
        if(list instanceof ListView)((ListView)list).setSelectionFromTop(previous[0],previous[1]);
        else list.setSelection(previous[0]);
    }
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){PanelPlace.touched(event);return super.dispatchTouchEvent(event);}
    @Override public void onBackPressed(){goBack();}
    private void setGlassEnabled(boolean enabled){
        if(Build.VERSION.SDK_INT<31||glassFrame==null||getWindow()==null)return;
        enabled&=!tiles; // Icons and short names need a calm ground.
        glassFrame.setColor(tiles?theme.sheet:enabled?(theme.chrome&0x00FFFFFF)|(DesignSystem.COMPACT_GLASS_OPACITY<<24):theme.chrome);
        getWindow().setBackgroundBlurRadius(enabled?dp(14):0);
    }
    @Override protected void onStart(){super.onStart();
        if(Build.VERSION.SDK_INT>=31&&glassFrame!=null){
            glassManager=getWindow().getWindowManager();
            if(glassManager!=null){
                setGlassEnabled(glassManager.isCrossWindowBlurEnabled());
                glassManager.addCrossWindowBlurEnabledListener(glassListener);
            }
        }
        if(Build.VERSION.SDK_INT>=33){backCallback=this::goBack;getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);}}
    private void clearPick(){
        if(list instanceof MenuDragList)((MenuDragList)list).clearPick();
        if(list instanceof MenuDragGrid)((MenuDragGrid)list).clearPick();
    }
    @Override protected void onStop(){
        releaseCover();
        if(Build.VERSION.SDK_INT>=31&&glassManager!=null){
            glassManager.removeCrossWindowBlurEnabledListener(glassListener);
            glassManager=null;
        }
        clearPick();if(Build.VERSION.SDK_INT>=33&&backCallback!=null){getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);backCallback=null;}
        super.onStop();}
}
