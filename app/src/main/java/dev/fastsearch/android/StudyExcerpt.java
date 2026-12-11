package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.os.SystemClock;
import java.util.UUID;

/** One-shot in-app draft. The intent never contains the source filename, path, or text. */
final class StudyExcerpt {
    static final String TOKEN="study.excerpt.token";
    private static final int MAX=1400;
    private static String token,pending;
    private static long expires;
    private StudyExcerpt(){}
    static String fromPreview(CharSequence text){
        if(text==null||text.length()==0)return "";
        int end=Math.min(MAX,text.length());
        if(end>0&&Character.isHighSurrogate(text.charAt(end-1)))end--;
        return text.subSequence(0,end).toString().trim();
    }
    static synchronized Intent prepare(Activity owner,String text){
        String bounded=fromPreview(text);
        if(bounded.isEmpty())return null;
        token=UUID.randomUUID().toString();pending=bounded;expires=SystemClock.elapsedRealtime()+20_000;
        String issued=token;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(()->discard(issued),20_000);
        return new Intent(owner,StudyActivity.class).putExtra(TOKEN,issued);
    }
    static synchronized String take(Intent request){
        String match=request==null?null:request.getStringExtra(TOKEN);
        if(match==null||!match.equals(token))return null;
        String text=SystemClock.elapsedRealtime()<expires?pending:null;
        discard(match);return text;
    }
    private static synchronized void discard(String match){
        if(match.equals(token)){token=null;pending=null;expires=0;}
    }
}
