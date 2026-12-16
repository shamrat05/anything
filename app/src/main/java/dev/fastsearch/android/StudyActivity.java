package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.fastsearch.core.StudySchedule;
import dev.fastsearch.core.StudyBackup;
import dev.fastsearch.core.StudyCardFilter;
import dev.fastsearch.core.StudyText;

/** Private local deck, text-card and review workspace. */
public final class StudyActivity extends Activity {
    private static final int IMPORT=81,EXPORT=82,BACKUP=83,RESTORE=84,PICK_IMPORT=85,PICK_RESTORE=86;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private StudyStore db;
    private StudyReviewPositionStore reviewPosition;
    private UiTheme theme;
    private ToolScreenStyle ui;
    private LinearLayout operations,body,feedback,incomingPanel;
    private ProgressBar loading;
    private ScrollView scroll;
    private TextView name,status;
    private View back;
    private StudyStore.Deck selected;
    private int offset;
    private String cardQuery="";
    private AlertDialog findDialog;
    private boolean busy,closed,reviewing,revealed;
    private StudyStore.Card dueCard;
    private StudyStore.GradeReceipt lastAnswer;
    private long importDeck;
    private char importSeparator;
    private boolean importHeader;
    private boolean importPending;
    private String startFolder;
    private ToolInputPicker.Selection incomingFile;
    private ToolInputPicker.Profile incomingProfile;
    private byte[] pendingExport;
    private String draftExcerpt;
    private StudyReadAloud readAloud;
    private StudyVoiceEditor dictateEditor;
    private Button readFace;
    private String readLabel;
    private int voiceEpoch;

    /** Internal file-menu target. No generic text/CSV paste is inferred from a file click. */
    static Intent fromFile(Context context,String path,String expectedIdentity){
        return ToolContextFile.intent(context,StudyActivity.class,path,expectedIdentity,contextProfile(path));
    }
    static ToolInputPicker.Profile contextProfile(String path){
        if(path==null)return null;
        final String name=new java.io.File(path).getName();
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
        back=ui.back(this::navigateBack);name=ui.title(StudyActivity.this.getString(R.string.study_study),20);name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);ui.header(root,back,name);
        scroll=new ScrollView(this);scroll.setFillViewport(true);LinearLayout content=column();
        ui.inset(content,16,12);operations=column();body=column();incomingPanel=column();
        ui.add(content,incomingPanel,0);incomingPanel.setVisibility(View.GONE);
        ui.add(content,operations,8);ui.add(content,body,14);
        scroll.addView(content);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        feedback=ui.row();feedback.setBackgroundColor(theme.chrome);ui.inset(feedback,16,10);
        loading=ui.spinner();LinearLayout.LayoutParams indicator=new LinearLayout.LayoutParams(dp(20),dp(20));
        indicator.setMarginEnd(dp(10));feedback.addView(loading,indicator);
        status=ui.text("",13,theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status,new LinearLayout.LayoutParams(0,-2,1));root.addView(feedback);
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
                incomingFile=file;incomingProfile=profile;
                startFolder=new java.io.File(file.path).getParent();
                showDecks();
            };
        },issue->{showDecks();pendingNotice=issue;});
    }
    private void renderIncoming(){
        incomingPanel.removeAllViews();
        if(incomingFile==null||reviewing){incomingPanel.setVisibility(View.GONE);return;}
        incomingPanel.setVisibility(View.VISIBLE);
        boolean restoring=incomingProfile==ToolInputPicker.Profile.STUDY_BACKUP;
        LinearLayout notice=ui.notice(restoring?StudyActivity.this.getString(R.string.study_selected_study_backup):StudyActivity.this.getString(R.string.study_selected_card_file),incomingFile.name);
        ui.add(notice,ui.text(restoring?StudyActivity.this.getString(R.string.study_review_the_backup_before_restoring_a_new_deck)
                :selected==null?StudyActivity.this.getString(R.string.study_choose_or_create_a_deck_first_no_cards)
                :StudyActivity.this.getString(R.string.study_review_the_cards_before_importing_into_this_deck),13,theme.muted),6);
        if(restoring||selected!=null)ui.add(notice,primary(restoring?StudyActivity.this.getString(R.string.study_review_selected_backup):StudyActivity.this.getString(R.string.study_review_selected_cards),this::reviewIncoming),8);
        ui.add(notice,button(StudyActivity.this.getString(R.string.study_clear_selected_file),()->{clearIncoming();renderIncoming();}),8);
        ui.add(incomingPanel,notice,0);
    }
    private void clearIncoming(){incomingFile=null;incomingProfile=null;}
    private void reviewIncoming(){
        if(busy||incomingFile==null)return;
        final ToolInputPicker.Selection file=incomingFile;
        if(incomingProfile==ToolInputPicker.Profile.STUDY_BACKUP){restore(null,file);return;}
        if(selected==null)return;
        AppSheet sheet=new AppSheet(this,StudyActivity.this.getString(R.string.study_review_tsv_import));
        ui.add(sheet.content,ui.text(StudyActivity.this.getString(R.string.study_use_two_utf_8_columns_front_then_back),14,theme.muted),0);
        CheckBox header=new CheckBox(this);header.setText(R.string.ui_first_row_is_a_front_back_header);header.setTextColor(theme.ink);
        header.setMinHeight(dp(48));ui.add(sheet.content,header,6);
        sheet.action(StudyActivity.this.getString(R.string.study_review_cards),true,false,()->prepareIncomingImport(file,header.isChecked()));
        sheet.show();
    }
    private void prepareIncomingImport(ToolInputPicker.Selection input,boolean header){
        if(busy||selected==null||incomingFile!=input)return;
        importDeck=selected.id;importSeparator='\t';importHeader=header;importPending=true;
        importCards(null,input);
    }
    private void showDecks(){
        stopReading();
        lastAnswer=null;
        selected=null;cardQuery="";reviewing=false;name.setText(R.string.widget_tools_study_label);operations.removeAllViews();body.removeAllViews();
        setStatus("");renderIncoming();
        LinearLayout deckActions=ui.row();
        ui.weight(deckActions,primary(StudyActivity.this.getString(R.string.study_new_deck),this::newDeck));
        ui.weight(deckActions,button(StudyActivity.this.getString(R.string.study_restore_backup),this::restoreOptions));
        ui.add(operations,deckActions,0);
        ui.add(body,ui.notice(draftExcerpt!=null?StudyActivity.this.getString(R.string.study_choose_a_deck_for_your_excerpt):StudyActivity.this.getString(R.string.study_your_decks),draftExcerpt!=null
                ?StudyActivity.this.getString(R.string.study_nothing_has_been_saved_yet):StudyActivity.this.getString(R.string.study_cards_and_review_history_stay_on_this_device)),0);
        scroll.scrollTo(0,0);
        run(StudyActivity.this.getString(R.string.study_ui_opening_your_decks),()->{
            List<StudyStore.Deck> decks=db.decks(System.currentTimeMillis());
            StudyReviewPosition position=reviewPosition.read();
            return ()->{
                if(position!=null&&incomingFile==null&&draftExcerpt==null){
                    for(StudyStore.Deck deck:decks){
                        if(deck.id==position.deck&&deck.due>0){
                            ui.add(operations,primary(StudyActivity.this.getString(R.string.study_resume_review, deck.name),()->review(deck,true)),8);
                            break;
                        }
                    }
                }
                if(decks.isEmpty())ui.add(body,ui.notice(StudyActivity.this.getString(R.string.study_no_decks_yet),StudyActivity.this.getString(R.string.study_create_a_deck_to_write_your_first_card)),10);
                for(StudyStore.Deck deck:decks){
                    Button row=button(getResources().getQuantityString(R.plurals.study_cards_due, deck.count, deck.name, deck.count, deck.due),()->openDeck(deck,0));
                    row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);row.setMinHeight(dp(64));ui.add(body,row,8);
                }
            };
        },issue->ui.add(body,button(StudyActivity.this.getString(R.string.study_retry_loading_decks),this::showDecks),10));
    }
    private void openDeck(StudyStore.Deck deck,int start){
        stopReading();
        lastAnswer=null;
        if(selected==null||selected.id!=deck.id)cardQuery="";
        selected=deck;offset=start;reviewing=false;revealed=false;dueCard=null;
        final String search=cardQuery;
        StudyCardFilter filter=StudyCardFilter.of(search);
        name.setText(deck.name);operations.removeAllViews();body.removeAllViews();renderIncoming();
        if(draftExcerpt!=null)op(StudyActivity.this.getString(R.string.study_make_card_from_excerpt),()->edit(null,draftExcerpt));
        LinearLayout actions=ui.row();
        ui.weight(actions,primary(StudyActivity.this.getString(R.string.study_review_due),this::review));
        ui.weight(actions,button(StudyActivity.this.getString(R.string.study_add_card),()->edit(null)));ui.add(operations,actions,8);
        LinearLayout fileActions=ui.row();
        ui.weight(fileActions,button(StudyActivity.this.getString(R.string.study_import_cards),this::chooseImport));
        ui.weight(fileActions,button(StudyActivity.this.getString(R.string.study_deck_files),this::deckFiles));ui.add(operations,fileActions,8);
        LinearLayout searchActions=ui.row();
        ui.weight(searchActions,button(filter.isEmpty()?StudyActivity.this.getString(R.string.study_find_cards):StudyActivity.this.getString(R.string.study_edit_card_search),this::findCards));
        if(!filter.isEmpty())ui.weight(searchActions,button(StudyActivity.this.getString(R.string.study_clear_search),this::clearSearch));
        ui.add(operations,searchActions,8);
        if(!filter.isEmpty()){
            TextView active=ui.text(StudyActivity.this.getString(R.string.study_showing_cards_containing, search),14,theme.muted);
            active.setMaxLines(2);active.setEllipsize(android.text.TextUtils.TruncateAt.END);
            ui.add(operations,active,6);
        }
        run(filter.isEmpty()?StudyActivity.this.getString(R.string.study_ui_opening_cards):StudyActivity.this.getString(R.string.study_ui_finding_cards),()->{
            List<StudyStore.Card> cards=db.cardsMatching(deck.id,start,filter);
            if(cards.isEmpty()&&start>0)return ()->openDeck(deck,Math.max(0,start-StudyStore.LIST_LIMIT));
            return ()->{
                if(cards.isEmpty())ui.add(body,filter.isEmpty()?ui.notice(StudyActivity.this.getString(R.string.study_no_cards_yet_in_this_deck),StudyActivity.this.getString(R.string.study_add_a_card_or_import_an_existing_deck))
                        :ui.notice(StudyActivity.this.getString(R.string.study_no_matching_cards),StudyActivity.this.getString(R.string.study_try_a_shorter_search_anything_checks_both_sides)),0);
                for(int i=0;i<Math.min(cards.size(),StudyStore.LIST_LIMIT);i++){
                    StudyStore.Card card=cards.get(i);
                    Button row=button(card.text.front,()->edit(card));row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                    row.setMaxLines(3);row.setEllipsize(android.text.TextUtils.TruncateAt.END);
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
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_find_cards)).setView(body)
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
    private void deckFiles(){
        AppSheet menu=new AppSheet(this,StudyActivity.this.getString(R.string.study_deck_files));
        ui.add(menu.content,button(StudyActivity.this.getString(R.string.study_save_text_copy),()->{menu.dismiss();export();}),0);
        ui.add(menu.content,button(StudyActivity.this.getString(R.string.study_back_up_deck),()->{menu.dismiss();backup();}),8);
        menu.show();
    }
    private void newDeck(){
        if(busy)return;
        EditText title=input(StudyActivity.this.getString(R.string.study_deck_name),"",72,false);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_new_deck)).setView(title)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_create),null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=title.getText().toString().trim();
            if(value.isEmpty()){title.setError(StudyActivity.this.getString(R.string.study_enter_a_deck_name));return;}
            v.setEnabled(false);
            run(StudyActivity.this.getString(R.string.study_ui_creating_the_deck),()->{
                long id=db.createDeck(value);
                return ()->{dialog.dismiss();openDeck(new StudyStore.Deck(id,value,0,0),0);};
            },issue->{v.setEnabled(true);title.setError(issue);});
        }));
        dialog.show();title.requestFocus();
    }
    private void edit(StudyStore.Card existing){edit(existing,null);}
    private void edit(StudyStore.Card existing,String excerpt){
        if(busy||selected==null)return;
        StudyStore.Deck deck=selected;int page=offset;
        LinearLayout section=column();section.setPadding(dp(12),0,dp(12),0);
        EditText front=input(StudyActivity.this.getString(R.string.study_front),existing==null?"":existing.text.front,StudyText.MAX_FIELD,true);
        EditText backText=input(StudyActivity.this.getString(R.string.study_back),existing==null?(excerpt==null?"":excerpt):existing.text.back,StudyText.MAX_FIELD,true);
        if(excerpt!=null){front.setSaveEnabled(false);backText.setSaveEnabled(false);}
        section.addView(front);section.addView(backText);
        ScrollView editScroll=new ScrollView(this);editScroll.addView(section);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(existing==null?StudyActivity.this.getString(R.string.study_add_card):StudyActivity.this.getString(R.string.study_edit_card_2)).setView(editScroll)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_save),null).create();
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
                StudyText.Card card;
                try{card=new StudyText.Card(front.getText().toString(),backText.getText().toString());}
                catch(IOException invalid){backText.setError(FailureText.display(StudyActivity.this, invalid.getMessage()));return;}
                v.setEnabled(false);
                if(voice!=null)voice.setSubmitting(true);
                run(StudyActivity.this.getString(R.string.study_ui_saving_the_card),()->{
                    db.save(deck.id,existing,card,System.currentTimeMillis());
                    if(existing==null)WidgetToolsProvider.refreshStudy(getApplicationContext());
                    return ()->{if(excerpt!=null)draftExcerpt=null;dialog.dismiss();openDeck(deck,page);};
                },issue->{v.setEnabled(true);if(voice!=null)voice.setSubmitting(false);backText.setError(issue);});
            });
        });
        dialog.show();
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
        reviewing=true;revealed=false;dueCard=null;operations.removeAllViews();body.removeAllViews();renderIncoming();
        name.setText(getString(R.string.release_review_deck,deck.name));
        run(StudyActivity.this.getString(R.string.study_ui_finding_due_cards),()->{
            long now=System.currentTimeMillis();
            StudyReviewPosition marker=preferred!=null?preferred:restore?reviewPosition.read():null;
            StudyStore.Card saved=marker!=null&&marker.deck==deck.id?db.resumeDue(marker,now):null;
            StudyStore.Card card=saved!=null?saved:db.next(deck.id,now);
            boolean answerVisible=saved!=null&&marker.revealed;
            boolean positionSaved=true;
            if(card==null)reviewPosition.clearIfDeck(deck.id);
            else positionSaved=saveReviewPosition(card,answerVisible);
            final boolean persisted=positionSaved;
            return ()->{
                dueCard=card;revealed=answerVisible;reviewScreen();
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
        operations.removeAllViews();body.removeAllViews();
        if(lastAnswer!=null)op(StudyActivity.this.getString(R.string.study_undo_last_answer),this::undoLastAnswer);
        if(dueCard==null){
            ui.add(body,ui.notice(StudyActivity.this.getString(R.string.study_you_re_caught_up_for_now),StudyActivity.this.getString(R.string.study_there_are_no_cards_due_in_this_deck)),0);
            ui.add(body,primary(StudyActivity.this.getString(R.string.study_back_to_cards),()->openDeck(selected,offset)),10);return;
        }
        addFace(StudyActivity.this.getString(R.string.study_front),dueCard.text.front);
        if(!revealed){addReadFace(StudyActivity.this.getString(R.string.study_read_front),dueCard.text.front);ui.add(body,primary(StudyActivity.this.getString(R.string.study_show_answer),this::revealAnswer),10);return;}
        addFace(StudyActivity.this.getString(R.string.study_back),dueCard.text.back);
        addReadFace(StudyActivity.this.getString(R.string.study_read_answer),dueCard.text.back);
        StudySchedule.Choice[] grades=StudySchedule.Choice.values();
        String[] labels={StudyActivity.this.getString(R.string.study_again),StudyActivity.this.getString(R.string.study_hard),StudyActivity.this.getString(R.string.study_good),StudyActivity.this.getString(R.string.study_easy)};
        LinearLayout line=ui.row();ui.add(body,line,12);
        for(int i=0;i<grades.length;i++){
            StudySchedule.Choice grade=grades[i];
            if(i==2){line=ui.row();ui.add(body,line,8);}
            String interval=StudySchedule.after(dueCard.rung,grade,System.currentTimeMillis()).interval();
            ui.weight(line,button(labels[i]+" · "+interval,()->grade(grade)));
        }
        scroll.scrollTo(0,0);
    }
    private void addFace(String title,String value){
        LinearLayout face=ui.notice(title,"");
        TextView content=text(value,21,theme.ink);
        content.setTextIsSelectable(true);ui.add(face,content,6);ui.add(body,face,10);
    }
    private void addReadFace(String label,String visibleFace){
        readLabel=label;
        readFace=button(label,()->{
            if(busy||!reviewing)return;
            if(readAloud.active()){readAloud.stop();return;}
            StudyStore.Card expected=dueCard;
            boolean front=!revealed;
            new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_read_aloud_using_an_installed_voice))
                    .setItems(new String[]{StudyActivity.this.getString(R.string.study_english),StudyActivity.this.getString(R.string.study_bengali)},(dialog,index)->{
                        java.util.Locale language=java.util.Locale.forLanguageTag(index==0?"en-US":"bn-BD");
                        int request=voiceEpoch;
                        body.postDelayed(()->{
                            if(request==voiceEpoch&&!busy&&!closed&&hasWindowFocus()&&reviewing&&dueCard==expected&&front!=revealed&&!isFinishing())
                                readAloud.play(visibleFace,language);
                        },150);
                    }).setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).show();
        });
        ui.add(body,readFace,8);
    }
    private void speechStatus(StudyReadAloud.Status what){
        if(readFace!=null)readFace.setText(what==StudyReadAloud.Status.STARTING||what==StudyReadAloud.Status.SPEAKING
                ?StudyActivity.this.getString(R.string.study_stop_reading):readLabel);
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
    private void stopReading(){pauseReading();readFace=null;}
    private void pauseReading(){voiceEpoch++;if(readAloud!=null)readAloud.stop();}
    private void grade(StudySchedule.Choice choice){
        if(busy||!revealed||dueCard==null)return;
        stopReading();
        StudyStore.Card current=dueCard;
        run(StudyActivity.this.getString(R.string.study_ui_saving_this_review),()->{
            StudyStore.GradeReceipt saved=db.gradeForSession(current,choice,System.currentTimeMillis());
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
    private void chooseImport(){
        if(busy||selected==null)return;
        chooseDelimitedImport();
    }
    private void chooseDelimitedImport(){
        AppSheet sheet=new AppSheet(this,StudyActivity.this.getString(R.string.study_import_csv_tsv));
        ui.add(sheet.content,ui.text(StudyActivity.this.getString(R.string.study_use_two_utf_8_columns_front_then_back),14,theme.muted),0);
        CheckBox header=new CheckBox(this);header.setText(R.string.ui_first_row_is_a_front_back_header);header.setTextColor(theme.ink);
        header.setMinHeight(dp(48));ui.add(sheet.content,header,6);
        CheckBox androidFiles=new CheckBox(this);androidFiles.setText(R.string.ui_use_android_files_instead);androidFiles.setTextColor(theme.ink);
        androidFiles.setMinHeight(dp(48));ui.add(sheet.content,androidFiles,4);
        sheet.action(StudyActivity.this.getString(R.string.study_choose_tsv),false,false,()->openImport('\t',header.isChecked(),!androidFiles.isChecked()));
        sheet.action(StudyActivity.this.getString(R.string.study_choose_csv),true,false,()->openImport(',',header.isChecked(),!androidFiles.isChecked()));
        sheet.show();
    }
    private void restoreOptions(){
        AppSheet sheet=new AppSheet(this,StudyActivity.this.getString(R.string.study_restore_backup));
        ui.add(sheet.content,ui.text(StudyActivity.this.getString(R.string.study_open_a_studybak_file_and_review_it_before),14,theme.muted),0);
        ui.add(sheet.content,button(StudyActivity.this.getString(R.string.study_choose_from_android_files),()->{sheet.dismiss();startPicker(RESTORE);}),10);
        sheet.action(StudyActivity.this.getString(R.string.study_browse_in_anything),true,false,()->startSharedPicker(PICK_RESTORE,ToolInputPicker.Profile.STUDY_BACKUP));
        sheet.show();
    }
    private void openImport(char separator,boolean header,boolean internal){
        if(busy||selected==null)return;
        importDeck=selected.id;importSeparator=separator;importHeader=header;importPending=true;
        if(internal)startSharedPicker(PICK_IMPORT,importProfile());
        else startPicker(IMPORT);
    }
    private ToolInputPicker.Profile importProfile(){
        return importSeparator==','?ToolInputPicker.Profile.CSV:ToolInputPicker.Profile.TSV;
    }
    private void startSharedPicker(int operation,ToolInputPicker.Profile profile){
        if(busy)return;
        working(true,operation==PICK_RESTORE?StudyActivity.this.getString(R.string.study_choose_a_study_backup):StudyActivity.this.getString(R.string.study_choose_a_card_file));
        try{startActivityForResult(ToolInputPicker.pick(this,profile,1,startFolder,
                StudyFiles.pick(this,false,operation==PICK_RESTORE)!=null),operation);}
        catch(RuntimeException unavailable){
            if(operation==PICK_IMPORT)importPending=false;
            working(false,StudyActivity.this.getString(R.string.study_couldn_t_open_anything_s_file_picker_try));
        }
    }
    private void export(){
        if(busy||selected==null)return;
        final long deck=selected.id;
        new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_save_card_text_copy))
                .setMessage(StudyActivity.this.getString(R.string.study_saves_front_and_back_as_a_new_tsv))
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null).setPositiveButton(StudyActivity.this.getString(R.string.study_choose_location),(d,w)->run(StudyActivity.this.getString(R.string.study_ui_preparing_a_tsv_copy),()->{
                    byte[] text=StudyText.exportTsv(db.export(deck));
                    return ()->{pendingExport=text;startPicker(EXPORT);};
                })).show();
    }
    private void backup(){
        if(busy||selected==null)return;
        final long deck=selected.id;
        new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_back_up_this_deck))
                .setMessage(StudyActivity.this.getString(R.string.study_the_new_studybak_file_keeps_your_cards_due))
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),null)
                .setPositiveButton(StudyActivity.this.getString(R.string.study_choose_location),(dialog,which)->run(StudyActivity.this.getString(R.string.study_ui_building_and_checking_a_backup),()->{
                    byte[] bytes=StudyBackup.encode(db.backup(deck));
                    StudyBackup.decode(bytes); // Verify framing and schedule/history before offering the destination.
                    return ()->{pendingExport=bytes;startPicker(BACKUP);};
                })).show();
    }

    private void previewRestore(StudyBackup.Deck deck,ToolInputPicker.Selection input){
        LinearLayout preview=column();preview.setPadding(dp(16),0,dp(16),dp(8));
        preview.addView(text(deck.name,18,theme.ink));
        preview.addView(text(getResources().getQuantityString(R.plurals.study_cards_review_events, deck.cards.size(), deck.cards.size(), getResources().getQuantityString(R.plurals.study_events,deck.reviewCount(),deck.reviewCount())),15,theme.muted));
        preview.addView(text(StudyActivity.this.getString(R.string.study_restore_as_a_new_deck_copy_with_the),14,theme.ink));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_restore_as_new_deck)).setView(preview)
                .setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),(ignored,which)->setStatus(StudyActivity.this.getString(R.string.study_canceled_nothing_restored)))
                .setPositiveButton(StudyActivity.this.getString(R.string.study_restore_copy),(ignored,which)->run(StudyActivity.this.getString(R.string.study_ui_restoring_a_new_deck_in_one_transaction),()->{
                    StudyStore.Deck restored=db.restoreCopy(deck,System.currentTimeMillis());
                    if(restored.due>0)WidgetToolsProvider.refreshStudy(getApplicationContext());
                    return ()->{if(incomingFile==input)clearIncoming();openDeck(restored,0);pendingNotice=getResources().getQuantityString(R.plurals.study_restored,restored.count,restored.count,getResources().getQuantityString(R.plurals.study_events,deck.reviewCount(),deck.reviewCount()));};
                })).create();
        dialog.setOnCancelListener(ignored->setStatus(StudyActivity.this.getString(R.string.study_canceled_nothing_restored)));
        dialog.show();
    }

    private void startPicker(int operation){
        boolean writing=operation==EXPORT||operation==BACKUP;
        Intent intent=StudyFiles.pick(this,writing,operation==BACKUP||operation==RESTORE);
        if(intent==null){if(operation==IMPORT)importPending=false;pendingExport=null;setStatus(StudyActivity.this.getString(R.string.study_no_trusted_local_files_picker_is_available));return;}
        working(true,writing?(operation==BACKUP?StudyActivity.this.getString(R.string.study_choose_a_location_for_the_deck_backup):StudyActivity.this.getString(R.string.study_choose_where_to_save_the_card_text_copy))
                :(operation==RESTORE?StudyActivity.this.getString(R.string.study_choose_a_local_studybak_file):StudyActivity.this.getString(R.string.study_choose_your_local_card_file)));
        try{startActivityForResult(intent,operation);}
        catch(RuntimeException unavailable){if(operation==IMPORT)importPending=false;pendingExport=null;working(false,StudyActivity.this.getString(R.string.study_android_could_not_open_files));}
    }

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==PICK_IMPORT||request==PICK_RESTORE){
            boolean restoring=request==PICK_RESTORE;
            if(ToolInputPicker.requestedAndroidFiles(outcome,result)){
                if(!restoring&&(selected==null||selected.id!=importDeck||!importPending)){
                    working(false,StudyActivity.this.getString(R.string.study_the_preview_expired_choose_the_file_again_from));return;
                }
                working(false,"");
                startPicker(restoring?RESTORE:IMPORT);return;
            }
            if(outcome!=RESULT_OK||result==null){
                if(!restoring)importPending=false;
                working(false,restoring?StudyActivity.this.getString(R.string.study_no_deck_restored):StudyActivity.this.getString(R.string.study_no_cards_imported));return;
            }
            if(!restoring&&(selected==null||selected.id!=importDeck||!importPending)){
                working(false,StudyActivity.this.getString(R.string.study_the_preview_expired_choose_the_file_again_from));return;
            }
            ToolInputPicker.Selection input;
            try{
                List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,restoring
                        ?ToolInputPicker.Profile.STUDY_BACKUP:importProfile(),1);
                if(files==null||files.size()!=1)throw new IOException("Choose a single file.");
                input=files.get(0);
                startFolder=new java.io.File(input.path).getParent();
            }catch(IOException problem){
                if(!restoring)importPending=false;
                working(false,StudyActivity.this.getString(R.string.study_that_selection_could_not_be_verified_choose_the));return;
            }
            if(restoring)restore(null,input);
            else importCards(null,input);
            return;
        }
        if(request!=IMPORT&&request!=EXPORT&&request!=BACKUP&&request!=RESTORE)return;
        Uri uri=result==null?null:result.getData();
        if(outcome!=RESULT_OK||uri==null){
            if(request==IMPORT)importPending=false;
            pendingExport=null;
            working(false,request==IMPORT?StudyActivity.this.getString(R.string.study_no_cards_imported):request==RESTORE?StudyActivity.this.getString(R.string.study_no_deck_restored):
                    request==BACKUP?StudyActivity.this.getString(R.string.study_no_backup_saved):StudyActivity.this.getString(R.string.study_no_text_file_saved));return;
        }
        if(request==IMPORT){
            importCards(uri,null);
        }else if(request==RESTORE){
            restore(uri,null);
        }else{
            byte[] output=pendingExport;pendingExport=null;
            if(output==null){working(false,StudyActivity.this.getString(R.string.study_the_draft_expired_no_data_written_files_may));return;}
            run(request==BACKUP?StudyActivity.this.getString(R.string.study_ui_saving_and_verifying_the_deck_backup):StudyActivity.this.getString(R.string.study_ui_saving_and_verifying_the_tsv_copy),()->{
                String saved=StudyFiles.publish(getApplicationContext(),uri,output,request==BACKUP);
                return ()->setStatus(StudyActivity.this.getString(R.string.study_saved_and_verified, saved));
            });
        }
    }
    private void importCards(Uri uri,ToolInputPicker.Selection input){
        if(selected==null||selected.id!=importDeck||!importPending){
            working(false,StudyActivity.this.getString(R.string.study_the_preview_expired_choose_the_file_again_from));return;
        }
        final StudyStore.Deck deck=selected;
        final char separator=importSeparator;final boolean header=importHeader;
        importPending=false;
        run(StudyActivity.this.getString(R.string.study_ui_checking_the_local_source_without_changing_it),()->{
            byte[] bytes=input==null?StudyFiles.read(getApplicationContext(),uri):StudyFiles.read(input,false);
            List<StudyText.Card> cards=StudyText.decode(bytes,separator,header);
            StudyStore.Preview plan=db.preview(deck.id,cards);
            return ()->reviewImport(deck,cards,plan,input);
        });
    }
    private void restore(Uri uri,ToolInputPicker.Selection input){
        run(StudyActivity.this.getString(R.string.study_ui_validating_the_local_backup_without_changing_it),()->{
            StudyBackup.Deck deck=StudyBackup.decode(input==null?StudyFiles.read(getApplicationContext(),uri,true)
                    :StudyFiles.read(input,true));
            return ()->previewRestore(deck,input);
        });
    }
    private void reviewImport(StudyStore.Deck deck,List<StudyText.Card> cards,StudyStore.Preview plan,ToolInputPicker.Selection input){
        LinearLayout review=column();review.setPadding(dp(16),0,dp(16),dp(10));
        review.addView(text(getResources().getQuantityString(R.plurals.study_records_new_exact_duplicates_skipped, plan.total, plan.total, plan.newCards, getResources().getQuantityString(R.plurals.study_duplicates,plan.duplicates,plan.duplicates)),16,theme.ink));
        review.addView(text(StudyActivity.this.getString(R.string.study_existing_cards_and_review_history_will_not_be),14,theme.muted));
        if(!plan.fits()){
            String room=plan.availableSlots==0?StudyActivity.this.getString(R.string.study_this_deck_is_full):plan.availableSlots==1
                    ?StudyActivity.this.getString(R.string.study_this_deck_has_room_for_only_1_more):getResources().getQuantityString(R.plurals.study_available_slots,plan.availableSlots,plan.availableSlots);
            review.addView(text(StudyActivity.this.getString(R.string.study_choose_another_deck_no_cards_were_imported, room),14,theme.ink));
        }
        for(int i=0;i<Math.min(5,cards.size());i++){
            StudyText.Card c=cards.get(i);
            TextView sample=text((i+1)+". "+c.front+"\n"+c.back,15,theme.ink);
            sample.setMaxLines(4);sample.setEllipsize(android.text.TextUtils.TruncateAt.END);review.addView(sample);
        }
        if(cards.size()>5)review.addView(text(StudyActivity.this.getString(R.string.study_showing_the_first_5_records),13,theme.muted));
        ScrollView wrap=new ScrollView(this);wrap.addView(review);
        AlertDialog.Builder preview=new AlertDialog.Builder(this).setTitle(StudyActivity.this.getString(R.string.study_review_import, deck.name)).setView(wrap);
        if(!plan.fits()){
            preview.setPositiveButton(StudyActivity.this.getString(R.string.study_close),(d,w)->setStatus(StudyActivity.this.getString(R.string.study_no_cards_imported_choose_a_deck_with_more)));
        }else{
            preview.setNegativeButton(StudyActivity.this.getString(R.string.study_cancel),(d,w)->setStatus(StudyActivity.this.getString(R.string.study_canceled_no_cards_imported)))
                .setPositiveButton(plan.newCards==0?StudyActivity.this.getString(R.string.study_done):StudyActivity.this.getString(R.string.study_import, plan.newCards),(d,w)->{
                    if(plan.newCards==0){setStatus(StudyActivity.this.getString(R.string.study_no_new_cards_existing_cards_stayed_unchanged));return;}
                    run(StudyActivity.this.getString(R.string.study_ui_importing_cards_in_one_transaction),()->{
                        StudyStore.Preview saved=db.importCards(deck.id,cards,System.currentTimeMillis());
                        if(saved.newCards>0)WidgetToolsProvider.refreshStudy(getApplicationContext());
                        return ()->{if(incomingFile==input)clearIncoming();openDeck(deck,0);pendingNotice=saved.newCards+" added · "+saved.duplicates+" duplicates skipped.";};
                    });
                });
        }
        AlertDialog dialog=preview.create();
        dialog.setOnCancelListener(d->setStatus(StudyActivity.this.getString(R.string.study_canceled_no_cards_imported)));dialog.show();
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
        closed=true;pendingExport=null;clearIncoming();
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
        busy=value;setStatus(message);back.setEnabled(!busy);enable(operations,!busy);enable(body,!busy);enable(incomingPanel,!busy);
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
        EditText value=new EditText(this);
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
