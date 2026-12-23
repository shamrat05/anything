package dev.fastsearch.android;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ImageView;
import java.util.ArrayList;
import java.util.List;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Native passive chapter reader. All strings from the book are displayed as plain text. */
// Requires the owning Activity and a parsed book; never XML-inflated.
@android.annotation.SuppressLint("ViewConstructor")
final class EpubReaderPanel extends LinearLayout {
    interface Scroller {ScrollView make(TextView... content);}
    private final Activity owner;
    private final EpubTextBook.Page page;
    private final UiTheme theme;
    private final SharedPreferences appearance;
    private final TextView bookTitle,summary;
    private final List<TextView> paragraphs=new ArrayList<>();
    private final IntConsumer jump;
    private final Consumer<AppSheet> activeSheet;
    private final IntConsumer resize;
    final ScrollView scroll;
    private int palette, font;
    EpubReaderPanel(Activity owner,UiTheme theme,EpubTextBook.Page page,List<EpubRasterImages.Picture> pictures,int textSize,Scroller scroller,
                    IntConsumer jump,IntConsumer resize,Consumer<AppSheet> activeSheet){
        super(owner);this.owner=owner;this.theme=theme;this.page=page;this.jump=jump;this.resize=resize;this.activeSheet=activeSheet;
        appearance=owner.getSharedPreferences("ui",0);palette=appearance.getInt("epubPalette",0);font=appearance.getInt("epubFont",0);
        setOrientation(VERTICAL);
        bookTitle=label(page.title,18);
        bookTitle.setTypeface(getResources().getFont(R.font.inter_semibold));
        bookTitle.setMaxLines(2);bookTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if(Build.VERSION.SDK_INT>=28)bookTitle.setAccessibilityHeading(true);
        bookTitle.setPadding(dp(16),dp(12),dp(16),0);addView(bookTitle,new LayoutParams(-1,-2));
        summary=label(owner.getString(R.string.epub_reader_panel_chapter_of_text_view, (page.index+1), page.chapters.size()),13);
        summary.setPadding(dp(16),dp(4),dp(16),dp(4));addView(summary,new LayoutParams(-1,-2));
        if(pictures==null||pictures.isEmpty()){
            TextView body=paragraph(page.chapterIssue!=null?page.chapterIssue:page.text.isEmpty()?owner.getString(R.string.epub_reader_panel_detail_no_readable_text_in_this_chapter):page.text,textSize);
            scroll=scroller.make(body);scroll.setFillViewport(true);scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
        }else{
            LinearLayout story=new LinearLayout(owner);story.setOrientation(VERTICAL);
            int offset=0;
            for(EpubRasterImages.Picture picture:pictures){
                int at=Math.max(offset,Math.min(page.text.length(),picture.source.start));
                appendParagraph(story,offset,at,textSize);
                ImageView image=new ImageView(owner);
                image.setAdjustViewBounds(true);image.setScaleType(ImageView.ScaleType.FIT_CENTER);image.setMaxHeight(dp(430));
                image.setPadding(dp(18),dp(5),dp(18),dp(5));
                image.setImageBitmap(picture.bitmap);
                if(picture.source.alt.isEmpty())image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                else image.setContentDescription(picture.source.alt);
                story.addView(image,new LayoutParams(-1,-2));
                offset=Math.max(at,Math.min(page.text.length(),picture.source.end));
            }
            appendParagraph(story,offset,page.text.length(),textSize);
            if(story.getChildCount()==0)story.addView(paragraph(owner.getString(R.string.epub_reader_panel_detail_no_readable_text_in_this_chapter),textSize),new LayoutParams(-1,-2));
            scroll=scroller.make(paragraphs.toArray(new TextView[0]));scroll.setFillViewport(true);
            scroll.addView(story,new ScrollView.LayoutParams(-1,-2));
        }
        addView(scroll,new LayoutParams(-1,0,1));
        LinearLayout dock=new LinearLayout(owner);dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(6),0,dp(6),dp(4));
        View back=tool(R.drawable.ic_viewer_previous,R.string.epub_reader_panel_previous,()->jump.accept(page.index-1));back.setEnabled(page.index>0);
        back.setContentDescription(owner.getString(R.string.epub_reader_panel_previous_chapter));
        View contents=tool(R.drawable.ic_list,R.string.epub_reader_panel_contents,this::contents);contents.setContentDescription(owner.getString(R.string.epub_reader_panel_chapter_contents));
        View next=tool(R.drawable.ic_viewer_next,R.string.epub_reader_panel_next,()->jump.accept(page.index+1));next.setEnabled(page.index+1<page.chapters.size());
        next.setContentDescription(owner.getString(R.string.epub_reader_panel_next_chapter));
        dock.addView(back,new LayoutParams(0,dp(50),1));dock.addView(contents,new LayoutParams(0,dp(50),1));
        dock.addView(tool(R.drawable.ic_options,R.string.epub_reader_panel_reading_appearance,this::style),new LayoutParams(0,dp(50),1));
        dock.addView(next,new LayoutParams(0,dp(50),1));addView(dock,new LayoutParams(-1,-2));
        applyAppearance();
    }
    private void appendParagraph(LinearLayout story,int from,int to,int size){
        String text=page.text.substring(from,to).trim();
        if(!text.isEmpty())story.addView(paragraph(text,size),new LayoutParams(-1,-2));
    }
    private TextView paragraph(String text,int size){
        TextView body=label(text,size);
        body.setAutoLinkMask(0);body.setLinksClickable(false);body.setTextIsSelectable(true);
        body.setLineSpacing(dp(5),1.14f);body.setGravity(Gravity.START|Gravity.TOP);
        body.setTextDirection(page.rtl?View.TEXT_DIRECTION_FIRST_STRONG_RTL:View.TEXT_DIRECTION_FIRST_STRONG);
        if(!page.language.isEmpty()){
            java.util.Locale locale=java.util.Locale.forLanguageTag(page.language);
            if(!locale.getLanguage().isEmpty())body.setTextLocale(locale);
        }
        body.setPadding(dp(18),dp(12),dp(18),dp(28));FileViewerActivity.simpleTextLayout(body);
        paragraphs.add(body);return body;
    }
    void setReadingSize(int value){for(TextView paragraph:paragraphs)paragraph.setTextSize(value);}
    private void contents(){
        AppSheet sheet=new AppSheet(owner,EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_contents),true);
        activeSheet.accept(sheet);
        ListView chapters=new ListView(owner);
        GroupedSurface.list(chapters,sheet.theme);chapters.setSelector(android.R.color.transparent);
        chapters.setAdapter(new BaseAdapter(){
            @Override public int getCount(){return page.chapters.size();}
            @Override public Object getItem(int i){return page.chapters.get(i);}
            @Override public long getItemId(int i){return i;}
            @Override public View getView(int i,View reuse,ViewGroup parent){
                TextView row=reuse instanceof TextView?(TextView)reuse:sheet.text("",16,sheet.theme.ink);
                row.setMinHeight(dp(52));row.setPadding(dp(16),dp(8),dp(16),dp(8));row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                String title=page.chapters.get(i).title;
                row.setText(i==page.index?owner.getString(R.string.release_selected_chapter,title):title);
                row.setContentDescription(row.getContext().getString(R.string.epub_reader_panel_chapter, (i+1), title, (i==page.index?", current chapter":"")));
                GroupedSurface.bind(row,sheet.theme,GroupedSurface.position(i,getCount()),i==page.index);
                return row;
            }
        });
        chapters.setOnItemClickListener((list,view,index,id)->{sheet.dismiss();jump.accept(index);});
        sheet.content.addView(chapters,new LayoutParams(-1,0,1));
        sheet.show();chapters.setSelection(page.index);
    }
    private void style(){
        AppSheet sheet=new AppSheet(owner,EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_reading_appearance));
        activeSheet.accept(sheet);
        sheet.content.addView(sheet.text(EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_reflowed_text_and_supported_local_images_no_fixed),14,sheet.theme.muted));
        LinearLayout size=new LinearLayout(owner);
        Button less=button(EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_smaller_text),()->resize.accept(-1)),more=button(EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_larger_text),()->resize.accept(1));
        size.addView(less,new LayoutParams(0,dp(50),1));size.addView(more,new LayoutParams(0,dp(50),1));
        sheet.content.addView(size);
        options(sheet,font,this::setFont,R.string.epub_reader_panel_font_system_sans_serif,R.string.epub_reader_panel_font_serif);
        options(sheet,palette,this::setPalette,R.string.epub_reader_panel_contrast_follow_app,R.string.epub_reader_panel_contrast_light,
                R.string.epub_reader_panel_contrast_sepia,R.string.epub_reader_panel_contrast_dark);
        sheet.action(EpubReaderPanel.this.getContext().getString(R.string.epub_reader_panel_done),true,false,null);sheet.show();
    }
    private void options(AppSheet sheet,int chosen,IntConsumer pick,int... names){
        android.widget.RadioGroup group=new android.widget.RadioGroup(owner);
        for(int i=0;i<names.length;i++){
            android.widget.RadioButton choice=new Controls.Choice(owner);choice.setText(names[i]);choice.setId(View.generateViewId());
            group.addView(choice,new LayoutParams(-1,-2));
            if(i==chosen)group.check(choice.getId());
            int value=i;choice.setOnClickListener(view->pick.accept(value));
        }
        LayoutParams place=new LayoutParams(-1,-2);place.topMargin=dp(10);sheet.content.addView(group,place);
    }
    private View tool(int icon,int name,Runnable action){return new ToolScreenStyle(owner,theme).icon(icon,owner.getString(name),action);}
    private void setFont(int value){font=value;appearance.edit().putInt("epubFont",value).apply();applyAppearance();}
    private void setPalette(int value){palette=value;appearance.edit().putInt("epubPalette",value).apply();applyAppearance();}
    private void applyAppearance(){
        int bg=theme.surface,ink=theme.ink;
        if(palette==1){bg=Color.WHITE;ink=0xff14212c;}
        else if(palette==2){bg=0xfff3e9d2;ink=0xff382819;}
        else if(palette==3){bg=0xff171b22;ink=0xfff2f4f6;}
        setBackgroundColor(bg);
        for(TextView paragraph:paragraphs){paragraph.setTextColor(ink);paragraph.setTypeface(font==1?Typeface.SERIF:Typeface.SANS_SERIF);}
        bookTitle.setTextColor(ink);summary.setTextColor(ink);
        // Dock color follows its containing page, so keep controls legible for any override.
        tintButtons(this,ink);
    }
    private static void tintButtons(View view,int ink){
        if(view instanceof android.widget.ImageButton){((ImageView)view).setImageTintList(android.content.res.ColorStateList.valueOf(ink));view.setAlpha(view.isEnabled()?1f:.4f);return;}
        if(view instanceof Button){Button b=(Button)view;b.setTextColor(ink);b.setAlpha(b.isEnabled()?1f:.4f);return;}
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++)tintButtons(group.getChildAt(i),ink);}
    }
    private TextView label(String value,int size){TextView label=new TextView(owner);label.setTextSize(size);label.setText(value);return label;}
    private Button button(String name,Runnable action){Button button=new Controls.Key(owner);button.setText(name);button.setAllCaps(false);button.setOnClickListener(view->action.run());return button;}
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
