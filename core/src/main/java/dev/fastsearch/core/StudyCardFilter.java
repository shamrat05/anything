package dev.fastsearch.core;

import java.text.Normalizer;
import java.util.Locale;

/** Literal, locale-independent search of a single local deck; no regex, wildcard, or query syntax. */
public final class StudyCardFilter {
    public static final int MAX_QUERY=120;
    private final String needle;
    private StudyCardFilter(String query){needle=fold(query);}
    public static StudyCardFilter of(String query){
        String text=query==null?"":query.trim();
        if(text.length()>MAX_QUERY)throw new IllegalArgumentException("Use up to 120 characters.");
        return new StudyCardFilter(text);
    }
    public boolean isEmpty(){return needle.isEmpty();}
    public boolean matches(String front,String back){
        return needle.isEmpty()||fold(front).contains(needle)||fold(back).contains(needle);
    }
    private static String fold(String value){
        return value==null?"":Normalizer.normalize(value,Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
}
