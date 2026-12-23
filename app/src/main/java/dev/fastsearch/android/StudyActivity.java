package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.fastsearch.core.StudySchedule;
import dev.fastsearch.core.StudyBackup;
import dev.fastsearch.core.StudyCardFilter;
import dev.fastsearch.core.StudyHtml;
import dev.fastsearch.core.StudyMemory;
import dev.fastsearch.core.StudyText;

/** Private local deck, text-card and review workspace. */
public final class StudyActivity extends Activity {
    private static final int IMPORT=81,EXPORT=82,PICK_IMPORT=85,PICTURE=87;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private StudyStore db;
    private StudyReviewPositionStore reviewPosition;
    private UiTheme theme;
    private ToolScreenStyle ui;
    /** The four answers stay under the card, however long it is. */
    private LinearLayout operations,body,feedback,answers;
    private ProgressBar loading;
    private ScrollView scroll;
    private TextView name,status;
    private View back;
    private ToolDock dock;
    private boolean extra;
    private StudyStore.Deck selected;
    private int offset;
    private String cardQuery="";
    private AlertDialog findDialog;
    private boolean busy,closed,reviewing,revealed;
    private StudyStore.Card dueCard;
    private StudyStore.GradeReceipt lastAnswer;
    private String startFolder;
    private StudyFace face;
    private java.util.function.Consumer<ToolInputPicker.Selection> pictureChosen;
    private byte[] pendingExport;
    private String draftExcerpt;
    private StudyReadAloud readAloud;
    private StudyVoiceEditor dictateEditor;
    private int voiceEpoch;

    /** Internal file-menu target. No generic text/CSV paste is inferred from a file click. */
    static Intent fromFile(Context context,String path,String expectedIdentity){
        return ToolContextFile.intent(context,StudyActivity.class,path,expectedIdentity,contextProfile(path));
    }
    static ToolInputPicker.Profile contextProfile(String path){
        if(path==null)return null;
        final String name=new java.io.File(path).getName();
        if(ToolInputPicker.Profile.ANKI.matches(name))return ToolInputPicker.Profile.ANKI;
        if(ToolInputPicker.Profile.TSV.matches(name))return ToolInputPicker.Profile.TSV;
        if(ToolInputPicker.Profile.STUDY_BACKUP.matches(name))return ToolInputPicker.Profile.STUDY_BACKUP;
        return null;
    }

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);
        db=new StudyStore(this);reviewPosition=new StudyReviewPositionStore(this);ui=new ToolScreenStyle(this,theme);
        LinearLayout root=column();root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());return insets.consumeSystemWindowInsets();
        });
        back=ui.back(this::navigateBack);name=ui.title(StudyActivity.this.getString(R.string.study_study),18);name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);ui.header(root,back,name);
        scroll=new ScrollView(this);scroll.setFillViewport(true);LinearLayout content=column();
        ui.inset(content,16,12);operations=column();body=column();
        ui.add(content,operations,8);ui.add(content,body,4);
        scroll.addView(content);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        feedback=ui.row();ui.inset(feedback,20,6);
        loading=ui.spinner();LinearLayout.LayoutParams indicator=new LinearLayout.LayoutParams(dp(20),dp(20));
        indicator.setMarginEnd(dp(10));feedback.addView(loading,indicator);
        status=ui.text("",13,theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status,new LinearLayout.LayoutParams(0,-2,1));root.addView(feedback);
        answers=ui.row();ui.inset(answers,16,6);answers.setVisibility(View.GONE);root.addView(answers);
        dock=new ToolDock(this,theme);root.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        setStatus("");
        draftExcerpt=StudyExcerpt.take(getIntent());
        readAloud=new StudyReadAloud(this,this::speechStatus);
        setContentView(root);
        ToolContextFile incoming=ToolContextFile.take(getIntent());
        if(incoming==null)showDecks();
        else run(StudyActivity.this.getString(R.string.study_ui_checking_the_selected_file),()->{
            ToolInputPicker.Profile profile=contextProfile(incoming.path);
            if(profile==null)throw new IOException("Choose a TSV card file or an Anything Study backup.");
            ToolInputPicker.Selection file=incoming.capture(getApplicationContext(),profile);
            return ()->{
                startFolder=new java.io.File(file.path).getParent();
                importFile(file,null);
            };
        },issue->{showDecks();pendingNotice=issue;});
    }
    private void showDecks(){
        reviewing=false;stopReading();
        lastAnswer=null;
        selected=null;cardQuery="";reviewing=false;name.setText(R.string.widget_tools_study_label);operations.removeAllViews();body.removeAllViews();
        setStatus("");
        extra=false;deckDock("decks");
        if(draftExcerpt!=null)ui.add(body,ui.notice(getString(R.string.study_choose_a_deck_for_your_excerpt),getString(R.string.study_nothing_has_been_saved_yet)),0);
        scroll.scrollTo(0,0);
        run(StudyActivity.this.getString(R.string.study_ui_opening_your_decks),()->{
            List<StudyStore.Deck> decks=db.decks(System.currentTimeMillis());
            StudyReviewPosition position=reviewPosition.read();
            return ()->{
                int waiting=0;StudyStore.Deck ready=null;
                for(StudyStore.Deck deck:decks){
                    waiting+=deck.due;
                    if(deck.due>0&&(ready==null||position!=null&&deck.id==position.deck))ready=deck;
                }
                all=decks;deckDock("decks");
                if(decks.isEmpty())ui.add(body,ui.hero(R.drawable.ic_type_book,ui.title(getString(R.string.study_first),22),ui.text(getString(R.string.study_first_detail),15,theme.muted)),20);
                else if(ready!=null&&draftExcerpt==null){
                    StudyStore.Deck next=ready;
                    LinearLayout today=ui.row(IconShape.of(this,theme,R.drawable.ic_play,56),getString(R.string.study_due_total,waiting),next.title(),null,()->{if(!busy)review(next,true);});
                    today.setBackground(AppSheet.shape(IconShape.card(theme,IconShape.PINK),dp(28)));today.setMinimumHeight(dp(92));
                    ((TextView)((LinearLayout)today.getChildAt(1)).getChildAt(0)).setTextSize(20);
                    ui.add(body,today,0);
                }
                // Wide screens show the decks next to each other.
                int across=Math.max(1,Math.min(3,Math.round(getResources().getConfiguration().screenWidthDp/380f)));
                LinearLayout line=null;
                for(int i=0;i<decks.size();i++){
                    StudyStore.Deck deck=decks.get(i);
                    if(i%across==0){line=ui.row();line.setBaselineAligned(false);ui.add(body,line,8);}
                    ui.weight(line,deckCard(deck));
                }
                for(int i=decks.size();line!=null&&i%across!=0;i++)ui.weight(line,new android.widget.Space(this));
            };
        },issue->ui.add(body,button(StudyActivity.this.getString(R.string.study_retry_loading_decks),this::showDecks),10));
    }
    private List<StudyStore.Deck> all=new ArrayList<>();
    /** A deck in its own colour, with what waits in it: new cards, cards being learned, and cards to repeat. */
    private View deckCard(StudyStore.Deck deck){
        int tone=deck.tone();
        LinearLayout card=ui.row(IconShape.toned(this,theme,R.drawable.ic_type_book,tone,44),deck.title(),deck.parent().isEmpty()?getString(R.string.study_deck_line,deck.count):deck.parent(),null,()->{if(!busy)openDeck(deck,0);});
        card.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(theme.dark?0x33FFFFFF:0x22155CCE),AppSheet.shape(IconShape.card(theme,tone),dp(24)),AppSheet.shape(0xFFFFFFFF,dp(24))));
        int[] waiting={deck.fresh,deck.learning,deck.repeat},colors={IconShape.BLUE,IconShape.ORANGE,IconShape.GREEN},names={R.string.study_count_new,R.string.study_count_learning,R.string.study_count_review};
        StringBuilder said=new StringBuilder(deck.name);
        for(int i=0;i<3;i++){
            if(waiting[i]==0)continue;
            TextView count=ui.text(java.text.NumberFormat.getIntegerInstance().format(waiting[i]),13,IconShape.glyph(theme,colors[i]));
            count.setTypeface(getResources().getFont(R.font.inter_medium));count.setGravity(Gravity.CENTER);count.setMinWidth(dp(28));ui.inset(count,8,4);
            count.setBackground(AppSheet.shape(IconShape.container(theme,colors[i]),dp(13)));
            LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(-2,-2);at.setMarginStart(dp(6));card.addView(count,at);
            said.append(", ").append(getString(names[i],waiting[i]));
        }
        card.setContentDescription(said);
        card.setOnLongClickListener(v->{if(!busy){selected=deck;deckFiles();}return true;});
        return card;
    }
    /** The places of Study; the one that is open is filled. */
    private void deckDock(String open){
        List<ToolDock.Item> steps=new ArrayList<>();
        steps.add(new ToolDock.Item(R.drawable.ic_type_book,getString(R.string.study_dock_decks),open.equals("decks"),()->{if(!busy)showDecks();}));
        if(open.equals("decks")){
            steps.add(step(R.drawable.ic_download,R.string.study_dock_import,this::chooseImport));
            if(!all.isEmpty())steps.add(step(R.drawable.ic_share,R.string.study_dock_files,()->saveAnki(all,getString(R.string.study_all_decks))));
        }
        steps.add(new ToolDock.Item(R.drawable.ic_storage_map,getString(R.string.study_dock_progress),open.equals("progress"),()->{if(!busy)showProgress();}));
        steps.add(new ToolDock.Item(R.drawable.ic_alarm,getString(R.string.study_dock_focus),open.equals("focus"),()->{if(!busy)showFocus();}));
        dock.show(open.equals("decks")?new ToolDock.Item(R.drawable.ic_new_folder,getString(R.string.study_dock_new),this::newDeck):null,steps);
    }
    private ToolDock.Item step(int icon,int label,Runnable action){return new ToolDock.Item(icon,getString(label),()->{if(!busy)action.run();});}
    private void openExtra(int title){
        reviewing=false;stopReading();selected=null;extra=true;cardQuery="";
        name.setText(title);operations.removeAllViews();body.removeAllViews();scroll.scrollTo(0,0);
    }
    private void showProgress(){
        openExtra(R.string.study_dock_progress);deckDock("progress");
        run("",()->{
            StudyExtras.Progress all=db.progress(System.currentTimeMillis());
            return ()->{if(extra)ui.add(body,StudyExtras.progress(this,theme,all),0);};
        });
    }
    private void showFocus(){
        openExtra(R.string.study_dock_focus);
        StudyExtras.Focus focus=new StudyExtras.Focus(this,theme,getSharedPreferences("ui",MODE_PRIVATE),this::showFocus);
        ui.add(body,focus,0);deckDock("focus");
        List<ToolDock.Item> steps=new ArrayList<>();
        steps.add(new ToolDock.Item(R.drawable.ic_type_book,getString(R.string.study_dock_decks),this::showDecks));
        steps.add(new ToolDock.Item(R.drawable.ic_alarm,getString(R.string.study_dock_focus),true,()->{}));
        steps.add(new ToolDock.Item(R.drawable.ic_storage_map,getString(R.string.study_dock_progress),this::showProgress));
        boolean running=focus.running();
        dock.show(new ToolDock.Item(running?R.drawable.ic_stop:R.drawable.ic_play,getString(running?R.string.study_dock_stop:R.string.study_dock_start),focus::toggle),steps);
    }
    private void quiz(){
        StudyStore.Deck deck=selected;
        run("",()->{
            List<StudyText.Card> cards=db.export(deck.id);
            return ()->{
                if(cards.size()<StudyExtras.QUIZ_CARDS){setStatus(getString(R.string.study_quiz_few));return;}
                stopReading();reviewing=true;revealed=false;dueCard=null;operations.removeAllViews();body.removeAllViews();
                name.setText(R.string.study_dock_quiz);dock.show(null,new ArrayList<>());
                ui.add(body,new StudyExtras.Quiz(this,theme,cards,()->openDeck(deck,0)),0);scroll.scrollTo(0,0);
            };
        });
    }
    /** Lists copied from anywhere become cards without making a file first. */
    private void pasteList(){
        StudyStore.Deck deck=selected;
        AppSheet sheet=new AppSheet(this,getString(R.string.study_dock_paste));
        EditText text=input(getString(R.string.study_paste_hint),"",StudyText.MAX_BYTES/4,true);
        text.setMinLines(6);text.setMaxLines(12);text.setGravity(Gravity.TOP|Gravity.START);text.setTextSize(16);
        text.setBackground(AppSheet.shape(theme.card,dp(24)));text.setPadding(dp(18),dp(16),dp(18),dp(16));
        sheet.content.addView(text,new LinearLayout.LayoutParams(-1,-2));
        sheet.action(getString(R.string.study_paste_do),true,false,()->{
            String lines=text.getText().toString();
            run("",()->{
                List<StudyText.Card> cards=StudyExtras.parse(lines);
                int added=cards.isEmpty()?0:db.importCards(deck.id,cards,System.currentTimeMillis()).newCards;
                WidgetToolsProvider.refreshStudy(getApplicationContext());
                return ()->{pendingNotice=getString(cards.isEmpty()?R.string.study_paste_none:R.string.study_added,added);openDeck(deck,0);};
            });
        });
        sheet.show();
    }
    private void openDeck(StudyStore.Deck deck,int start){
        stopReading();
        lastAnswer=null;
        if(selected==null||selected.id!=deck.id)cardQuery="";
        selected=deck;offset=start;reviewing=false;revealed=false;dueCard=null;answers.removeAllViews();answers.setVisibility(View.GONE);
        final String search=cardQuery;
        StudyCardFilter filter=StudyCardFilter.of(search);
        name.setText(deck.title());operations.removeAllViews();body.removeAllViews();
        if(draftExcerpt!=null)op(StudyActivity.this.getString(R.string.study_make_card_from_excerpt),()->edit(null,draftExcerpt));
        extra=false;
        List<ToolDock.Item> steps=new ArrayList<>();
        steps.add(step(R.drawable.ic_rename,R.string.study_dock_add,()->edit(null)));
        steps.add(step(R.drawable.ic_paste,R.string.study_dock_paste,this::pasteList));
        steps.add(step(R.drawable.ic_help_center,R.string.study_dock_quiz,this::quiz));
        steps.add(new ToolDock.Item(R.drawable.ic_search,getString(R.string.study_dock_find),!filter.isEmpty(),()->{if(!busy){if(cardQuery.isEmpty())findCards();else clearSearch();}}));
        steps.add(step(R.drawable.ic_options,R.string.study_dock_deck,this::deckFiles));
        dock.show(step(R.drawable.ic_play,R.string.study_dock_review,this::review),steps);
        if(!filter.isEmpty()){
            TextView active=ui.text(StudyActivity.this.getString(R.string.study_showing_cards_containing, search),14,theme.muted);
            active.setMaxLines(2);active.setEllipsize(android.text.TextUtils.TruncateAt.END);
            ui.add(operations,active,6);
        }
        run(filter.isEmpty()?StudyActivity.this.getString(R.string.study_ui_opening_cards):StudyActivity.this.getString(R.string.study_ui_finding_cards),()->{
            List<StudyStore.Card> cards=db.cardsMatching(deck.id,start,filter);
            if(cards.isEmpty()&&start>0)return ()->openDeck(deck,Math.max(0,start-StudyStore.LIST_LIMIT));
            return ()->{
                if(cards.isEmpty())ui.add(body,ui.hero(filter.isEmpty()?R.drawable.ic_rename:R.drawable.ic_search,
                        ui.title(getString(filter.isEmpty()?R.string.study_no_cards_yet_in_this_deck:R.string.study_no_matching_cards),20),ui.text("",14,theme.muted)),20);
                for(int i=0;i<Math.min(cards.size(),StudyStore.LIST_LIMIT);i++){
                    StudyStore.Card card=cards.get(i);
                    LinearLayout row=ui.row(IconShape.toned(this,theme,card.asleep?R.drawable.ic_pause:R.drawable.ic_type_text,card.asleep?IconShape.SLATE:deck.tone(),44),line(card.text.front),line(StudyKind.fresh(card.text.front,card.text.back)),
                            card.asleep||card.memory.phase!=StudyMemory.REVIEW?null:StudyExtras.until(card.due),()->edit(card));
                    if(card.asleep)row.setAlpha(.6f);
                    row.setOnLongClickListener(v->{if(!busy)cardMenu(card);return true;});
                    row.setContentDescription(StudyActivity.this.getString(R.string.study_edit_card, card.text.front));
                    ui.add(body,row,6);
                }
                if(start>0||cards.size()>StudyStore.LIST_LIMIT){
                    LinearLayout pages=ui.row();
                    Button previous=button(filter.isEmpty()?StudyActivity.this.getString(R.string.study_previous_cards):StudyActivity.this.getString(R.string.study_previous_matches),()->openDeck(deck,Math.max(0,start-StudyStore.LIST_LIMIT)));
                    Button next=button(filter.isEmpty()?StudyActivity.this.getString(R.string.study_next_cards):StudyActivity.this.getString(R.string.study_more_matches),()->openDeck(deck,start+StudyStore.LIST_LIMIT));
                    previous.setEnabled(start>0);next.setEnabled(cards.size()>StudyStore.LIST_LIMIT);
                    pages.addView(previous,new LinearLayout.LayoutParams(0,dp(48),1));pages.addView(next,new LinearLayout.LayoutParams(0,dp(48),1));
                    body.addView(pages);
                }
                scroll.scrollTo(0,0);
            };
        },issue->ui.add(body,button(filter.isEmpty()?StudyActivity.this.getString(R.string.study_retry_loading_cards):StudyActivity.this.getString(R.string.study_retry_card_search),()->openDeck(deck,start)),10));
    }
    private void findCards(){
        if(busy||selected==null||findDialog!=null)return;
        LinearLayout body=column();body.setPadding(dp(20),dp(8),dp(20),dp(4));
        ui.add(body,ui.text(StudyActivity.this.getString(R.string.study_search_both_sides_in_this_deck_it_doesn),14,theme.muted),0);
        EditText query=input(StudyActivity.this.getString(R.string.study_words_to_find),cardQuery,StudyCardFilter.MAX_QUERY,false);
        query.setMinHeight(dp(48));query.setImeOptions(query.getImeOptions()|EditorInfo.IME_ACTION_SEARCH);
        ui.add(body,query,4);
        AlertDialog dialog=new AnythingDialog(this).setTitle(StudyActivity.this.getString(R.string.study_find_cards)).setView(body)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_find),null).create();
        findDialog=dialog;dialog.setOnDismissListener(ignored->{if(findDialog==dialog)findDialog=null;});
        dialog.show();query.requestFocus();query.setSelection(query.getText().length());
        Runnable search=()->{
            String value=query.getText().toString().trim();
            if(value.isEmpty()&&cardQuery.isEmpty()){query.setError(StudyActivity.this.getString(R.string.study_enter_words_to_find));return;}
            dialog.dismiss();cardQuery=value;openDeck(selected,0);
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->search.run());
        query.setOnEditorActionListener((view,action,event)->{if(action!=EditorInfo.IME_ACTION_SEARCH)return false;search.run();return true;});
    }
    private void clearSearch(){
        if(busy||selected==null)return;
        cardQuery="";openDeck(selected,0);
    }
    private static String line(String text){return text.replace('\n',' ');}
    private void cardMenu(StudyStore.Card card){
        StudyStore.Deck deck=selected;int page=offset;
        AppSheet menu=new AppSheet(this,line(card.text.front));
        ui.add(menu.content,ui.row(R.drawable.ic_rename,getString(R.string.study_edit_card_2),null,()->{menu.dismiss();edit(card);}),0);
        ui.add(menu.content,ui.row(card.asleep?R.drawable.ic_play:R.drawable.ic_pause,getString(card.asleep?R.string.study_wake_card:R.string.study_rest_card),null,()->{
            menu.dismiss();run("",()->{db.sleep(card,!card.asleep);WidgetToolsProvider.refreshStudy(getApplicationContext());return ()->openDeck(deck,page);});}),6);
        ui.add(menu.content,ui.row(R.drawable.ic_delete,getString(R.string.study_delete_card),null,()->{
            menu.dismiss();run("",()->{db.deleteCard(card);WidgetToolsProvider.refreshStudy(getApplicationContext());return ()->openDeck(deck,page);});}),6);
        menu.show();
    }
    private void deckFiles(){
        StudyStore.Deck deck=selected;
        AppSheet menu=new AppSheet(this,deck.title());
        LinearLayout colors=ui.row();colors.setGravity(Gravity.CENTER);
        for(int tone:StudyStore.TONES){
            android.widget.ImageButton dot=new android.widget.ImageButton(this);
            dot.setBackground(IconShape.toned(this,theme,tone==deck.tone()?R.drawable.ic_check:0,tone,34));dot.setActivated(tone==deck.tone());

            dot.setContentDescription(getString(R.string.study_deck_color));
            dot.setOnClickListener(v->{menu.dismiss();run("",()->{db.style(deck.id,tone,deck.perDay,deck.goal);StudyStore.Deck now=db.deck(deck.id,System.currentTimeMillis());return ()->{if(now!=null)openDeck(now,0);};});});
            LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(0,dp(44),1);colors.addView(dot,at);
        }
        ui.add(menu.content,colors,0);
        int[] pace={deck.perDay},goal={(int)Math.round(deck.goal*100)};
        TextView paceName=ui.text("",14,theme.ink),goalName=ui.text("",14,theme.ink);
        Runnable say=()->{paceName.setText(getString(R.string.study_new_a_day,pace[0]));goalName.setText(getString(R.string.study_goal,goal[0]));};
        int[] steps={0,5,10,15,20,30,40,50,75,100,150,200,9999};
        int now=0;while(now<steps.length-1&&steps[now]<pace[0])now++;
        Controls.Slider daily=new Controls.Slider(this),aim=new Controls.Slider(this);
        daily.setMax(steps.length-1);daily.setProgress(now);aim.setMax(27);aim.setProgress(goal[0]-70);
        daily.setContentDescription(getString(R.string.study_new_a_day,pace[0]));aim.setContentDescription(getString(R.string.study_goal,goal[0]));
        android.widget.SeekBar.OnSeekBarChangeListener moved=new android.widget.SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(android.widget.SeekBar bar,int value,boolean user){if(!user)return;if(bar==daily)pace[0]=steps[value];else goal[0]=70+value;say.run();}
            @Override public void onStartTrackingTouch(android.widget.SeekBar bar){}
            @Override public void onStopTrackingTouch(android.widget.SeekBar bar){}
        };
        daily.setOnSeekBarChangeListener(moved);aim.setOnSeekBarChangeListener(moved);say.run();
        ui.add(menu.content,paceName,16);menu.content.addView(daily,new LinearLayout.LayoutParams(-1,dp(44)));
        ui.add(menu.content,goalName,8);menu.content.addView(aim,new LinearLayout.LayoutParams(-1,dp(44)));
        menu.setOnDismissListener(gone->{
            if(closed||pace[0]==deck.perDay&&goal[0]==Math.round(deck.goal*100))return;
            worker.submit(()->{db.style(deck.id,deck.tone,pace[0],goal[0]/100d);WidgetToolsProvider.refreshStudy(getApplicationContext());});
        });
        ui.add(menu.content,ui.row(R.drawable.ic_rename,getString(R.string.study_rename_deck),null,()->{menu.dismiss();nameDeck(deck);}),12);
        ui.add(menu.content,ui.row(R.drawable.ic_share,getString(R.string.study_save_anki),getString(R.string.study_save_anki_detail),()->{menu.dismiss();saveAnki(java.util.Collections.singletonList(deck),deck.name.replace("::"," "));}),6);
        ui.add(menu.content,ui.row(R.drawable.ic_type_sheet,getString(R.string.study_save_text_copy),null,()->{menu.dismiss();export();}),6);
        ui.add(menu.content,ui.row(R.drawable.ic_delete,getString(R.string.study_delete_deck),null,()->{
            menu.dismiss();
            AppSheet sure=new AppSheet(this,getString(R.string.study_delete_deck)+"?");
            sure.content.addView(sure.text(deck.name+"\n"+getString(R.string.study_delete_deck_note),15,theme.muted));
            sure.action(getString(R.string.study_cancel),false,false,null);
            sure.action(getString(R.string.menu_delete),true,true,()->run("",()->{
                db.deleteDeck(deck.id);reviewPosition.clearIfDeck(deck.id);WidgetToolsProvider.refreshStudy(getApplicationContext());
                AnkiPackage.tidy(getApplicationContext(),db);
                return this::showDecks;
            }));
            sure.show();
        }),6);
        menu.show();
    }
    private void saveAnki(List<StudyStore.Deck> decks,String title){
        if(!ToolOutput.available(this)){setStatus(getString(R.string.study_needs_files));return;}
        List<StudyStore.Deck> chosen=new ArrayList<>(decks);
        run(getString(R.string.pdf_saving),()->{
            java.io.File file=ToolOutput.save(this,title,".apkg",output->AnkiPackage.write(getApplicationContext(),db,chosen,true,output));
            return ()->{operations.removeAllViews();ui.add(operations,ToolOutput.card(this,theme,file),0);scroll.scrollTo(0,0);TouchFeedback.play(dock,TouchFeedback.Cue.DONE);};
        });
    }
    /** A finished file is offered as a card at the top, where it can be opened or found. */
    private void keep(StudyStore.Deck deck,String extension,java.util.concurrent.Callable<byte[]> make){
        run(getString(R.string.pdf_saving),()->{
            byte[] bytes=make.call();
            java.io.File file=ToolOutput.save(this,deck.name,extension,output->output.write(bytes));
            return ()->{operations.removeAllViews();ui.add(operations,ToolOutput.card(this,theme,file),0);scroll.scrollTo(0,0);TouchFeedback.play(dock,TouchFeedback.Cue.DONE);};
        });
    }
    private void newDeck(){nameDeck(null);}
    private void nameDeck(StudyStore.Deck renamed){
        if(busy)return;
        EditText title=input(StudyActivity.this.getString(R.string.study_deck_name),renamed==null?"":renamed.name,72,false);
        AlertDialog dialog=new AnythingDialog(this).setTitle(getString(renamed==null?R.string.study_new_deck:R.string.study_rename_deck)).setView(title)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(getString(renamed==null?R.string.study_create:R.string.study_save),null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=title.getText().toString().trim();
            if(value.isEmpty()){title.setError(StudyActivity.this.getString(R.string.study_enter_a_deck_name));return;}
            v.setEnabled(false);
            run(StudyActivity.this.getString(R.string.study_ui_creating_the_deck),()->{
                if(renamed!=null){db.renameDeck(renamed.id,value);return ()->{dialog.dismiss();openDeck(new StudyStore.Deck(renamed.id,value,renamed.count,renamed.due),0);};}
                long id=db.createDeck(value);
                return ()->{dialog.dismiss();openDeck(new StudyStore.Deck(id,value,0,0),0);};
            },issue->{v.setEnabled(true);title.setError(issue);});
        }));
        dialog.show();title.requestFocus();
    }
    private void edit(StudyStore.Card existing){edit(existing,null);}
    private void edit(StudyStore.Card existing,String excerpt){
        if(busy||selected==null)return;
        if(existing!=null&&existing.note>0){
            run("",()->{StudyStore.Note note=db.note(existing.note);return ()->edit(existing,excerpt,note);});return;
        }
        edit(existing,excerpt,null);
    }
    /** Every field of the card, with formatting when the editor can show all of it, otherwise as its HTML. */
    private void edit(StudyStore.Card existing,String excerpt,StudyStore.Note note){
        StudyStore.Deck deck=selected;int page=offset;
        String shelfName=note==null||note.media.isEmpty()?"mine":note.media;
        java.io.File shelf=new java.io.File(AnkiPackage.mediaRoot(this),shelfName);
        LinearLayout section=column();section.setPadding(dp(12),0,dp(12),0);
        List<EditText> fields=new ArrayList<>();List<String> original=new ArrayList<>();List<Boolean> raw=new ArrayList<>();
        int count=note==null?2:note.kind.fields.size();
        for(int i=0;i<count;i++){
            String label=note==null?getString(i==0?R.string.study_front:R.string.study_back):note.kind.fields.get(i);
            String html=note==null?null:i<note.fields.size()?note.fields.get(i):"";
            CharSequence shown=note==null?existing==null?i==1&&excerpt!=null?excerpt:"":i==0?existing.text.front:existing.text.back:StudyFace.open(this,html,shelf);
            raw.add(shown==null);original.add(html);
            EditText field=input(label,"",note==null?StudyText.MAX_FIELD:100_000,true);
            field.setText(shown==null?html:shown,TextView.BufferType.EDITABLE);
            if(count>2){TextView name=ui.text(label,12,theme.muted);ui.add(section,name,8);}
            if(excerpt!=null)field.setSaveEnabled(false);
            fields.add(field);section.addView(field,new LinearLayout.LayoutParams(-1,-2));
        }
        EditText front=fields.get(0),backText=fields.get(Math.min(1,count-1));
        EditText tags=note==null?null:input(getString(R.string.study_tags),note.tags,500,false);
        if(tags!=null)section.addView(tags);
        section.addView(formatBar(fields,raw,shelf),0);
        ScrollView editScroll=new ScrollView(this);editScroll.addView(section);
        AlertDialog dialog=new AnythingDialog(this).setTitle(existing==null?StudyActivity.this.getString(R.string.study_add_card):StudyActivity.this.getString(R.string.study_edit_card_2)).setView(editScroll)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_save),null)
                .setNeutralButton(existing==null?null:getString(R.string.study_delete_card),existing==null?null:(d,w)->run("",()->{
                    db.deleteCard(existing);WidgetToolsProvider.refreshStudy(getApplicationContext());return ()->openDeck(deck,page);
                })).create();
        dialog.setOnShowListener(ignored->{
            if(dictateEditor!=null)dictateEditor.close();
            StudyVoiceEditor voice=StudyVoiceEditor.attachIfEnabled(this,dialog,section,front,backText,theme,
                    ()->!busy&&!BackgroundMediaService.isActive()&&(readAloud==null||!readAloud.active()));
            dictateEditor=voice;
            dialog.setOnDismissListener(closedDialog->{
                if(voice!=null)voice.close();
                if(dictateEditor==voice)dictateEditor=null;
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                List<String> now=new ArrayList<>();boolean rich=note!=null;
                for(int i=0;i<fields.size();i++){
                    Editable text=fields.get(i).getText();
                    CharSequence opened=raw.get(i)?original.get(i):original.get(i)==null?null:StudyFace.open(this,original.get(i),shelf);
                    String html=raw.get(i)?text.toString():StudyFace.close(text);
                    // A field that was not touched keeps its exact source.
                    now.add(opened!=null&&(raw.get(i)?opened.toString().equals(html):html.equals(StudyFace.close((android.text.Spanned)opened)))?original.get(i):html);
                    rich|=StudyFace.formatted(text);
                }
                rich|=!dev.fastsearch.core.AnkiTemplate.numbers(front.getText().toString()).isEmpty();
                StudyText.Card card=null;
                if(!rich)try{card=new StudyText.Card(front.getText().toString(),backText.getText().toString());}
                catch(IOException invalid){backText.setError(FailureText.display(StudyActivity.this, invalid.getMessage()));return;}
                boolean plain=!rich;StudyText.Card words=card;String tag=tags==null?"":tags.getText().toString().trim();
                v.setEnabled(false);
                if(voice!=null)voice.setSubmitting(true);
                run(StudyActivity.this.getString(R.string.study_ui_saving_the_card),()->{
                    if(plain)db.save(deck.id,existing,words,System.currentTimeMillis());
                    else db.saveNote(deck,existing,now,tag,shelfName,System.currentTimeMillis());
                    WidgetToolsProvider.refreshStudy(getApplicationContext());
                    return ()->{if(excerpt!=null)draftExcerpt=null;dialog.dismiss();openDeck(deck,page);};
                },issue->{v.setEnabled(true);if(voice!=null)voice.setSubmitting(false);backText.setError(issue);});
            });
        });
        dialog.show();
    }
    /** Bold, italic, underline, colour, a picture, and a blank to fill in, for the field that is being edited. */
    private View formatBar(List<EditText> fields,List<Boolean> raw,java.io.File shelf){
        LinearLayout bar=ui.row();
        EditText[] at={fields.get(0)};
        for(EditText field:fields)field.setOnFocusChangeListener((v,has)->{if(has)at[0]=field;});
        java.util.function.BiConsumer<Object,String> put=(style,tag)->{
            EditText field=at[0];int from=Math.min(field.getSelectionStart(),field.getSelectionEnd()),to=Math.max(field.getSelectionStart(),field.getSelectionEnd());
            if(from<0)return;
            if(from==to){// Without a selection the word under the cursor is meant.
                CharSequence text=field.getText();
                while(from>0&&Character.isLetterOrDigit(text.charAt(from-1)))from--;
                while(to<text.length()&&Character.isLetterOrDigit(text.charAt(to)))to++;
            }
            if(raw.get(fields.indexOf(field))){
                String[] around=tag.split("\\|");field.getText().insert(to,around[1]);field.getText().insert(from,around[0]);
            }else StudyFace.mark(field.getText(),from,to,style);
        };
        bar.addView(tool(R.drawable.ic_bold,R.string.notes_bold,()->put.accept(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),"<b>|</b>")));
        bar.addView(tool(R.drawable.ic_italic,R.string.notes_italic,()->put.accept(new android.text.style.StyleSpan(android.graphics.Typeface.ITALIC),"<i>|</i>")));
        bar.addView(tool(R.drawable.ic_underline,R.string.study_underline,()->put.accept(new android.text.style.UnderlineSpan(),"<u>|</u>")));
        bar.addView(tool(R.drawable.ic_palette,R.string.study_text_color,()->{
            AppSheet sheet=new AppSheet(this,getString(R.string.study_text_color));LinearLayout line=ui.row();
            int[] inks={0xFFE5484D,0xFFE8720C,0xFF30A46C,0xFF4C7DF0,0xFF8E4EC6,0xFFD6409F,0};
            for(int ink:inks){
                android.widget.ImageButton dot=new android.widget.ImageButton(this);
                dot.setBackground(new android.graphics.drawable.InsetDrawable(AppSheet.shape(ink==0?theme.container:ink,dp(14)),dp(4)));
                if(ink==0){dot.setImageResource(R.drawable.ic_close);dot.setImageTintList(android.content.res.ColorStateList.valueOf(theme.ink));}
                dot.setContentDescription(ink==0?getString(R.string.study_no_color):String.format(java.util.Locale.ROOT,"#%06X",ink&0xFFFFFF));IconShape.springy(dot);
                dot.setOnClickListener(v->{sheet.dismiss();put.accept(new android.text.style.ForegroundColorSpan(ink),"<span style=\"color: "+String.format(java.util.Locale.ROOT,"#%06x",ink&0xFFFFFF)+";\">|</span>");});
                line.addView(dot,new LinearLayout.LayoutParams(0,dp(48),1));
            }
            sheet.content.addView(line);sheet.show();
        }));
        bar.addView(tool(R.drawable.ic_blank,R.string.study_blank,()->{
            EditText field=at[0];int from=Math.min(field.getSelectionStart(),field.getSelectionEnd()),to=Math.max(field.getSelectionStart(),field.getSelectionEnd());
            if(from<0)return;
            if(from==to){
                // Nothing chosen: the word at the cursor becomes the blank.
                CharSequence all=field.getText();
                while(from>0&&Character.isLetterOrDigit(all.charAt(from-1)))from--;
                while(to<all.length()&&Character.isLetterOrDigit(all.charAt(to)))to++;
                if(from==to){android.widget.Toast.makeText(this,R.string.study_blank_pick,android.widget.Toast.LENGTH_SHORT).show();return;}
            }
            java.util.TreeSet<Integer> used=dev.fastsearch.core.AnkiTemplate.numbers(field.getText().toString());int next=used.isEmpty()?1:used.last()+1;
            field.getText().insert(to,"}}");field.getText().insert(from,"{{c"+next+"::");
        }));
        bar.addView(tool(R.drawable.ic_photo,R.string.study_picture,()->{
            EditText field=at[0];
            pictureChosen=file->run("",()->{
                String name="anything-"+Long.toString(System.currentTimeMillis(),36)+"."+ToolInputPicker.fileExtension(file.name);
                if(!shelf.isDirectory()&&!shelf.mkdirs())throw new IOException("There is no space for the pictures and sounds of this deck.");
                android.os.ParcelFileDescriptor descriptor=file.open();
                try(java.io.InputStream in=new android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)){java.nio.file.Files.copy(in,new java.io.File(shelf,name).toPath());}
                return ()->{
                    int place=Math.max(0,field.getSelectionEnd());
                    if(raw.get(fields.indexOf(field))){field.getText().insert(place,"<img src=\""+name+"\">");return;}
                    StudyFace.Picture picture=StudyFace.picture(this,shelf,name);
                    if(picture==null)return;
                    field.getText().insert(place,"\ufffc");field.getText().setSpan(picture,place,place+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                };
            });
            startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.PHOTOS,1,null),PICTURE);
        }));
        return bar;
    }
    private View tool(int icon,int label,Runnable action){
        android.widget.ImageButton button=ui.icon(icon,getString(label),action);IconShape.tonal(button,theme,icon);button.setFocusableInTouchMode(false);
        LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(0,dp(44),1);button.setLayoutParams(at);button.setPadding(0,dp(12),0,dp(12));return button;
    }
    private void review(){
        review(selected,true);
    }
    private void review(StudyStore.Deck deck,boolean restore){
        review(deck,restore,null,null);
    }
    private void review(StudyStore.Deck deck,boolean restore,StudyReviewPosition preferred,String notice){
        if(busy||deck==null)return;
        if(selected==null||selected.id!=deck.id){offset=0;cardQuery="";lastAnswer=null;}
        selected=deck;
        reviewing=true;revealed=false;dueCard=null;
        name.setText(deck.title());
        // The card on the screen stays until the next one is there, so nothing flashes in between.
        run("",()->{
            long now=System.currentTimeMillis();
            StudyReviewPosition marker=preferred!=null?preferred:restore?reviewPosition.read():null;
            StudyStore.Card saved=marker!=null&&marker.deck==deck.id?db.resumeDue(marker,now):null;
            StudyStore.Card card=saved!=null?saved:db.next(deck.id,now);
            boolean answerVisible=saved!=null&&marker.revealed;
            boolean positionSaved=true;
            if(card==null)reviewPosition.clearIfDeck(deck.id);
            else positionSaved=saveReviewPosition(card,answerVisible);
            final boolean persisted=positionSaved;
            StudyStore.Deck fresh=db.deck(deck.id,now);
            StudyStore.Note note=card!=null&&card.note>0?db.note(card.note):null;
            return ()->{
                if(fresh!=null)selected=fresh;
                dueCard=card;dueNote=note;revealed=answerVisible;reviewScreen();
                if(!persisted)setStatus(notice==null?StudyActivity.this.getString(R.string.study_couldn_t_save_your_review_position_your_grades)
                        :StudyActivity.this.getString(R.string.study_couldn_t_save_your_review_position, notice));
                else if(notice!=null)setStatus(notice);
            };
        },issue->ui.add(body,button(StudyActivity.this.getString(R.string.study_retry_loading_review),this::review),10));
    }
    private boolean saveReviewPosition(StudyStore.Card card,boolean answerVisible){
        return reviewPosition.save(new StudyReviewPosition(card.deck,card.id,card.revision,answerVisible));
    }
    private void revealAnswer(){
        if(busy||revealed||dueCard==null)return;
        StudyStore.Card card=dueCard;
        run(StudyActivity.this.getString(R.string.study_ui_opening_the_answer),()->{
            if(db.resumeDue(new StudyReviewPosition(card.deck,card.id,card.revision,false),
                    System.currentTimeMillis())==null)return ()->review(selected,false);
            boolean saved=saveReviewPosition(card,true);
            return ()->{
                revealed=true;reviewScreen();
                if(!saved)setStatus(StudyActivity.this.getString(R.string.study_couldn_t_save_your_review_position_your_grades));
            };
        });
    }
    private void reviewScreen(){
        stopReading();
        operations.removeAllViews();body.removeAllViews();answers.removeAllViews();answers.setVisibility(View.GONE);
        List<ToolDock.Item> steps=new ArrayList<>();
        if(lastAnswer!=null)steps.add(step(R.drawable.ic_history,R.string.study_dock_undo,this::undoLastAnswer));
        if(dueCard==null){
            dock.show(step(R.drawable.ic_type_book,R.string.study_back_to_cards,()->openDeck(selected,offset)),steps);
            ui.add(body,ui.hero(R.drawable.ic_check,ui.title(getString(R.string.study_you_re_caught_up_for_now),22),ui.text("",14,theme.muted)),24);return;
        }
        String shown=revealed?dueCard.text.back:dueCard.text.front;
        steps.add(step(R.drawable.ic_volume,R.string.study_dock_read,()->readSide(shown)));
        steps.add(step(R.drawable.ic_rename,R.string.study_edit_card_2,()->{StudyStore.Card card=dueCard;edit(card);}));
        dock.show(revealed?null:new ToolDock.Item(R.drawable.ic_swap,getString(R.string.study_show_answer),this::revealAnswer),steps);
        LinearLayout left=ui.row();left.setGravity(Gravity.CENTER);
        int[] waiting={selected.fresh,selected.learning,selected.repeat},colors={IconShape.BLUE,IconShape.ORANGE,IconShape.GREEN},names={R.string.study_count_new,R.string.study_count_learning,R.string.study_count_review};
        int now=dueCard.memory.phase==StudyMemory.NEW?0:dueCard.memory.phase==StudyMemory.REVIEW?2:1;
        for(int i=0;i<3;i++){
            TextView count=ui.text(java.text.NumberFormat.getIntegerInstance().format(waiting[i]),14,i==now?IconShape.onSolid(theme,colors[i]):IconShape.glyph(theme,colors[i]));
            count.setTypeface(getResources().getFont(R.font.inter_medium));count.setGravity(Gravity.CENTER);count.setMinWidth(dp(48));ui.inset(count,12,5);
            count.setBackground(AppSheet.shape(i==now?IconShape.solid(theme,colors[i]):IconShape.container(theme,colors[i]),dp(14)));count.setContentDescription(getString(names[i],waiting[i]));
            LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(-2,-2);at.setMarginStart(dp(4));at.setMarginEnd(dp(4));left.addView(count,at);
        }
        ui.add(body,left,0);
        // The four answers have to fit under the card on a short, wide screen as well.
        int tall=dp(revealed?Math.min(300,Math.max(150,getResources().getConfiguration().screenHeightDp-336)):300);
        LinearLayout face=ui.column();face.setGravity(Gravity.CENTER);face.setMinimumHeight(tall);ui.inset(face,24,28);
        face.setBackground(AppSheet.shape(IconShape.card(theme,selected.tone()),dp(36)));
        if(dueNote!=null)try{
            StudyFace side=new StudyFace(this,theme,revealed?null:this::revealAnswer);
            String question=dueNote.kind.question(dueNote.fields,dueNote.tags,selected.name,dueCard.ord);
            side.show(dueNote,dueCard.ord,revealed?dueNote.kind.answer(dueNote.fields,dueNote.tags,selected.name,dueCard.ord,StudyHtml.SOUND.matcher(question).replaceAll("")):question,true);
            side.setMinimumHeight(tall);side.least(Math.round(tall/getResources().getDisplayMetrics().density));face.setPadding(0,0,0,0);face.setClipToOutline(true);face.addView(side,new LinearLayout.LayoutParams(-1,-2));
        }catch(RuntimeException noWebView){face.removeAllViews();}
        if(face.getChildCount()==0){
            if(revealed){
                TextView asked=text(dueCard.text.front,15,theme.muted);asked.setGravity(Gravity.CENTER);ui.add(face,asked,0);
            }
            TextView content=ui.title(shown,shown.length()<60?30:20);content.setGravity(Gravity.CENTER);content.setTextIsSelectable(revealed&&!UiTheme.television(this));ui.add(face,content,8);
        }
        ui.add(body,face,12);
        if(!revealed){
            face.setFocusable(true);face.setContentDescription(shown+". "+getString(R.string.study_show_answer));face.setOnClickListener(v->revealAnswer());IconShape.springy(face);
            if(!face.isInTouchMode())face.requestFocus();
            return;
        }
        if(android.animation.ValueAnimator.areAnimatorsEnabled()&&turned!=dueCard){
            face.setCameraDistance(9000*getResources().getDisplayMetrics().density);face.setRotationY(-80);
            face.animate().rotationY(0).setDuration(320).setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        }
        turned=dueCard;
        StudySchedule.Choice[] grades=StudySchedule.Choice.values();
        int[] labels={R.string.study_again,R.string.study_hard,R.string.study_good,R.string.study_easy},tones={IconShape.RED,IconShape.AMBER,IconShape.GREEN,IconShape.BLUE};
        LinearLayout line=answers;line.setVisibility(View.VISIBLE);
        StudyMemory.Next[] after=StudyStore.choices(dueCard,selected.goal,System.currentTimeMillis());
        for(int i=0;i<grades.length;i++){
            StudySchedule.Choice grade=grades[i];
            Button answer=button(getString(labels[i])+"\n"+after[i].interval(),()->grade(grade));
            answer.setBackground(AppSheet.shape(IconShape.container(theme,tones[i]),dp(24)));
            answer.setTextColor(IconShape.glyph(theme,tones[i]));answer.setMinHeight(dp(64));answer.setPadding(dp(2),dp(8),dp(2),dp(8));
            ui.weight(line,answer);
            if(grade==StudySchedule.Choice.GOOD&&!body.isInTouchMode())answer.post(answer::requestFocus);
        }
        scroll.scrollTo(0,0);
    }
    private StudyStore.Card turned;
    private StudyStore.Note dueNote;
    /** A keyboard or remote answers with 1 to 4; space shows the answer and then means Good. */
    @Override public boolean onKeyDown(int code,android.view.KeyEvent event){
        if(reviewing&&dueCard!=null&&!busy&&event.getRepeatCount()==0){
            int grade=code>=android.view.KeyEvent.KEYCODE_1&&code<=android.view.KeyEvent.KEYCODE_4?code-android.view.KeyEvent.KEYCODE_1
                    :code==android.view.KeyEvent.KEYCODE_SPACE||code==android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE?2:-1;
            if(grade>=0){if(revealed)grade(StudySchedule.Choice.values()[grade]);else revealAnswer();return true;}
        }
        return super.onKeyDown(code,event);
    }
    private void readSide(String visibleFace){
            if(!reviewing)return;
            if(readAloud.active()){readAloud.stop();return;}
            StudyStore.Card expected=dueCard;
            boolean front=!revealed;
            new AnythingDialog(this).setTitle(StudyActivity.this.getString(R.string.study_read_aloud_using_an_installed_voice))
                    .setItems(new String[]{StudyActivity.this.getString(R.string.study_english),StudyActivity.this.getString(R.string.study_bengali)},(dialog,index)->{
                        java.util.Locale language=java.util.Locale.forLanguageTag(index==0?"en-US":"bn-BD");
                        int request=voiceEpoch;
                        body.postDelayed(()->{
                            if(request==voiceEpoch&&!busy&&!closed&&hasWindowFocus()&&reviewing&&dueCard==expected&&front!=revealed&&!isFinishing())
                                readAloud.play(visibleFace,language);
                        },150);
                    }).setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).show();
    }
    private void speechStatus(StudyReadAloud.Status what){
        switch(what){
            case STARTING:setStatus(StudyActivity.this.getString(R.string.study_opening_an_offline_voice));break;
            case SPEAKING:setStatus(StudyActivity.this.getString(R.string.study_reading_this_side));break;
            case NO_VOICE:setStatus(StudyActivity.this.getString(R.string.study_no_installed_offline_voice_for_that_language));break;
            case AUDIO_BUSY:setStatus(StudyActivity.this.getString(R.string.study_audio_is_busy_try_again_after_playback_stops));break;
            case TOO_LONG:setStatus(StudyActivity.this.getString(R.string.study_this_side_is_too_long_to_read_aloud));break;
            case EMPTY:setStatus(StudyActivity.this.getString(R.string.study_there_s_no_text_on_this_side));break;
            case NOT_AVAILABLE:setStatus(StudyActivity.this.getString(R.string.study_offline_reading_is_unavailable_on_this_device));break;
            default:if(reviewing&&!busy)setStatus("");break;
        }
    }
    private void stopReading(){pauseReading();if(answers!=null&&!reviewing){answers.removeAllViews();answers.setVisibility(View.GONE);}}
    private void pauseReading(){voiceEpoch++;if(readAloud!=null)readAloud.stop();}
    private void grade(StudySchedule.Choice choice){
        if(busy||!revealed||dueCard==null)return;
        stopReading();
        StudyStore.Card current=dueCard;double goal=selected.goal;
        run(StudyActivity.this.getString(R.string.study_ui_saving_this_review),()->{
            StudyStore.GradeReceipt saved=db.gradeForSession(current,choice,goal,System.currentTimeMillis());
            WidgetToolsProvider.refreshStudy(getApplicationContext());
            return ()->{lastAnswer=saved;review(selected,false);};
        });
    }
    private void undoLastAnswer(){
        if(busy||!reviewing||selected==null||lastAnswer==null||lastAnswer.deck!=selected.id)return;
        StudyStore.Deck deck=selected;
        StudyStore.GradeReceipt receipt=lastAnswer;
        stopReading();
        run(StudyActivity.this.getString(R.string.study_ui_undoing_the_last_answer),()->{
            try{
                StudyReviewPosition position=db.undoLastAnswer(receipt);
                WidgetToolsProvider.refreshStudy(getApplicationContext());
                return ()->{lastAnswer=null;review(deck,false,position,StudyActivity.this.getString(R.string.study_last_answer_undone));};
            }catch(StudyStore.UndoUnavailable changed){
                return ()->{lastAnswer=null;review(deck,true,null,FailureText.display(StudyActivity.this, changed.getMessage()));};
            }
        });
    }
    /** One place for every kind of deck: Anki packages, tables, lists and backups. Anything looks inside to see which it is. */
    private void chooseImport(){
        if(busy)return;
        try{startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.DECKS,1,startFolder,StudyFiles.pick(this,false,false)!=null),PICK_IMPORT);}
        catch(RuntimeException unavailable){setStatus(getString(R.string.study_couldn_t_open_anything_s_file_picker_try));}
    }
    private void importFile(ToolInputPicker.Selection input,Uri uri){
        StudyStore.Deck into=selected;
        run(getString(R.string.study_ui_checking_the_selected_file),()->{
            java.io.File copy=null;
            boolean handed=false;
            try{
                java.io.File file;String title;
                if(input!=null){input.open().close();file=new java.io.File(input.path);title=input.name;}
                else{
                    title="Anki";
                    try(android.database.Cursor row=getContentResolver().query(uri,new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)){if(row!=null&&row.moveToFirst()&&!row.isNull(0))title=row.getString(0);}
                    file=copy=java.io.File.createTempFile("deck-",".tmp",getCacheDir());
                    try(java.io.InputStream in=getContentResolver().openInputStream(uri)){
                        if(in==null)throw new IOException("Files could not read the selected card file.");
                        java.nio.file.Files.copy(in,file.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                byte[] start=new byte[2];
                try(java.io.InputStream in=new java.io.FileInputStream(file)){if(in.read(start)<2)throw new IOException("No cards found. Use two columns with a front and a back.");}
                String name=ToolOutput.base(title);
                if(start[0]=='P'&&start[1]=='K'){
                    AnkiPackage deck=new AnkiPackage(this,file);
                    handed=true;java.io.File remove=copy;
                    return ()->previewAnki(deck,name,remove);
                }
                if(title.toLowerCase(java.util.Locale.ROOT).endsWith(".studybak")){
                    if(file.length()>StudyBackup.MAX_BYTES)throw new IOException("The backup exceeds 16 MiB or could not be read.");
                    StudyBackup.Deck deck=StudyBackup.decode(java.nio.file.Files.readAllBytes(file.toPath()));
                    return ()->previewRestore(deck);
                }
                if(file.length()>StudyText.MAX_BYTES)throw new IOException("The source exceeds 16 MiB. Split it into smaller files.");
                StudyTable table=StudyTable.read(java.nio.file.Files.readAllBytes(file.toPath()));
                List<StudyStore.Deck> decks=db.decks(System.currentTimeMillis());
                return ()->previewTable(table,name,decks,into);
            }finally{if(copy!=null&&!handed)copy.delete();}
        });
    }
    private Controls.Toggle toggle(AppSheet sheet,int label,boolean on){
        Controls.Toggle toggle=new Controls.Toggle(this);toggle.setText(label);toggle.setTextColor(theme.ink);toggle.setTextSize(15);toggle.setChecked(on);toggle.setMinHeight(dp(52));
        toggle.setTypeface(getResources().getFont(R.font.inter));ui.add(sheet.content,toggle,10);return toggle;
    }
    private void previewAnki(AnkiPackage deck,String title,java.io.File copy){
        AppSheet sheet=new AppSheet(this,title);
        boolean[] going={false};
        java.text.NumberFormat number=java.text.NumberFormat.getIntegerInstance();
        ui.add(sheet.content,ui.text(getString(R.string.study_anki_found,number.format(deck.cards),number.format(deck.media)),14,theme.muted),0);
        int shown=0;
        for(AnkiPackage.Deck one:deck.decks.values()){
            if(shown==8){ui.add(sheet.content,ui.text(getString(R.string.study_anki_more,number.format(deck.decks.size()-shown)),14,theme.muted),8);break;}
            int cut=one.name.lastIndexOf("::");
            LinearLayout row=ui.row(IconShape.toned(this,theme,R.drawable.ic_type_book,StudyStore.TONES[shown%StudyStore.TONES.length],44),cut<0?one.name:one.name.substring(cut+2),getString(R.string.study_deck_line,one.cards),null,()->{});
            row.setClickable(false);row.setFocusable(false);ui.add(sheet.content,row,8);shown++;
        }
        Controls.Toggle progress=deck.seen==0?null:toggle(sheet,R.string.study_keep_progress,true);
        sheet.action(getString(R.string.study_cancel),false,false,null);
        sheet.action(getString(R.string.study_dock_import),true,false,()->{
            going[0]=true;boolean keep=progress!=null&&progress.isChecked();
            run(getString(R.string.study_ui_importing_cards_in_one_transaction),()->{
                AnkiPackage.Result result;
                try{result=deck.save(db,keep,System.currentTimeMillis());}
                finally{deck.close();if(copy!=null)copy.delete();}
                WidgetToolsProvider.refreshStudy(getApplicationContext());
                StudyStore.Deck only=deck.decks.size()==1&&result.deck>0?db.deck(result.deck,System.currentTimeMillis()):null;
                return ()->{
                    pendingNotice=result.skipped==0?getString(R.string.study_added,result.added):getString(R.string.study_added_skipped,result.added,result.skipped);
                    if(only!=null)openDeck(only,0);else showDecks();
                };
            });
        });
        sheet.setOnDismissListener(gone->{if(!going[0])worker.submit(()->{deck.close();if(copy!=null)copy.delete();});});
        sheet.show();
    }
    private void previewTable(StudyTable table,String title,List<StudyStore.Deck> decks,StudyStore.Deck into){
        AppSheet sheet=new AppSheet(this,title);
        ui.add(sheet.content,ui.text(getString(R.string.study_deck_line,table.rows.size()),14,theme.muted),0);
        for(int i=0;i<Math.min(3,table.rows.size());i++){
            LinearLayout row=ui.row(R.drawable.ic_type_text,line(StudyHtml.words(table.rows.get(i)[0])),line(StudyHtml.words(table.rows.get(i)[1])),()->{});
            row.setClickable(false);row.setFocusable(false);ui.add(sheet.content,row,8);
        }
        String fresh=table.deck==null?title:table.deck;
        if(fresh.length()>72)fresh=fresh.substring(0,72);
        String made=fresh;
        List<String> names=new ArrayList<>();names.add(getString(R.string.study_new_deck_named,made));int at=0;
        for(StudyStore.Deck deck:decks){names.add(deck.name);if(into!=null&&deck.id==into.id||into==null&&deck.name.equals(made))at=names.size()-1;}
        Controls.Picker target=new Controls.Picker(this);target.setAdapter(Controls.options(this,names.toArray(new String[0])));target.setSelection(at);
        target.setContentDescription(getString(R.string.study_dock_deck));ui.add(sheet.content,target,12);
        Controls.Toggle turn=toggle(sheet,R.string.study_swap_sides,false);
        sheet.action(getString(R.string.study_cancel),false,false,null);
        sheet.action(getString(R.string.study_dock_import),true,false,()->{
            int place=target.getSelectedItemPosition();boolean swap=turn.isChecked();
            run(getString(R.string.study_ui_importing_cards_in_one_transaction),()->{
                long deck=place<=0?db.deckNamed(db.getWritableDatabase(),made):decks.get(place-1).id;
                int added=db.importTable(deck,table,swap,System.currentTimeMillis());
                WidgetToolsProvider.refreshStudy(getApplicationContext());
                StudyStore.Deck open=db.deck(deck,System.currentTimeMillis());
                int skipped=table.rows.size()-added;
                return ()->{pendingNotice=skipped==0?getString(R.string.study_added,added):getString(R.string.study_added_skipped,added,skipped);if(open!=null)openDeck(open,0);else showDecks();};
            });
        });
        sheet.show();
    }
    private void export(){
        if(busy||selected==null)return;
        final long deck=selected.id;
        if(ToolOutput.available(this)){keep(selected,".tsv",()->StudyText.exportTsv(db.export(deck)));return;}
        new AnythingDialog(this).setTitle(StudyActivity.this.getString(R.string.study_save_card_text_copy))
                .setMessage(StudyActivity.this.getString(R.string.study_saves_front_and_back_as_a_new_tsv))
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_choose_location),(d,w)->run(StudyActivity.this.getString(R.string.study_ui_preparing_a_tsv_copy),()->{
                    byte[] text=StudyText.exportTsv(db.export(deck));
                    return ()->{pendingExport=text;startPicker(EXPORT);};
                })).show();
    }
    private void previewRestore(StudyBackup.Deck deck){
        LinearLayout preview=column();preview.setPadding(dp(16),0,dp(16),dp(8));
        preview.addView(text(deck.name,18,theme.ink));
        preview.addView(text(getResources().getQuantityString(R.plurals.study_cards_review_events, deck.cards.size(), deck.cards.size(), getResources().getQuantityString(R.plurals.study_events,deck.reviewCount(),deck.reviewCount())),15,theme.muted));
        preview.addView(text(StudyActivity.this.getString(R.string.study_restore_as_a_new_deck_copy_with_the),14,theme.ink));
        AlertDialog dialog=new AnythingDialog(this).setTitle(StudyActivity.this.getString(R.string.study_restore_as_new_deck)).setView(preview)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),(ignored,which)->setStatus(StudyActivity.this.getString(R.string.study_canceled_nothing_restored)))
                .setPositiveButton(StudyActivity.this.getString(R.string.study_restore_copy),(ignored,which)->run(StudyActivity.this.getString(R.string.study_ui_restoring_a_new_deck_in_one_transaction),()->{
                    StudyStore.Deck restored=db.restoreCopy(deck,System.currentTimeMillis());
                    if(restored.due>0)WidgetToolsProvider.refreshStudy(getApplicationContext());
                    return ()->{openDeck(restored,0);pendingNotice=getResources().getQuantityString(R.plurals.study_restored,restored.count,restored.count,getResources().getQuantityString(R.plurals.study_events,deck.reviewCount(),deck.reviewCount()));};
                })).create();
        dialog.setOnCancelListener(ignored->setStatus(StudyActivity.this.getString(R.string.study_canceled_nothing_restored)));
        dialog.show();
    }

    private void startPicker(int operation){
        Intent intent=StudyFiles.pick(this,operation==EXPORT,false);
        if(intent==null){pendingExport=null;setStatus(StudyActivity.this.getString(R.string.study_no_trusted_local_files_picker_is_available));return;}
        try{startActivityForResult(intent,operation);}
        catch(RuntimeException unavailable){pendingExport=null;setStatus(StudyActivity.this.getString(R.string.study_android_could_not_open_files));}
    }

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==PICK_IMPORT||request==PICTURE){
            java.util.function.Consumer<ToolInputPicker.Selection> picture=pictureChosen;pictureChosen=null;
            if(request==PICK_IMPORT&&ToolInputPicker.requestedAndroidFiles(outcome,result)){startPicker(IMPORT);return;}
            if(outcome!=RESULT_OK||result==null)return;
            try{
                List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,request==PICTURE?ToolInputPicker.Profile.PHOTOS:ToolInputPicker.Profile.DECKS,1);
                if(files.size()!=1)return;
                if(request==PICTURE){if(picture!=null)picture.accept(files.get(0));return;}
                startFolder=new java.io.File(files.get(0).path).getParent();
                importFile(files.get(0),null);
            }catch(IOException problem){setStatus(StudyActivity.this.getString(R.string.study_that_selection_could_not_be_verified_choose_the));}
            return;
        }
        Uri uri=result==null?null:result.getData();
        byte[] output=pendingExport;
        if(request==EXPORT)pendingExport=null;
        if(outcome!=RESULT_OK||uri==null)return;
        if(request==IMPORT)importFile(null,uri);
        else if(request==EXPORT){
            if(output==null){setStatus(StudyActivity.this.getString(R.string.study_the_draft_expired_no_data_written_files_may));return;}
            run(StudyActivity.this.getString(R.string.study_ui_saving_and_verifying_the_tsv_copy),()->{
                String saved=StudyFiles.publish(getApplicationContext(),uri,output,false);
                return ()->setStatus(StudyActivity.this.getString(R.string.study_saved_and_verified, saved));
            });
        }
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){navigateBack();}
    private android.window.OnBackInvokedCallback backCallback;
    @Override protected void onStart(){
        super.onStart();
        if(android.os.Build.VERSION.SDK_INT>=33){
            backCallback=this::navigateBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);
        }
    }
    @Override protected void onPause(){
        pauseReading();if(dictateEditor!=null)dictateEditor.abort();super.onPause();
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        // A language dialog briefly separates view focus; active speech stops when this window leaves focus.
        if(!focused)pauseReading();
    }
    @Override protected void onStop(){
        if(android.os.Build.VERSION.SDK_INT>=33&&backCallback!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);backCallback=null;
        }
        super.onStop();
    }
    private void navigateBack(){
        if(busy)return;
        if(extra){showDecks();return;}
        if(reviewing&&selected!=null){openDeck(selected,offset);return;}
        if(selected!=null){
            if(!cardQuery.isEmpty()){clearSearch();return;}
            showDecks();return;
        }
        finish();
    }
    @Override protected void onDestroy(){
        if(readAloud!=null){readAloud.close();readAloud=null;}
        if(dictateEditor!=null){dictateEditor.close();dictateEditor=null;}
        closed=true;pendingExport=null;
        if(findDialog!=null)findDialog.dismiss();
        // Cancel in-flight work cooperatively, then close on its owning worker; do not race SQLite.
        if(active!=null)active.cancel(true);
        worker.execute(db::close);worker.shutdown();super.onDestroy();
    }
    private java.util.concurrent.Future<?> active;
    private String pendingNotice;
    private interface Task {Runnable work()throws Exception;}
    private void run(String waiting,Task task){run(waiting,task,null);}
    private void run(String waiting,Task task,java.util.function.Consumer<String> problem){
        working(true,waiting);
        active=worker.submit(()->{
            Runnable answer;
            try{answer=task.work();}
            catch(Exception failure){
                String issue=failure instanceof IOException&&failure.getMessage()!=null?FailureText.display(StudyActivity.this, failure.getMessage()):
                        StudyActivity.this.getString(R.string.study_study_could_not_finish_that_action_no_replacement_or);
                answer=()->{setStatus(issue);if(problem!=null)problem.accept(issue);};
            }
            Runnable delivery=answer;
            runOnUiThread(()->{
                if(closed||isFinishing())return;
                working(false,pendingNotice==null?"":pendingNotice);pendingNotice=null;delivery.run();
            });
        });
    }
    private void working(boolean value,String message){
        busy=value;setStatus(message);back.setEnabled(!busy);enable(operations,!busy);if(!reviewing)enable(body,!busy);
    }
    private static void enable(View v,boolean active){
        if(v instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)enable(group.getChildAt(i),active);
        }else if(v instanceof Button){
            if(!active){if(v.getTag()==null)v.setTag(v.isEnabled());v.setEnabled(false);}
            else{Object previous=v.getTag();if(previous instanceof Boolean)v.setEnabled((Boolean)previous);v.setTag(null);}
        }
    }
    private void setStatus(String message){
        status.setText(message);loading.setVisibility(busy?View.VISIBLE:View.GONE);
        feedback.setVisibility(busy||message!=null&&!message.isEmpty()?View.VISIBLE:View.GONE);
    }
    private void op(String label,Runnable action){ui.add(operations,button(label,action),8);}
    private Button primary(String label,Runnable action){return ui.button(label,true,()->{if(!busy)action.run();});}
    private EditText input(String label,String raw,int max,boolean multiline){
        EditText value=new Controls.Field(this);
        value.setHint(label);value.setContentDescription(label);value.setTextColor(theme.ink);value.setHintTextColor(theme.muted);
        value.setSaveEnabled(false);value.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        value.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                |(multiline?android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE:0));
        value.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);value.setSingleLine(!multiline);
        value.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        value.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});value.setText(raw);
        return value;
    }
    private LinearLayout column(){LinearLayout group=new LinearLayout(this);group.setOrientation(LinearLayout.VERTICAL);return group;}
    private Button button(String label,Runnable action){return ui.button(label,false,()->{if(!busy)action.run();});}
    private TextView text(String label,int size,int color){
        TextView view=ui.text(label,size,color);
        view.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);view.setPadding(0,dp(5),0,dp(7));return view;
    }
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
