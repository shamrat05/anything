package dev.fastsearch.android;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic suggestions only. Matching never authorizes attachment or opening a path. */
final class SubtitleNameMatch {
    private static final Pattern EPISODE=Pattern.compile("(?:^| )(?:s([0-9]{1,2}) ?e([0-9]{1,3})|([0-9]{1,2}) ?x ?([0-9]{1,3}))(?= |$)");
    private static final Pattern RELEASE=Pattern.compile("(?:480p|576p|720p|1080[pi]|1440p|2160p|4320p|4k|hdr10|hdr|sdr|uhd|web|webdl|webrip|dl|bluray|bdrip|hdtv|remux|x264|x265|h264|h265|avc|hevc|av1|aac|ddp|atmos|proper|repack|multi)(?: (?:480p|576p|720p|1080[pi]|1440p|2160p|4320p|4k|hdr10|hdr|sdr|uhd|web|webdl|webrip|dl|bluray|bdrip|hdtv|remux|x264|x265|h264|h265|avc|hevc|av1|aac|ddp|atmos|proper|repack|multi))*");
    private static final Set<String> TWO=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(Locale.getISOLanguages())));
    private static final Set<String> THREE=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "eng","ben","hin","spa","fra","fre","deu","ger","ara","por","jpn","kor","zho","chi",
            "rus","tur","tha","ind","ita","nld","dut","swe","pol","urd","vie","fas","per","msa","may","fil")));
    private static final Set<String> LANG_NAMES=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "english","bangla","bengali","hindi","spanish","french","german","arabic","portuguese",
            "japanese","korean","chinese","russian","turkish","thai","indonesian","italian","urdu","vietnamese")));
    private static final Set<String> REGION_SUFFIX=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "pt-br","pt-pt","en-us","en-gb","es-es","es-419","es-mx","zh-cn","zh-tw","zh-hans","zh-hant","bn-bd","bn-in")));
    static final int EXPLICIT_ONLY=1,EXACT=2;

    static final class Match {
        final int score;
        final String language;
        Match(int score,String language){this.score=score;this.language=language;}
    }
    private SubtitleNameMatch(){}
    static boolean safeName(String value){
        if(value==null||value.isEmpty()||value.length()>255||value.startsWith("."))return false;
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            if(c=='/'||c=='\\'||Character.isISOControl(c)||c==0xfeff||c==0x061c||c==0x200e||c==0x200f
                    ||c>=0x202a&&c<=0x202e||c>=0x2066&&c<=0x2069)return false;
        }
        return true;
    }
    static Match match(String videoName,String subtitleName){
        if(!safeName(videoName)||!safeName(subtitleName))return null;
        int vd=videoName.lastIndexOf('.'),sd=subtitleName.lastIndexOf('.');
        if(vd<1||sd<1)return null;
        String ext=subtitleName.substring(sd+1).toLowerCase(Locale.ROOT);
        if(!"srt".equals(ext)&&!"vtt".equals(ext))return null;
        String raw=subtitleName.substring(0,sd);
        String video=normal(videoName.substring(0,vd));
        String candidate=normal(raw);
        if(video.isEmpty()||candidate.isEmpty())return null;
        if(video.equals(candidate))return new Match(EXACT,"");
        String language="";
        for(int i=0;i<3;i++){
            int dot=lastDelimiter(raw);
            if(dot<1||dot==raw.length()-1)break;
            String suffix=raw.substring(dot+1).toLowerCase(Locale.ROOT);
            if("forced".equals(suffix)||"sdh".equals(suffix)||"cc".equals(suffix)){
                raw=raw.substring(0,dot);
            }else if(language.isEmpty()){
                String selected=languageSuffix(suffix);
                if(selected==null)break;
                language=selected;
                raw=raw.substring(0,dot);
            }else break;
            candidate=normal(raw);
            if(video.equals(candidate))return new Match(EXACT,language);
        }
        Episode a=episode(video),b=episode(candidate);
        // A weaker match needs the same complete series title and precise season/episode, and
        // may ignore only recognized encoding/release decorations. Never matches arbitrary titles.
        if(a!=null&&b!=null&&a.season==b.season&&a.episode==b.episode&&a.title.equals(b.title))
            return new Match(EXPLICIT_ONLY,language);
        return null;
    }
    private static String languageSuffix(String value){
        String name=Normalizer.normalize(value,Normalizer.Form.NFC);
        switch(name){
            case "বাংলা":case "বাংলা-ভারত":return "bn";
            case "हिन्दी":case "हिंदी":return "hi";
            case "العربية":return "ar";
            case "اردو":return "ur";
            case "中文":return "zh";
            case "日本語":return "ja";
            case "한국어":return "ko";
            default:return TWO.contains(name)||THREE.contains(name)||LANG_NAMES.contains(name)||REGION_SUFFIX.contains(name)
                    ?name:null;
        }
    }
    private static int lastDelimiter(String raw){
        return Math.max(raw.lastIndexOf('.'),Math.max(raw.lastIndexOf('_'),raw.lastIndexOf(' ')));
    }
    private static String normal(String raw){
        String standard=Normalizer.normalize(raw,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder out=new StringBuilder(standard.length());
        for(int offset=0;offset<standard.length();){
            int point=standard.codePointAt(offset);offset+=Character.charCount(point);
            int digit=Character.getType(point)==Character.DECIMAL_DIGIT_NUMBER?Character.digit(point,10):-1;
            if(digit>=0)out.append((char)('0'+digit));else out.appendCodePoint(point);
        }
        return out.toString().replaceAll("[^\\p{L}\\p{N}\\p{M}]+"," ").trim();
    }
    private static Episode episode(String value){
        Matcher m=EPISODE.matcher(value);
        if(!m.find()||m.start()==0)return null;
        String title=value.substring(0,m.start());
        String tail=value.substring(m.end()).trim();
        if(!tail.isEmpty()&&!RELEASE.matcher(tail).matches())return null;
        return new Episode(title,Integer.parseInt(m.group(m.group(1)==null?3:1)),Integer.parseInt(m.group(m.group(1)==null?4:2)));
    }
    private static final class Episode {
        final String title;
        final int season,episode;
        Episode(String title,int season,int episode){this.title=title;this.season=season;this.episode=episode;}
    }
}
