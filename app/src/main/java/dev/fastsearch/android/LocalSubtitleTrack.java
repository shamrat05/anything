package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only bounded caption data. The video clock (not elapsed real time) drives cue lookup. */
final class LocalSubtitleTrack {
    static final int MAX_BYTES=2*1024*1024,MAX_CUES=12_000,MAX_OFFSET_MILLIS=10*60*1000;
    private static final int MAX_LINE=8192,MAX_CUE_CHARS=4096,MAX_CUE_LINES=12,MAX_ACTIVE=3;
    private static final long MAX_CUE_TIME=72L*60*60*1000;
    private static final String TIME="[0-5][0-9]:[0-5][0-9]";
    private static final String S="(?:[0-9]{1,3}:)"+TIME+",[0-9]{3}";
    private static final String V="(?:[0-9]{2,3}:)?"+TIME+"\\.[0-9]{3}";
    private static final Pattern SRT=Pattern.compile("^("+S+")[ \\t]+-->[ \\t]+("+S+")(?:[ \\t]+X1:[0-9]+[ \\t]+X2:[0-9]+[ \\t]+Y1:[0-9]+[ \\t]+Y2:[0-9]+)?[ \\t]*$");
    private static final Pattern VTT=Pattern.compile("^("+V+")[ \\t]+-->[ \\t]+("+V+")(?:[ \\t]+[^<>]{1,256})?[ \\t]*$");
    interface Guard {void check()throws IOException;}
    static final class Cue {
        final long start,end;
        final String text;
        final int ordinal;
        Cue(long start,long end,String text,int ordinal){this.start=start;this.end=end;this.text=text;this.ordinal=ordinal;}
    }
    static final class Frame {
        final int id;
        private final Cue[] active;
        final long nextAt;
        Frame(int id,Cue[] active,long nextAt){this.id=id;this.active=active;this.nextAt=nextAt;}
        int cueCount(){return active.length;}
        Cue cueAt(int index){return active[index];}
        String text(){
            StringBuilder text=new StringBuilder();
            for(Cue cue:active) {
                if(text.length()>0)text.append('\n');
                text.append(cue.text);
            }
            return text.toString();
        }
    }
    private static final Cue[] NO_CUES=new Cue[0];
    final List<Cue> cues;
    private final long[] edges;
    private final Cue[][] cueSets;
    private final byte[] playbackKey;
    private LocalSubtitleTrack(List<Cue> source,Guard guard)throws IOException{
        cues=Collections.unmodifiableList(new ArrayList<>(source));
        // Compute off the UI thread while parsing. Timing, cue order and rendered text
        // identify a track independently of its filename, local authority or encoding.
        MessageDigest fingerprint;
        try{fingerprint=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException unavailable){throw new IOException("Couldn’t identify this subtitle.",unavailable);}
        ByteBuffer header=ByteBuffer.allocate(Long.BYTES*2+Integer.BYTES);
        Edge[] events=new Edge[cues.size()*2];
        for(int i=0;i<cues.size();i++) {
            guard.check();
            Cue cue=cues.get(i);
            byte[] display=cue.text.getBytes(StandardCharsets.UTF_8);
            header.clear();header.putLong(cue.start).putLong(cue.end).putInt(display.length);
            fingerprint.update(header.array());fingerprint.update(display);
            events[i*2]=new Edge(cue.start,cue,true);events[i*2+1]=new Edge(cue.end,cue,false);
        }
        playbackKey=fingerprint.digest();
        Arrays.sort(events,Comparator.comparingLong(event->event.at));
        long[] boundaries=new long[events.length];
        Cue[][] snapshots=new Cue[events.length][];
        TreeSet<Cue> active=new TreeSet<>(Comparator.comparingLong((Cue cue)->cue.start).thenComparingInt(cue->cue.ordinal));
        int count=0;
        for(int i=0;i<events.length;){
            guard.check();
            long moment=events[i].at;
            do{
                Edge event=events[i++];
                if(event.add)active.add(event.cue);else active.remove(event.cue);
            }while(i<events.length&&events[i].at==moment);
            Cue[] visible=active.isEmpty()?NO_CUES:new Cue[Math.min(MAX_ACTIVE,active.size())];
            int next=0;
            for(Cue cue:active){if(next==visible.length)break;visible[next++]=cue;}
            boundaries[count]=moment;snapshots[count]=visible;count++;
        }
        edges=Arrays.copyOf(boundaries,count);cueSets=Arrays.copyOf(snapshots,count);
    }
    private static final class Edge {
        final long at;final Cue cue;final boolean add;
        Edge(long at,Cue cue,boolean add){this.at=at;this.cue=cue;this.add=add;}
    }

    boolean samePlaybackAs(LocalSubtitleTrack other){
        return other!=null&&Arrays.equals(playbackKey,other.playbackKey);
    }

    static int offset(int milliseconds){return Math.max(-MAX_OFFSET_MILLIS,Math.min(MAX_OFFSET_MILLIS,milliseconds));}
    Frame frameAt(long playback,int offset){
        if(playback<0||playback>MAX_CUE_TIME+MAX_OFFSET_MILLIS)return new Frame(-1,NO_CUES,Long.MAX_VALUE);
        int adjusted=offset(offset);
        long position=playback-adjusted;
        int found=Arrays.binarySearch(edges,position);
        int index=found>=0?found:-found-2;
        long next=index+1<edges.length?edges[index+1]+adjusted:Long.MAX_VALUE;
        return new Frame(index,index<0?NO_CUES:cueSets[index],next);
    }
    static long wallDelay(long playback,long next,float speed){
        if(next==Long.MAX_VALUE)return 250;
        float multiplier=Float.isFinite(speed)&&speed>0?speed:1;
        long until=Math.max(0,next-playback);
        return Math.max(16,Math.min(250,(long)Math.ceil(until/(double)multiplier)));
    }

    static LocalSubtitleTrack read(InputStream input,Guard guard)throws IOException{
        return read(input,guard,false);
    }
    static LocalSubtitleTrack readSrt(InputStream input,Guard guard)throws IOException{
        return read(input,guard,true);
    }
    private static LocalSubtitleTrack read(InputStream input,Guard guard,boolean requireSrt)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream(16*1024);
        byte[] buffer=new byte[8192];
        while(true){
            guard.check();
            int n=input.read(buffer,0,Math.min(buffer.length,MAX_BYTES-out.size()+1));
            if(n<0)break;
            if(n==0)throw new IOException("The selected subtitle could not be read.");
            if(n>MAX_BYTES-out.size())throw new IOException("Subtitles must be 2 MiB or smaller.");
            out.write(buffer,0,n);
        }
        byte[] raw=out.toByteArray();
        Charset encoding=StandardCharsets.UTF_8;
        int skip=0;
        if(raw.length>=3&&(raw[0]&255)==0xef&&(raw[1]&255)==0xbb&&(raw[2]&255)==0xbf)skip=3;
        else if(raw.length>=2&&(raw[0]&255)==0xff&&(raw[1]&255)==0xfe){skip=2;encoding=StandardCharsets.UTF_16LE;}
        else if(raw.length>=2&&(raw[0]&255)==0xfe&&(raw[1]&255)==0xff){skip=2;encoding=StandardCharsets.UTF_16BE;}
        String decoded;
        try{decoded=encoding.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw,skip,raw.length-skip)).toString();}
        catch(CharacterCodingException invalid){throw new IOException("Use an SRT or WebVTT subtitle saved as UTF-8.");}
        if(decoded.indexOf(0)>=0)throw invalid();
        Lines lines=new Lines(decoded);
        String line=lines.nonblank();
        boolean vtt=line!=null&&(line.equals("WEBVTT")||line.startsWith("WEBVTT ")||line.startsWith("WEBVTT\t"));
        if(vtt){
            if(requireSrt)throw new IOException("The selected provider file was not raw SRT.");
            if(encoding!=StandardCharsets.UTF_8||line.contains("-->"))throw invalid();
            while((line=lines.line())!=null&&!blank(line)){
                guard.check();
                if(line.regionMatches(true,0,"X-TIMESTAMP-MAP",0,15))
                    throw new IOException("This WebVTT needs a streaming timeline; choose a standalone subtitle.");
                if(line.contains("-->"))throw invalid();
            }
            line=lines.nonblank();
        }
        List<Cue> cues=new ArrayList<>();
        int parsedCues=0;
        while(line!=null){
            guard.check();
            if(vtt&&(line.equals("NOTE")||line.startsWith("NOTE ")||line.startsWith("NOTE\t")
                    ||line.equals("STYLE")||line.equals("REGION"))){
                while((line=lines.line())!=null&&!blank(line))guard.check();
                line=lines.nonblank();continue;
            }
            if(!line.contains("-->")){
                if(line.length()>128||!vtt&&!line.trim().matches("[0-9]{1,8}"))throw invalid();
                line=lines.line();
            }
            if(line==null)throw invalid();
            Matcher clock=(vtt?VTT:SRT).matcher(line.trim());
            if(!clock.matches())throw invalid();
            long start=millis(clock.group(1)),end=millis(clock.group(2));
            if(end<=start||end>MAX_CUE_TIME)throw invalid();
            StringBuilder cue=new StringBuilder();
            int cueLines=0;
            while((line=lines.line())!=null&&!blank(line)){
                guard.check();
                if(++cueLines>MAX_CUE_LINES)throw oversizedCue();
                String sanitized=plain(line);
                if(cue.length()+sanitized.length()+1>MAX_CUE_CHARS)throw oversizedCue();
                if(cue.length()>0)cue.append('\n');
                cue.append(sanitized);
            }
            if(++parsedCues>MAX_CUES)throw new IOException("This subtitle contains too many cues.");
            String text=cue.toString().trim();
            if(!text.isEmpty())cues.add(new Cue(start,end,text,cues.size()));
            line=lines.nonblank();
        }
        if(cues.isEmpty())throw new IOException("No readable SRT or WebVTT cues found.");
        return new LocalSubtitleTrack(cues,guard);
    }

    private static long millis(String stamp){
        String[] parts=stamp.replace(',','.').split(":");
        String seconds=parts[parts.length-1];
        long hours=parts.length==3?Integer.parseInt(parts[0]):0;
        return ((hours*60+Integer.parseInt(parts[parts.length-2]))*60+Integer.parseInt(seconds.substring(0,2)))*1000
                +Integer.parseInt(seconds.substring(3));
    }
    private static boolean blank(String line){return line.trim().isEmpty();}
    private static IOException oversizedCue(){return new IOException("A subtitle cue is too large for playback.");}
    private static IOException invalid(){return new IOException("This file is not a supported standalone SRT or WebVTT subtitle.");}
    private static final class Lines{
        final String text;int at;
        Lines(String text){this.text=text;}
        String line()throws IOException{
            if(at>=text.length())return null;
            int start=at;
            while(at<text.length()&&text.charAt(at)!='\r'&&text.charAt(at)!='\n'){
                if(at-start>=MAX_LINE)throw oversizedCue();
                at++;
            }
            String line=text.substring(start,at);
            if(at<text.length()&&text.charAt(at++)=='\r'&&at<text.length()&&text.charAt(at)=='\n')at++;
            return line;
        }
        String nonblank()throws IOException{
            String line;
            while((line=line())!=null&&blank(line)){}
            return line;
        }
    }
    private static String plain(String input){
        StringBuilder display=new StringBuilder();
        // Each delimiter search only resumes past its previous result, even on malformed text.
        int angle=-2,brace=-2,semicolon=-2;
        for(int i=0;i<input.length();i++){
            char c=input.charAt(i);
            if(c=='<'&&i+1<input.length()){
                char after=input.charAt(i+1);
                if(angle==-2||angle>=0&&angle<=i)angle=input.indexOf('>',i+1);
                if(angle>i&&angle-i<=256&&(after=='/'||after=='!'||Character.isLetter(after)
                        ||after>='0'&&after<='9'&&input.substring(i+1,angle).indexOf(':')>=0)){
                    i=angle;continue;
                }
            }
            if(c=='{'&&i+1<input.length()&&input.charAt(i+1)=='\\'){
                if(brace==-2||brace>=0&&brace<=i)brace=input.indexOf('}',i+2);
                if(brace>i&&brace-i<=128){i=brace;continue;}
            }
            if(c=='&'){
                if(semicolon==-2||semicolon>=0&&semicolon<=i)semicolon=input.indexOf(';',i+1);
                if(semicolon>i&&semicolon-i<=8){
                    String value=entity(input.substring(i+1,semicolon));
                    if(value!=null){display.append(value);i=semicolon;continue;}
                }
            }
            if(c=='\t'){display.append(' ');continue;}
            if(Character.isISOControl(c)||c==0xfeff||c==0x061c||c==0x200e||c==0x200f
                    ||c>=0x202a&&c<=0x202e||c>=0x2066&&c<=0x2069)continue;
            display.append(c);
        }
        return display.toString();
    }
    private static String entity(String name){
        switch(name){
            case "amp":return "&";case "lt":return "<";case "gt":return ">";case "quot":return "\"";
            case "apos":return "'";case "nbsp":return " ";case "lrm":case "rlm":return "";
            default:return null;
        }
    }
}
