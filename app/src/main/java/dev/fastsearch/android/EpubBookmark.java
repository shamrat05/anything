package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** Bounded local reading marks. No stored book path, title, chapter text, or URI. */
final class EpubBookmark {
    private static final int MAX=32;
    static final class Mark {
        final int chapter,scroll;
        Mark(int chapter,int scroll){this.chapter=chapter;this.scroll=scroll;}
    }
    private EpubBookmark(){}
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("epub-reading-marks",Context.MODE_PRIVATE);}
    private static String key(String identity){
        try{
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex=new StringBuilder(64);
            for(byte b:bytes){hex.append(Character.forDigit((b&255)>>>4,16));hex.append(Character.forDigit(b&15,16));}
            return hex.toString();
        }catch(java.security.NoSuchAlgorithmException unsupported){return null;}
    }
    static Mark read(Context c,String identity){
        String key=key(identity);
        if(key==null)return null;
        String value=prefs(c).getString(key,"");
        if(value.length()>60)return null;
        String[] fields=value.split(":",-1);
        if(fields.length!=3)return null;
        try{
            int chapter=Integer.parseInt(fields[1]),scroll=Integer.parseInt(fields[2]);
            return chapter>=0&&chapter<600&&scroll>=0?new Mark(chapter,scroll):null;
        }catch(NumberFormatException invalid){return null;}
    }
    static synchronized void write(Context c,String identity,int chapter,int scroll){
        String key=key(identity);
        if(key==null||chapter<0||chapter>=600||scroll<0)return;
        SharedPreferences prefs=prefs(c);
        Map<String,?> all=prefs.getAll();
        SharedPreferences.Editor editor=prefs.edit();
        if(all.size()>=MAX&&!all.containsKey(key)){
            String oldest=null;long time=Long.MAX_VALUE;
            for(Map.Entry<String,?> mark:all.entrySet()){
                String value=String.valueOf(mark.getValue());
                int divider=value.indexOf(':');
                long stamp=0;
                if(divider>0&&divider<18)try{stamp=Long.parseLong(value.substring(0,divider));}catch(NumberFormatException ignored){}
                if(stamp<time){time=stamp;oldest=mark.getKey();}
            }
            if(oldest!=null)editor.remove(oldest);
        }
        editor.putString(key,System.currentTimeMillis()+":"+chapter+":"+scroll).apply();
    }
}
