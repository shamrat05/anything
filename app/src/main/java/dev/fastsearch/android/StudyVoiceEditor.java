package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.BooleanSupplier;

import dev.fastsearch.core.StudyText;

/** Study editor handoff from an opt-in build-only backend; the default editor does not load a recorder. */
final class StudyVoiceEditor implements AutoCloseable {
    static final String LAB_PACKAGE="com.callcraftstudio.anything.studydictation.fresh";
    enum State {IDLE,CHECKING,NEEDS_PERMISSION,OPENING_MIC,LISTENING,FINISHING,READY_TO_REVIEW,
        NO_INSTALLED_MODEL,UNAVAILABLE,AUDIO_BUSY,NO_SPEECH,INVALID_RESULT}
    interface Callback {void state(State value);void offer(String text);}
    interface Session {
        void start(Locale locale);
        void stop();
        void cancel();
        void close();
    }
    interface Factory {
        boolean available(Activity activity);
        boolean hasPermission(Activity activity);
        void askForPermission(Activity activity);
        Session open(Activity activity,BooleanSupplier focused,BooleanSupplier idleAudio,Callback callback);
    }
    private static final Locale[] LOCALES={Locale.forLanguageTag("en-US"),Locale.forLanguageTag("bn-BD")};

    static StudyVoiceEditor attachIfEnabled(Activity owner,AlertDialog dialog,LinearLayout parent,
                                             EditText front,EditText back,UiTheme theme,BooleanSupplier idleAudio){
        if(!LAB_PACKAGE.equals(owner.getPackageName())
                ||(owner.getApplicationInfo().flags&ApplicationInfo.FLAG_DEBUGGABLE)==0)return null;
        try{
            Object entry=Class.forName("dev.fastsearch.android.StudyDictationEntry",true,owner.getClassLoader())
                    .getDeclaredConstructor().newInstance();
            if(entry instanceof Factory){
                Factory factory=(Factory)entry;
                if(Build.VERSION.SDK_INT>=33&&factory.available(owner))
                    return new StudyVoiceEditor(owner,dialog,parent,front,back,theme,idleAudio,factory);
                TextView none=new TextView(owner);
                none.setText(R.string.study_voice_unavailable);none.setTextColor(theme.muted);none.setTextSize(13);
                parent.addView(none);
            }
        }catch(ReflectiveOperationException|LinkageError|RuntimeException absent){}
        return null;
    }

    private final Activity owner;
    private final AlertDialog dialog;
    private final EditText front,back,review;
    private final TextView info;
    private final LinearLayout reviewBox;
    private final Button frontButton,backButton,language,finish,cancel,permission;
    private final Factory factory;
    private final BooleanSupplier idleAudio;
    private final Watch frontWatch,backWatch;
    private final ViewTreeObserver observer;
    private final ViewTreeObserver.OnWindowFocusChangeListener focus=has->{if(!has)abort();};
    private EditText target;
    private StudyVoiceDraft snapshot;
    private Session current;
    private int localeIndex,epoch;
    private boolean closed,submitting;

    StudyVoiceEditor(Activity owner,AlertDialog dialog,LinearLayout parent,EditText front,EditText back,UiTheme theme,
                     BooleanSupplier idleAudio,Factory factory){
        this.owner=owner;this.dialog=dialog;this.front=front;this.back=back;this.factory=factory;this.idleAudio=idleAudio;
        language=button(label(),theme,this::chooseLanguage);
        parent.addView(language,new LinearLayout.LayoutParams(-1,dp(48)));
        LinearLayout actions=new LinearLayout(owner);
        frontButton=button(str(R.string.study_voice_front),theme,()->record(front));
        backButton=button(str(R.string.study_voice_back),theme,()->record(back));
        actions.addView(frontButton,new LinearLayout.LayoutParams(0,dp(48),1));
        actions.addView(backButton,new LinearLayout.LayoutParams(0,dp(48),1));
        parent.addView(actions);

        info=new TextView(owner);info.setTextColor(theme.muted);info.setTextSize(13);
        info.setPadding(dp(4),dp(4),dp(4),dp(5));info.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        parent.addView(info);
        LinearLayout controls=new LinearLayout(owner);
        finish=button(str(R.string.study_voice_done),theme,()->{if(current!=null)current.stop();});
        cancel=button(str(R.string.study_voice_cancel),theme,this::abort);
        controls.addView(finish,new LinearLayout.LayoutParams(0,dp(48),1));
        controls.addView(cancel,new LinearLayout.LayoutParams(0,dp(48),1));parent.addView(controls);
        permission=button(str(R.string.study_voice_allow_mic),theme,()->{
            if(visible()&&!factory.hasPermission(owner))factory.askForPermission(owner);
        });
        parent.addView(permission,new LinearLayout.LayoutParams(-1,dp(48)));

        reviewBox=new LinearLayout(owner);reviewBox.setOrientation(LinearLayout.VERTICAL);
        review=new Controls.Field(owner);
        review.setTextColor(theme.ink);review.setHintTextColor(theme.muted);
        review.setHint(str(R.string.study_voice_review_field));review.setContentDescription(str(R.string.study_voice_review_field));
        review.setSaveEnabled(false);review.setFreezesText(false);
        review.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        review.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        review.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        review.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);review.setMaxLines(5);
        review.setFilters(new InputFilter[]{new InputFilter.LengthFilter(StudyVoiceDraft.MAX_DRAFT)});
        reviewBox.addView(review);
        LinearLayout reviewActions=new LinearLayout(owner);
        reviewActions.addView(button(str(R.string.study_voice_append),theme,this::apply),new LinearLayout.LayoutParams(0,dp(48),1));
        reviewActions.addView(button(str(R.string.study_voice_discard),theme,this::abort),new LinearLayout.LayoutParams(0,dp(48),1));
        reviewBox.addView(reviewActions);parent.addView(reviewBox);

        frontWatch=new Watch(front);backWatch=new Watch(back);
        front.addTextChangedListener(frontWatch);back.addTextChangedListener(backWatch);
        observer=dialog.getWindow()==null?null:dialog.getWindow().getDecorView().getViewTreeObserver();
        if(observer!=null)observer.addOnWindowFocusChangeListener(focus);
        showState(State.IDLE);
    }

    private void record(EditText side){
        if(!visible()||submitting)return;
        abort();target=side;snapshot=new StudyVoiceDraft(side.getText().toString());
        int request=epoch;
        Callback callback=new Callback(){
            @Override public void state(State value){if(owns(request))showState(value);}
            @Override public void offer(String text){
                if(!owns(request)||snapshot==null||!snapshot.stillAt(side.getText().toString()))return;
                if(text==null||text.length()>StudyVoiceDraft.MAX_DRAFT){abort();showState(State.INVALID_RESULT);return;}
                review.setText(text);reviewBox.setVisibility(View.VISIBLE);
                reviewBox.post(()->{if(owns(request)&&reviewBox.isShown())review.requestRectangleOnScreen(
                        new android.graphics.Rect(0,0,Math.max(1,review.getWidth()),Math.max(1,review.getHeight())));});
            }
        };
        try{
            current=factory.open(owner,()->owns(request),idleAudio,callback);
            if(current==null)throw new IllegalStateException("No recognizer");
            current.start(LOCALES[localeIndex]);
        }catch(RuntimeException unavailable){abort();showState(State.UNAVAILABLE);}
    }

    private void chooseLanguage(){
        if(!visible())return;
        abort();
        new AnythingDialog(owner).setTitle(R.string.study_voice_language_title)
                .setSingleChoiceItems(names(),localeIndex,(choice,index)->{
                    localeIndex=index;language.setText(label());choice.dismiss();
                }).setNegativeButton(android.R.string.cancel,null).show();
    }

    private void apply(){
        if(!visible()||target==null||snapshot==null||reviewBox.getVisibility()!=View.VISIBLE)return;
        EditText side=target;
        String next=snapshot.append(side.getText().toString(),review.getText().toString(),StudyText.MAX_FIELD);
        if(next==null){review.setError(str(R.string.study_voice_cannot_append));return;}
        // Stop and discard the review token before modifying even the unsaved editor field.
        abort();side.setText(next);side.setSelection(side.length());
        info.setText(next.isEmpty()?str(R.string.study_voice_hint):str(R.string.study_voice_appended));
    }

    void setSubmitting(boolean value){
        submitting=value;
        if(value)abort();
        frontButton.setEnabled(!value);backButton.setEnabled(!value);language.setEnabled(!value);
    }

    void abort(){
        epoch++;
        Session old=current;current=null;
        target=null;snapshot=null;
        if(old!=null)old.close();
        review.setText("");reviewBox.setVisibility(View.GONE);
        if(!closed)showState(State.IDLE);
    }

    @Override public void close(){
        if(closed)return;
        closed=true;abort();
        if(observer!=null&&observer.isAlive())observer.removeOnWindowFocusChangeListener(focus);
        front.removeTextChangedListener(frontWatch);back.removeTextChangedListener(backWatch);
    }

    private boolean owns(int request){return request==epoch&&visible()&&!submitting;}
    private boolean visible(){
        return !closed&&!owner.isDestroyed()&&!owner.isFinishing()&&dialog.isShowing()
                &&dialog.getWindow()!=null&&dialog.getWindow().getDecorView().hasWindowFocus();
    }

    private void showState(State value){
        int message;
        switch(value){
            case CHECKING:message=R.string.study_voice_checking;break;
            case NEEDS_PERMISSION:message=R.string.study_voice_permission_note;break;
            case OPENING_MIC:message=R.string.study_voice_mic_opening;break;
            case LISTENING:message=R.string.study_voice_listening;break;
            case FINISHING:message=R.string.study_voice_finishing;break;
            case READY_TO_REVIEW:message=R.string.study_voice_review;break;
            case NO_INSTALLED_MODEL:message=R.string.study_voice_missing;break;
            case UNAVAILABLE:message=R.string.study_voice_unavailable;break;
            case AUDIO_BUSY:message=R.string.study_voice_busy;break;
            case NO_SPEECH:message=R.string.study_voice_no_words;break;
            case INVALID_RESULT:message=R.string.study_voice_bad_draft;break;
            default:message=R.string.study_voice_hint;break;
        }
        boolean capture=value==State.OPENING_MIC||value==State.LISTENING;
        boolean running=capture||value==State.CHECKING||value==State.FINISHING;
        finish.setVisibility(capture?View.VISIBLE:View.GONE);
        cancel.setVisibility(running?View.VISIBLE:View.GONE);
        permission.setVisibility(value==State.NEEDS_PERMISSION&&!factory.hasPermission(owner)?View.VISIBLE:View.GONE);
        frontButton.setEnabled(!running&&!submitting);backButton.setEnabled(!running&&!submitting);
        language.setEnabled(!running&&!submitting);
        info.setText(message);
    }

    private String[] names(){return new String[]{str(R.string.study_voice_english),str(R.string.study_voice_bengali)};}
    private String label(){return owner.getString(R.string.study_voice_language,names()[localeIndex]);}
    private String str(int id){return owner.getString(id);}
    private int dp(float value){return Math.round(value*owner.getResources().getDisplayMetrics().density);}
    private Button button(String title,UiTheme theme,Runnable click){
        Button button=new Controls.Key(owner);button.setText(title);button.setTextColor(theme.accent);
        button.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);button.setAllCaps(false);
        button.setMinHeight(dp(48));button.setOnClickListener(v->click.run());return button;
    }
    private final class Watch implements TextWatcher {
        final EditText side;Watch(EditText side){this.side=side;}
        @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
        @Override public void onTextChanged(CharSequence s,int start,int before,int count){if(target==side)abort();}
        @Override public void afterTextChanged(Editable value){}
    }
}
