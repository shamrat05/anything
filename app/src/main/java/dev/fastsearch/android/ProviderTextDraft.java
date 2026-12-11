package dev.fastsearch.android;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Passive UTF-8 draft format shared by the UI and bounded provider reads. */
final class ProviderTextDraft {
    static final int MAX_BYTES=128*1024;
    private final byte[] fingerprint;
    private final boolean bom;
    final String text;
    private ProviderTextDraft(byte[] bytes)throws IOException{
        bom=bytes.length>=3&&(bytes[0]&255)==239&&(bytes[1]&255)==187&&(bytes[2]&255)==191;
        int offset=bom?3:0;
        try{text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes,offset,bytes.length-offset)).toString();}
        catch(CharacterCodingException bad){throw new IOException("Only valid UTF-8 plain text can be edited.",bad);}
        validate(text);
        try{fingerprint=MessageDigest.getInstance("SHA-256").digest(bytes);}
        catch(NoSuchAlgorithmException impossible){throw new IOException("Could not verify the original text.",impossible);}
    }
    static ProviderTextDraft read(InputStream input,int length,Runnable guard)throws IOException{
        if(length<0||length>MAX_BYTES)throw new IOException("Choose a UTF-8 text file up to 128 KiB.");
        byte[] data=new byte[length];
        for(int at=0;at<length;){
            guard.run();
            int n=input.read(data,at,Math.min(length-at,16384));
            if(n<=0)throw new IOException("The provider text did not match its reported size.");
            at+=n;
        }
        guard.run();
        if(input.read()!=-1)throw new IOException("The provider text did not match its reported size.");
        guard.run();
        return new ProviderTextDraft(data);
    }
    boolean sameSource(ProviderTextDraft other){return MessageDigest.isEqual(fingerprint,other.fingerprint);}
    byte[] revise(String value)throws IOException{
        if(text.equals(value))throw new IOException("Make a change before saving a revised copy.");
        validate(value);
        try{
            ByteBuffer encoded=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            int prefix=bom?3:0;
            if(encoded.remaining()>MAX_BYTES-prefix)throw new IOException("Keep the revised copy at 128 KiB or less.");
            byte[] result=new byte[prefix+encoded.remaining()];
            if(bom){result[0]=(byte)239;result[1]=(byte)187;result[2]=(byte)191;}
            encoded.get(result,prefix,encoded.remaining());
            return result;
        }catch(CharacterCodingException bad){throw new IOException("The revised text contains invalid Unicode.",bad);}
    }
    private static void validate(String value)throws IOException{
        if(value.length()>MAX_BYTES)throw new IOException("Keep the revised copy at 128 KiB or less.");
        for(int i=0;i<value.length();){
            int cp=value.codePointAt(i);i+=Character.charCount(cp);
            if((Character.isISOControl(cp)&&cp!='\n'&&cp!='\r'&&cp!='\t')||cp>=0xd800&&cp<=0xdfff)
                throw new IOException("The text contains unsupported control characters.");
        }
    }
    static String copyName(String name){
        int dot=name.toLowerCase(java.util.Locale.ROOT).endsWith(".txt")?name.length()-4:name.length();
        if(dot<1)return "Revised copy.txt";
        int end=Math.min(dot,97);
        if(end<dot&&Character.isHighSurrogate(name.charAt(end-1)))end--;
        return name.substring(0,end)+" (revised).txt";
    }
}
