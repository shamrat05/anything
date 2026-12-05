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
    private ImportSource importSource;
    private String startFolder;
    private ToolInputPicker.Selection incomingFile;
    private ToolInputPicker.Profile incomingProfile;
    private enum ImportSource { DELIMITED, ANKI_TEXT, ANKI_PACKAGE }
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
    private static ToolInputPicker.Profile contextProfile(String path){
        if(path==null)return null;
        final String name=new java.io.File(path).getName();
        if(ToolInputPicker.Profile.ANKI_PACKAGE.matches(name))return ToolInputPicker.Profile.ANKI_PACKAGE;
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
        back=ui.back(this::navigateBack);name=ui.title("Study",20);name.setMaxLines(2);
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
        else run("Checking the selected file…",()->{
            ToolInputPicker.Profile profile=contextProfile(incoming.path);
            if(profile==null)throw new IOException("Choose an Anki, TSV, or Study backup file.");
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
        LinearLayout notice=ui.notice(restoring?"Selected Study backup":"Selected card file",incomingFile.name);
        ui.add(notice,ui.text(restoring?"Review the backup before restoring a new deck."
                :selected==null?"Choose or create a deck first. No cards have been imported."
                :"Review the cards before importing into this deck.",13,theme.muted),6);
        if(restoring||selected!=null)ui.add(notice,primary(restoring?"Review selected backup":"Review selected cards",this::reviewIncoming),8);
        ui.add(notice,button("Clear selected file",()->{clearIncoming();renderIncoming();}),8);
        ui.add(incomingPanel,notice,0);
    }
    private void clearIncoming(){incomingFile=null;incomingProfile=null;}
    private void reviewIncoming(){
        if(busy||incomingFile==null)return;
        final ToolInputPicker.Selection file=incomingFile;
        if(incomingProfile==ToolInputPicker.Profile.STUDY_BACKUP){restore(null,file);return;}
        if(selected==null)return;
        if(incomingProfile==ToolInputPicker.Profile.ANKI_PACKAGE){
            prepareIncomingImport(file,ImportSource.ANKI_PACKAGE,false);
            return;
        }
        AppSheet sheet=new AppSheet(this,"Review TSV import");
        ui.add(sheet.content,ui.text("Use two UTF-8 columns: front, then back. Nothing changes until you confirm the preview.",14,theme.muted),0);
        CheckBox header=new CheckBox(this);header.setText(R.string.ui_first_row_is_a_front_back_header);header.setTextColor(theme.ink);
        header.setMinHeight(dp(48));ui.add(sheet.content,header,6);
        sheet.action("Review cards",true,false,()->prepareIncomingImport(file,ImportSource.DELIMITED,header.isChecked()));
        sheet.show();
    }
    private void prepareIncomingImport(ToolInputPicker.Selection input,ImportSource source,boolean header){
        if(busy||selected==null||incomingFile!=input)return;
        importDeck=selected.id;importSeparator='\t';importHeader=header;importSource=source;
        importCards(null,input);
    }
    private void showDecks(){
        stopReading();
        lastAnswer=null;
        selected=null;cardQuery="";reviewing=false;name.setText(R.string.widget_tools_study_label);operations.removeAllViews();body.removeAllViews();
        setStatus("");renderIncoming();
        LinearLayout deckActions=ui.row();
        ui.weight(deckActions,primary("New deck",this::newDeck));
        ui.weight(deckActions,button("Restore backup",this::restoreOptions));
        ui.add(operations,deckActions,0);
        ui.add(body,ui.notice(draftExcerpt!=null?"Choose a deck for your excerpt":"Your decks",draftExcerpt!=null
                ?"Nothing has been saved yet.":"Cards and review history stay on this device."),0);
        scroll.scrollTo(0,0);
        run("Opening your decks…",()->{
            List<StudyStore.Deck> decks=db.decks(System.currentTimeMillis());
            StudyReviewPosition position=reviewPosition.read();
            return ()->{
                if(position!=null&&incomingFile==null&&draftExcerpt==null){
                    for(StudyStore.Deck deck:decks){
                        if(deck.id==position.deck&&deck.due>0){
                            ui.add(operations,primary("Resume review · "+deck.name,()->review(deck,true)),8);
                            break;
                        }
                    }
                }
                if(decks.isEmpty())ui.add(body,ui.notice("No decks yet","Create a deck to write your first card or import cards from a file."),10);
                for(StudyStore.Deck deck:decks){
                    Button row=button(deck.name+"\n"+deck.count+" cards · "+deck.due+" due",()->openDeck(deck,0));
                    row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);row.setMinHeight(dp(64));ui.add(body,row,8);
                }
            };
        },issue->ui.add(body,button("Retry loading decks",this::showDecks),10));
    }
    private void openDeck(StudyStore.Deck deck,int start){
        stopReading();
        lastAnswer=null;
        if(selected==null||selected.id!=deck.id)cardQuery="";
        selected=deck;offset=start;reviewing=false;revealed=false;dueCard=null;
        final String search=cardQuery;
        StudyCardFilter filter=StudyCardFilter.of(search);
        name.setText(deck.name);operations.removeAllViews();body.removeAllViews();renderIncoming();
        if(draftExcerpt!=null)op("Make card from excerpt",()->edit(null,draftExcerpt));
        LinearLayout actions=ui.row();
        ui.weight(actions,primary("Review due",this::review));
        ui.weight(actions,button("Add card",()->edit(null)));ui.add(operations,actions,8);
        LinearLayout fileActions=ui.row();
        ui.weight(fileActions,button("Import cards",this::chooseImport));
        ui.weight(fileActions,button("Deck files",this::deckFiles));ui.add(operations,fileActions,8);
        LinearLayout searchActions=ui.row();
        ui.weight(searchActions,button(filter.isEmpty()?"Find cards":"Edit card search",this::findCards));
        if(!filter.isEmpty())ui.weight(searchActions,button("Clear search",this::clearSearch));
        ui.add(operations,searchActions,8);
        if(!filter.isEmpty()){
            TextView active=ui.text("Showing cards containing: "+search,14,theme.muted);
            active.setMaxLines(2);active.setEllipsize(android.text.TextUtils.TruncateAt.END);
            ui.add(operations,active,6);
        }
        run(filter.isEmpty()?"Opening cards…":"Finding cards…",()->{
            List<StudyStore.Card> cards=db.cardsMatching(deck.id,start,filter);
            if(cards.isEmpty()&&start>0)return ()->openDeck(deck,Math.max(0,start-StudyStore.LIST_LIMIT));
            return ()->{
                if(cards.isEmpty())ui.add(body,filter.isEmpty()?ui.notice("No cards yet in this deck.","Add a card or import an existing deck or text file.")
                        :ui.notice("No matching cards","Try a shorter search. Anything checks both sides of cards in this deck."),0);
                for(int i=0;i<Math.min(cards.size(),StudyStore.LIST_LIMIT);i++){
                    StudyStore.Card card=cards.get(i);
                    Button row=button(card.text.front,()->edit(card));row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                    row.setMaxLines(3);row.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    row.setContentDescription("Edit card: "+card.text.front);
                    ui.add(body,row,6);
                }
                if(start>0||cards.size()>StudyStore.LIST_LIMIT){
                    LinearLayout pages=ui.row();
                    Button previous=button(filter.isEmpty()?"Previous cards":"Previous matches",()->openDeck(deck,Math.max(0,start-StudyStore.LIST_LIMIT)));
                    Button next=button(filter.isEmpty()?"Next cards":"More matches",()->openDeck(deck,start+StudyStore.LIST_LIMIT));
                    previous.setEnabled(start>0);next.setEnabled(cards.size()>StudyStore.LIST_LIMIT);
                    pages.addView(previous,new LinearLayout.LayoutParams(0,dp(48),1));pages.addView(next,new LinearLayout.LayoutParams(0,dp(48),1));
                    body.addView(pages);
                }
                scroll.scrollTo(0,0);
            };
        },issue->ui.add(body,button(filter.isEmpty()?"Retry loading cards":"Retry card search",()->openDeck(deck,start)),10));
    }
    private void findCards(){
        if(busy||selected==null||findDialog!=null)return;
        LinearLayout body=column();body.setPadding(dp(20),dp(8),dp(20),dp(4));
        ui.add(body,ui.text("Search both sides in this deck. It doesn’t change which cards are due for review.",14,theme.muted),0);
        EditText query=input("Words to find",cardQuery,StudyCardFilter.MAX_QUERY,false);
        query.setMinHeight(dp(48));query.setImeOptions(query.getImeOptions()|EditorInfo.IME_ACTION_SEARCH);
        ui.add(body,query,4);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Find cards").setView(body)
                .setNegativeButton("Cancel",null).setPositiveButton("Find",null).create();
        findDialog=dialog;dialog.setOnDismissListener(ignored->{if(findDialog==dialog)findDialog=null;});
        dialog.show();query.requestFocus();query.setSelection(query.getText().length());
        Runnable search=()->{
            String value=query.getText().toString().trim();
            if(value.isEmpty()&&cardQuery.isEmpty()){query.setError("Enter words to find.");return;}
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
        AppSheet menu=new AppSheet(this,"Deck files");
        ui.add(menu.content,button("Save text copy",()->{menu.dismiss();export();}),0);
        ui.add(menu.content,button("Back up deck",()->{menu.dismiss();backup();}),8);
        menu.show();
    }
    private void newDeck(){
        if(busy)return;
        EditText title=input("Deck name","",72,false);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("New deck").setView(title)
                .setNegativeButton("Cancel",null).setPositiveButton("Create",null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=title.getText().toString().trim();
            if(value.isEmpty()){title.setError("Enter a deck name.");return;}
            v.setEnabled(false);
            run("Creating the deck…",()->{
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
        EditText front=input("Front",existing==null?"":existing.text.front,StudyText.MAX_FIELD,true);
        EditText backText=input("Back",existing==null?(excerpt==null?"":excerpt):existing.text.back,StudyText.MAX_FIELD,true);
        if(excerpt!=null){front.setSaveEnabled(false);backText.setSaveEnabled(false);}
        section.addView(front);section.addView(backText);
        ScrollView editScroll=new ScrollView(this);editScroll.addView(section);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(existing==null?"Add card":"Edit card").setView(editScroll)
                .setNegativeButton("Cancel",null).setPositiveButton("Save",null).create();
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
                catch(IOException invalid){backText.setError(invalid.getMessage());return;}
                v.setEnabled(false);
                if(voice!=null)voice.setSubmitting(true);
                run("Saving the card…",()->{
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
        name.setText("Review · "+deck.name);
        run("Finding due cards…",()->{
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
                if(!persisted)setStatus(notice==null?"Couldn’t save your review position. Your grades are separate."
                        :notice+" Couldn’t save your review position.");
                else if(notice!=null)setStatus(notice);
            };
        },issue->ui.add(body,button("Retry loading review",this::review),10));
    }
    private boolean saveReviewPosition(StudyStore.Card card,boolean answerVisible){
        return reviewPosition.save(new StudyReviewPosition(card.deck,card.id,card.revision,answerVisible));
    }
    private void revealAnswer(){
        if(busy||revealed||dueCard==null)return;
        StudyStore.Card card=dueCard;
        run("Opening the answer…",()->{
            if(db.resumeDue(new StudyReviewPosition(card.deck,card.id,card.revision,false),
                    System.currentTimeMillis())==null)return ()->review(selected,false);
            boolean saved=saveReviewPosition(card,true);
            return ()->{
                revealed=true;reviewScreen();
                if(!saved)setStatus("Couldn’t save your review position. Your grades are separate.");
            };
        });
    }
    private void reviewScreen(){
        stopReading();
        operations.removeAllViews();body.removeAllViews();
        if(lastAnswer!=null)op("Undo last answer",this::undoLastAnswer);
        if(dueCard==null){
            ui.add(body,ui.notice("You’re caught up for now.","There are no cards due in this deck."),0);
            ui.add(body,primary("Back to cards",()->openDeck(selected,offset)),10);return;
        }
        addFace("Front",dueCard.text.front);
        if(!revealed){addReadFace("Read front",dueCard.text.front);ui.add(body,primary("Show answer",this::revealAnswer),10);return;}
        addFace("Back",dueCard.text.back);
        addReadFace("Read answer",dueCard.text.back);
        StudySchedule.Choice[] grades=StudySchedule.Choice.values();
        String[] labels={"Again","Hard","Good","Easy"};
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
            new AlertDialog.Builder(this).setTitle("Read aloud using an installed voice")
                    .setItems(new String[]{"English","Bengali (বাংলা)"},(dialog,index)->{
                        java.util.Locale language=java.util.Locale.forLanguageTag(index==0?"en-US":"bn-BD");
                        int request=voiceEpoch;
                        body.postDelayed(()->{
                            if(request==voiceEpoch&&!busy&&!closed&&hasWindowFocus()&&reviewing&&dueCard==expected&&front!=revealed&&!isFinishing())
                                readAloud.play(visibleFace,language);
                        },150);
                    }).setNegativeButton("Cancel",null).show();
        });
        ui.add(body,readFace,8);
    }
    private void speechStatus(StudyReadAloud.Status what){
        if(readFace!=null)readFace.setText(what==StudyReadAloud.Status.STARTING||what==StudyReadAloud.Status.SPEAKING
                ?"Stop reading":readLabel);
        switch(what){
            case STARTING:setStatus("Opening an offline voice…");break;
            case SPEAKING:setStatus("Reading this side.");break;
            case NO_VOICE:setStatus("No installed offline voice for that language.");break;
            case AUDIO_BUSY:setStatus("Audio is busy. Try again after playback stops.");break;
            case TOO_LONG:setStatus("This side is too long to read aloud in one go.");break;
            case EMPTY:setStatus("There’s no text on this side.");break;
            case NOT_AVAILABLE:setStatus("Offline reading is unavailable on this device.");break;
            default:if(reviewing&&!busy)setStatus("");break;
        }
    }
    private void stopReading(){pauseReading();readFace=null;}
    private void pauseReading(){voiceEpoch++;if(readAloud!=null)readAloud.stop();}
    private void grade(StudySchedule.Choice choice){
        if(busy||!revealed||dueCard==null)return;
        stopReading();
        StudyStore.Card current=dueCard;
        run("Saving this review…",()->{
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
        run("Undoing the last answer…",()->{
            try{
                StudyReviewPosition position=db.undoLastAnswer(receipt);
                WidgetToolsProvider.refreshStudy(getApplicationContext());
                return ()->{lastAnswer=null;review(deck,false,position,"Last answer undone.");};
            }catch(StudyStore.UndoUnavailable changed){
                return ()->{lastAnswer=null;review(deck,true,null,changed.getMessage());};
            }
        });
    }
    private void chooseImport(){
        if(busy||selected==null)return;
        AppSheet sheet=new AppSheet(this,"Import cards into "+selected.name);
        importOption(sheet,"CSV / TSV","Two columns: front, then back.",this::chooseDelimitedImport);
        importOption(sheet,"Anki text export","Import the two text sides from an Anki export.",this::explainAnkiImport);
        importOption(sheet,packageChoice(),"Import the text from a plain Basic deck.",this::explainAnkiPackage);
        sheet.show();
    }
    private void importOption(AppSheet sheet,String label,String hint,Runnable choose){
        ui.add(sheet.content,button(label,()->{sheet.dismiss();choose.run();}),8);
        ui.add(sheet.content,ui.text(hint,13,theme.muted),4);
    }
    private void chooseDelimitedImport(){
        AppSheet sheet=new AppSheet(this,"Import CSV / TSV");
        ui.add(sheet.content,ui.text("Use two UTF-8 columns: front, then back. Nothing changes until you confirm the preview.",14,theme.muted),0);
        CheckBox header=new CheckBox(this);header.setText(R.string.ui_first_row_is_a_front_back_header);header.setTextColor(theme.ink);
        header.setMinHeight(dp(48));ui.add(sheet.content,header,6);
        CheckBox androidFiles=new CheckBox(this);androidFiles.setText(R.string.ui_use_android_files_instead);androidFiles.setTextColor(theme.ink);
        androidFiles.setMinHeight(dp(48));ui.add(sheet.content,androidFiles,4);
        sheet.action("Choose TSV",false,false,()->openImport('\t',header.isChecked(),ImportSource.DELIMITED,!androidFiles.isChecked()));
        sheet.action("Choose CSV",true,false,()->openImport(',',header.isChecked(),ImportSource.DELIMITED,!androidFiles.isChecked()));
        sheet.show();
    }
    private void restoreOptions(){
        AppSheet sheet=new AppSheet(this,"Restore backup");
        ui.add(sheet.content,ui.text("Open a .studybak file and review it before restoring a new copy.",14,theme.muted),0);
        ui.add(sheet.content,button("Choose from Android Files",()->{sheet.dismiss();startPicker(RESTORE);}),10);
        sheet.action("Browse in Anything",true,false,()->startSharedPicker(PICK_RESTORE,ToolInputPicker.Profile.STUDY_BACKUP));
        sheet.show();
    }
    private void explainAnkiImport(){
        new AlertDialog.Builder(this).setTitle("Import Anki text")
                .setMessage("In Anki, open File → Export. Pick your deck and Cards in Plain Text, then turn off Include HTML and media references. Choose the exported file here.\n\n"
                        +"Only the two text sides transfer. Media, templates and review history stay in Anki.")
                .setNegativeButton("Cancel",null)
                .setNeutralButton("Android Files",(d,w)->openImport('\t',false,ImportSource.ANKI_TEXT,false))
                .setPositiveButton("Choose text file",(d,w)->openImport('\t',false,ImportSource.ANKI_TEXT,true)).show();
    }
    private String packageChoice(){return StudyModernAnkiClient.available(this)?"Anki Basic deck (.apkg)":"Compatible Anki deck (.apkg)";}
    private void explainAnkiPackage(){
        boolean modern=StudyModernAnkiClient.available(this);
        new AlertDialog.Builder(this).setTitle(modern?"Import an Anki Basic deck":"Import a compatible Anki deck")
                .setMessage((modern?"In Anki, export one deck as an Anki Deck Package with Include media off. Modern and compatible plain Basic decks are supported."
                        :"In Anki, export one deck as an Anki Deck Package. Turn on Support older Anki versions and turn off Include media.")
                        +" Use plain Basic cards with a Front and Back.\n\n"
                        +"Study copies the two text sides and starts fresh review schedules for new cards. It does not bring over Anki templates, media, tags, settings or review history.")
                .setNegativeButton("Cancel",null)
                .setNeutralButton("Android Files",(d,w)->openImport('\t',false,ImportSource.ANKI_PACKAGE,false))
                .setPositiveButton("Choose .apkg",(d,w)->openImport('\t',false,ImportSource.ANKI_PACKAGE,true)).show();
    }
    private void openImport(char separator,boolean header,ImportSource source,boolean internal){
        if(busy||selected==null)return;
        importDeck=selected.id;importSeparator=separator;importHeader=header;importSource=source;
        if(internal)startSharedPicker(PICK_IMPORT,importProfile());
        else startPicker(IMPORT);
    }
    private ToolInputPicker.Profile importProfile(){
        if(importSource==ImportSource.ANKI_PACKAGE)return ToolInputPicker.Profile.ANKI_PACKAGE;
        if(importSource==ImportSource.ANKI_TEXT)return ToolInputPicker.Profile.ANKI_TEXT;
        return importSeparator==','?ToolInputPicker.Profile.CSV:ToolInputPicker.Profile.TSV;
    }
    private void startSharedPicker(int operation,ToolInputPicker.Profile profile){
        if(busy)return;
        working(true,operation==PICK_RESTORE?"Choose a Study backup.":"Choose a card file.");
        try{startActivityForResult(ToolInputPicker.pick(this,profile,1,startFolder,
                StudyFiles.pick(this,false,operation==PICK_RESTORE)!=null),operation);}
        catch(RuntimeException unavailable){
            if(operation==PICK_IMPORT)importSource=null;
            working(false,"Couldn’t open Anything’s file picker. Try Android Files.");
        }
    }
    private void export(){
        if(busy||selected==null)return;
        final long deck=selected.id;
        new AlertDialog.Builder(this).setTitle("Save card text copy?")
                .setMessage("Saves front and back as a new TSV. Review dates, history and settings stay in Study and are not included. Import the copy with the front/back header option. Open untrusted card text in a text editor, not a spreadsheet.")
                .setNegativeButton("Cancel",null).setPositiveButton("Choose location",(d,w)->run("Preparing a TSV copy…",()->{
                    byte[] text=StudyText.exportTsv(db.export(deck));
                    return ()->{pendingExport=text;startPicker(EXPORT);};
                })).show();
    }
    private void backup(){
        if(busy||selected==null)return;
        final long deck=selected.id;
        new AlertDialog.Builder(this).setTitle("Back up this deck?")
                .setMessage("The new .studybak file keeps your cards, due dates and review history. It is not encrypted. Store the file somewhere private.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Choose location",(dialog,which)->run("Building and checking a backup…",()->{
                    byte[] bytes=StudyBackup.encode(db.backup(deck));
                    StudyBackup.decode(bytes); // Verify framing and schedule/history before offering the destination.
                    return ()->{pendingExport=bytes;startPicker(BACKUP);};
                })).show();
    }

    private void previewRestore(StudyBackup.Deck deck,ToolInputPicker.Selection input){
        LinearLayout preview=column();preview.setPadding(dp(16),0,dp(16),dp(8));
        preview.addView(text(deck.name,18,theme.ink));
        preview.addView(text(deck.cards.size()+" cards · "+deck.reviewCount()+" review events",15,theme.muted));
        preview.addView(text("Restore as a new deck copy with the original due dates. Existing decks and the backup file will not change.",14,theme.ink));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Restore as new deck?").setView(preview)
                .setNegativeButton("Cancel",(ignored,which)->setStatus("Canceled. Nothing restored."))
                .setPositiveButton("Restore copy",(ignored,which)->run("Restoring a new deck in one transaction…",()->{
                    StudyStore.Deck restored=db.restoreCopy(deck,System.currentTimeMillis());
                    if(restored.due>0)WidgetToolsProvider.refreshStudy(getApplicationContext());
                    return ()->{if(incomingFile==input)clearIncoming();openDeck(restored,0);pendingNotice="Restored "+restored.count+" cards and "+deck.reviewCount()+" review events into a new deck.";};
                })).create();
        dialog.setOnCancelListener(ignored->setStatus("Canceled. Nothing restored."));
        dialog.show();
    }

    private void startPicker(int operation){
        boolean writing=operation==EXPORT||operation==BACKUP;
        Intent intent=StudyFiles.pick(this,writing,operation==BACKUP||operation==RESTORE);
        if(intent==null){if(operation==IMPORT)importSource=null;pendingExport=null;setStatus("No trusted local Files picker is available.");return;}
        working(true,writing?(operation==BACKUP?"Choose a location for the deck backup.":"Choose where to save the card text copy.")
                :(operation==RESTORE?"Choose a local .studybak file.":"Choose your local card file."));
        try{startActivityForResult(intent,operation);}
        catch(RuntimeException unavailable){if(operation==IMPORT)importSource=null;pendingExport=null;working(false,"Android could not open Files.");}
    }

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==PICK_IMPORT||request==PICK_RESTORE){
            boolean restoring=request==PICK_RESTORE;
            if(ToolInputPicker.requestedAndroidFiles(outcome,result)){
                if(!restoring&&(selected==null||selected.id!=importDeck||importSource==null)){
                    working(false,"The preview expired. Choose the file again from its deck.");return;
                }
                working(false,"");
                startPicker(restoring?RESTORE:IMPORT);return;
            }
            if(outcome!=RESULT_OK||result==null){
                if(!restoring)importSource=null;
                working(false,restoring?"No deck restored.":"No cards imported.");return;
            }
            if(!restoring&&(selected==null||selected.id!=importDeck||importSource==null)){
                working(false,"The preview expired. Choose the file again from its deck.");return;
            }
            ToolInputPicker.Selection input;
            try{
                List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,restoring
                        ?ToolInputPicker.Profile.STUDY_BACKUP:importProfile(),1);
                if(files==null||files.size()!=1)throw new IOException("Choose a single file.");
                input=files.get(0);
                startFolder=new java.io.File(input.path).getParent();
            }catch(IOException problem){
                if(!restoring)importSource=null;
                working(false,"That selection could not be verified. Choose the file again.");return;
            }
            if(restoring)restore(null,input);
            else importCards(null,input);
            return;
        }
        if(request!=IMPORT&&request!=EXPORT&&request!=BACKUP&&request!=RESTORE)return;
        Uri uri=result==null?null:result.getData();
        if(outcome!=RESULT_OK||uri==null){
            if(request==IMPORT)importSource=null;
            pendingExport=null;
            working(false,request==IMPORT?"No cards imported.":request==RESTORE?"No deck restored.":
                    request==BACKUP?"No backup saved.":"No text file saved.");return;
        }
        if(request==IMPORT){
            importCards(uri,null);
        }else if(request==RESTORE){
            restore(uri,null);
        }else{
            byte[] output=pendingExport;pendingExport=null;
            if(output==null){working(false,"The draft expired. No data written; Files may have made an empty copy.");return;}
            run(request==BACKUP?"Saving and verifying the deck backup…":"Saving and verifying the TSV copy…",()->{
                String saved=StudyFiles.publish(getApplicationContext(),uri,output,request==BACKUP);
                return ()->setStatus("Saved and verified: "+saved);
            });
        }
    }
    private void importCards(Uri uri,ToolInputPicker.Selection input){
        if(selected==null||selected.id!=importDeck||importSource==null){
            working(false,"The preview expired. Choose the file again from its deck.");return;
        }
        final StudyStore.Deck deck=selected;
        final char separator=importSeparator;final boolean header=importHeader;
        final ImportSource source=importSource;importSource=null;
        run("Checking the local source without changing it…",()->{
            List<StudyText.Card> cards;
            if(source==ImportSource.ANKI_PACKAGE)cards=input==null?StudyFiles.readPackage(getApplicationContext(),uri)
                    :StudyFiles.readPackage(getApplicationContext(),input);
            else{
                byte[] bytes=input==null?StudyFiles.read(getApplicationContext(),uri):StudyFiles.read(input,false);
                cards=source==ImportSource.ANKI_TEXT?StudyText.decodeAnkiPlainText(bytes):StudyText.decode(bytes,separator,header);
            }
            StudyStore.Preview plan=db.preview(deck.id,cards);
            return ()->reviewImport(deck,cards,plan,source==ImportSource.ANKI_PACKAGE,input);
        });
    }
    private void restore(Uri uri,ToolInputPicker.Selection input){
        run("Validating the local backup without changing it…",()->{
            StudyBackup.Deck deck=StudyBackup.decode(input==null?StudyFiles.read(getApplicationContext(),uri,true)
                    :StudyFiles.read(input,true));
            return ()->previewRestore(deck,input);
        });
    }
    private void reviewImport(StudyStore.Deck deck,List<StudyText.Card> cards,StudyStore.Preview plan,boolean fromPackage,ToolInputPicker.Selection input){
        LinearLayout review=column();review.setPadding(dp(16),0,dp(16),dp(10));
        review.addView(text(plan.total+" records · "+plan.newCards+" new · "+plan.duplicates+" exact duplicates skipped",16,theme.ink));
        review.addView(text("Existing cards and review history will not be replaced.",14,theme.muted));
        if(fromPackage)review.addView(text("Text only. New cards start fresh; Anki review history is not imported.",14,theme.muted));
        if(!plan.fits()){
            String room=plan.availableSlots==0?"This deck is full.":plan.availableSlots==1
                    ?"This deck has room for only 1 more card.":"This deck has room for only "+plan.availableSlots+" more cards.";
            review.addView(text(room+" Choose another deck. No cards were imported.",14,theme.ink));
        }
        for(int i=0;i<Math.min(5,cards.size());i++){
            StudyText.Card c=cards.get(i);
            TextView sample=text((i+1)+". "+c.front+"\n"+c.back,15,theme.ink);
            sample.setMaxLines(4);sample.setEllipsize(android.text.TextUtils.TruncateAt.END);review.addView(sample);
        }
        if(cards.size()>5)review.addView(text("Showing the first 5 records.",13,theme.muted));
        ScrollView wrap=new ScrollView(this);wrap.addView(review);
        AlertDialog.Builder preview=new AlertDialog.Builder(this).setTitle("Review import · "+deck.name).setView(wrap);
        if(!plan.fits()){
            preview.setPositiveButton("Close",(d,w)->setStatus("No cards imported. Choose a deck with more room."));
        }else{
            preview.setNegativeButton("Cancel",(d,w)->setStatus("Canceled. No cards imported."))
                .setPositiveButton(plan.newCards==0?"Done":"Import "+plan.newCards,(d,w)->{
                    if(plan.newCards==0){setStatus("No new cards. Existing cards stayed unchanged.");return;}
                    run("Importing cards in one transaction…",()->{
                        StudyStore.Preview saved=db.importCards(deck.id,cards,System.currentTimeMillis());
                        if(saved.newCards>0)WidgetToolsProvider.refreshStudy(getApplicationContext());
                        return ()->{if(incomingFile==input)clearIncoming();openDeck(deck,0);pendingNotice=saved.newCards+" added · "+saved.duplicates+" duplicates skipped.";};
                    });
                });
        }
        AlertDialog dialog=preview.create();
        dialog.setOnCancelListener(d->setStatus("Canceled. No cards imported."));dialog.show();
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
                String issue=failure instanceof IOException&&failure.getMessage()!=null?failure.getMessage():
                        "Study could not finish that action. No replacement or reset was attempted.";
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
