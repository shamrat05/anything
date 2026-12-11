package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Bounded, complete Unicode text; never edits a lossy or truncated preview. */
final class TextEditDocument {
    static final int MAX_BYTES = 256 * 1024;
    private static final byte[] NONE = new byte[0], UTF8_BOM = {(byte)0xef,(byte)0xbb,(byte)0xbf};
    private static final byte[] LE_BOM = {(byte)0xff,(byte)0xfe}, BE_BOM = {(byte)0xfe,(byte)0xff};
    private static final String TYPES = "|txt|text|md|markdown|rst|adoc|xml|json|jsonl|csv|tsv|html|htm|xhtml|css|scss|sass|less|js|mjs|cjs|jsx|ts|tsx|vue|svelte|yaml|yml|toml|ini|cfg|conf|properties|env|log|sql|py|pyw|sh|bash|zsh|fish|ps1|bat|cmd|rb|php|pl|lua|c|h|cc|cpp|hpp|cs|java|kt|kts|go|rs|swift|dart|gradle|ktm|r|v|hs|clj|cljs|ex|exs|svg|srt|vtt|ass|m3u|m3u8|";

    final String text;
    private final Charset charset;
    private final byte[] bom;
    private final String newline;
    private TextEditDocument(String text,Charset charset,byte[] bom,String newline){
        this.text=text;this.charset=charset;this.bom=bom;this.newline=newline;
    }

    static boolean supports(String name){
        if(name==null||name.isEmpty()||name.indexOf('/')>=0||name.indexOf('\\')>=0) return false;
        String key=name.toLowerCase(Locale.ROOT);
        if(Arrays.asList("makefile","dockerfile","license","readme","changelog",".gitignore",".gitattributes",".editorconfig",".env").contains(key))return true;
        String ext=extension(key);
        return !ext.isEmpty()&&ext.indexOf('|')<0&&TYPES.contains("|"+ext+"|");
    }

    static String suggestedName(String filename){
        int dot=filename.lastIndexOf('.');
        // Leading-dot configuration files should not mutate the original config by name.
        if(dot<=0||dot==filename.length()-1)return filename+" - edited.txt";
        return filename.substring(0,dot)+" - edited"+filename.substring(dot);
    }

    static boolean validDestinationName(String original,String selected){
        return selected!=null&&!selected.equalsIgnoreCase(original)
                && extension(suggestedName(original)).equals(extension(selected));
    }

    private static String extension(String filename){
        int dot=filename.lastIndexOf('.');
        return dot<0?"":filename.substring(dot+1).toLowerCase(Locale.ROOT);
    }

    static TextEditDocument decode(byte[] bytes)throws IOException{
        if(bytes.length>MAX_BYTES)throw new IOException("Built-in editing is limited to 256 KiB. The original was not changed.");
        Charset charset=StandardCharsets.UTF_8;byte[] bom=NONE;
        if(starts(bytes,UTF8_BOM))bom=UTF8_BOM;
        else if(starts(bytes,LE_BOM)){charset=StandardCharsets.UTF_16LE;bom=LE_BOM;}
        else if(starts(bytes,BE_BOM)){charset=StandardCharsets.UTF_16BE;bom=BE_BOM;}
        String raw;
        try{raw=charset.newDecoder().decode(ByteBuffer.wrap(bytes,bom.length,bytes.length-bom.length)).toString();}
        catch(CharacterCodingException invalid){throw new IOException("This editor supports UTF-8 and UTF-16 files with a byte-order mark.",invalid);}
        rejectControls(raw);
        String newline=null;StringBuilder display=new StringBuilder(raw.length());
        for(int i=0;i<raw.length();i++){
            char c=raw.charAt(i);
            if(c=='\r'||c=='\n'){
                String found=c=='\r'?"\r":"\n";
                if(c=='\r'&&i+1<raw.length()&&raw.charAt(i+1)=='\n'){found="\r\n";i++;}
                if(newline!=null&&!newline.equals(found))
                    throw new IOException("This file mixes line endings. Editing it here could change its formatting.");
                newline=found;display.append('\n');
            }else display.append(c);
        }
        return new TextEditDocument(display.toString(),charset,bom,newline==null?"\n":newline);
    }

    byte[] encode(String display)throws IOException{
        String normalized=display.replace("\r\n","\n").replace('\r','\n');
        rejectControls(normalized);
        if(normalized.length()>MAX_BYTES)throw new IOException("The edited copy is larger than 256 KiB.");
        ByteBuffer encoded=charset.newEncoder().encode(CharBuffer.wrap(
                "\n".equals(newline)?normalized:normalized.replace("\n",newline)));
        if(encoded.remaining()>MAX_BYTES-bom.length)throw new IOException("The edited copy is larger than 256 KiB.");
        byte[] output=new byte[bom.length+encoded.remaining()];System.arraycopy(bom,0,output,0,bom.length);
        encoded.get(output,bom.length,encoded.remaining());return output;
    }

    String metadata(){
        String style="\r\n".equals(newline)?"CRLF":"\r".equals(newline)?"CR":"LF";
        return charset.name()+"  •  "+style;
    }

    private static boolean starts(byte[] bytes,byte[] prefix) {
        if(bytes.length<prefix.length)return false;
        for(int i=0;i<prefix.length;i++)if(bytes[i]!=prefix[i])return false;
        return true;
    }

    private static void rejectControls(String text)throws IOException{
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);
            if((c<0x20&&c!='\t'&&c!='\n'&&c!='\r')||c==0x7f)
                throw new IOException("This file contains binary data or unsupported control characters.");
        }
    }
}
