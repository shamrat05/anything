package dev.fastsearch.android;

import java.util.Locale;

/** Only ordinary, visible folders below the current user's primary shared storage. */
final class WidgetFolderRules {
    private WidgetFolderRules(){}
    static boolean allowed(String root,String candidate){
        if(root==null||!root.startsWith("/")||root.endsWith("/")||candidate==null
                ||candidate.length()>4096||candidate.indexOf('\0')>=0)return false;
        if(candidate.equals(root))return true;
        if(!candidate.startsWith(root+"/")||candidate.endsWith("/"))return false;
        String relative=candidate.substring(root.length()+1);
        String[] segments=relative.split("/",-1);
        if(segments.length>64||segments[0].toLowerCase(Locale.ROOT).equals("android"))return false;
        for(String segment:segments)if(segment.isEmpty()||segment.startsWith("."))return false;
        return true;
    }
}
