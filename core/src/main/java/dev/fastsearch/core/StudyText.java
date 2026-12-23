package dev.fastsearch.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Bounded strict two-column card interchange, independent of Android. */
public final class StudyText {
    public static final int MAX_ROWS=50_000, MAX_FIELD=4096, MAX_BYTES=16*1024*1024;
    private StudyText(){}
    public static final class Card {
        public final String front,back;
        public Card(String front,String back)throws IOException{
            this.front=field(front);this.back=field(back);
        }
        @Override public boolean equals(Object o){
            return o instanceof Card&&front.equals(((Card)o).front)&&back.equals(((Card)o).back);
        }
        @Override public int hashCode(){return Objects.hash(front,back);}
    }
    static String field(String value)throws IOException{
        if(value==null||value.trim().isEmpty())throw new IOException("Both front and back are required.");
        if(value.length()>MAX_FIELD)throw new IOException("Each side must be 4,096 characters or fewer.");
        for(int at=0;at<value.length();){
            int cp=value.codePointAt(at);at+=Character.charCount(cp);
            if((cp<32&&cp!='\n'&&cp!='\r'&&cp!='\t')||(cp>=0xd800&&cp<=0xdfff))
                throw new IOException("Unsupported control character or malformed Unicode in card text.");
        }
        return value;
    }
    public static List<Card> decode(byte[] data,char separator,boolean header)throws IOException{
        if(separator!=','&&separator!='\t')throw new IOException("Choose CSV or TSV.");
        return decodeRecords(utf8(data),separator,header);
    }
    private static String utf8(byte[] data)throws IOException{
        if(data.length>MAX_BYTES)throw new IOException("The source exceeds 16 MiB. Split it into smaller files.");
        if(data.length>=4&&data[0]=='P'&&data[1]=='K'&&(data[2]==3&&data[3]==4
                ||data[2]==5&&data[3]==6||data[2]==7&&data[3]==8))
            throw new IOException("Choose a UTF-8 CSV or TSV card file, not an archive.");
        String text;
        try{text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();}
        catch(CharacterCodingException invalid){throw new IOException("Choose a valid UTF-8 card file.",invalid);}
        return text.startsWith("\ufeff")?text.substring(1):text;
    }
    private static List<Card> decodeRecords(String text,char separator,boolean header)throws IOException{
        final int START=0,BARE=1,QUOTED=2,ENDED=3;
        int state=START,row=1;boolean skipFirst=header;
        String front=null;StringBuilder field=new StringBuilder();List<Card> cards=new ArrayList<>();
        for(int i=0;i<=text.length();i++){
            if((i&8191)==0&&Thread.currentThread().isInterrupted())throw new IOException("Import canceled.");
            boolean eof=i==text.length();
            char ch=eof?'\n':text.charAt(i);
            if(state==QUOTED){
                if(eof)throw at(row,"Unclosed quotes.");
                if(ch=='"'){
                    if(i+1<text.length()&&text.charAt(i+1)=='"'){field.append(ch);i++;}
                    else state=ENDED;
                }else field.append(ch);
            }else if(ch==separator){
                if(front!=null)throw at(row,"Use exactly two columns: front and back.");
                front=field.toString();field.setLength(0);state=START;
            }else if(ch=='\r'||ch=='\n'){
                if(ch=='\r'&&i+1<text.length()&&text.charAt(i+1)=='\n')i++;
                if(front!=null||field.length()>0||state!=START){
                    if(front==null)throw at(row,"The second (back) field is missing.");
                    if(skipFirst){
                        if(!front.trim().equalsIgnoreCase("front")||!field.toString().trim().equalsIgnoreCase("back"))
                            throw at(row,"The header must be front and back.");
                        skipFirst=false;
                    }else{
                        try{cards.add(new Card(front,field.toString()));}
                        catch(IOException invalid){throw at(row,invalid.getMessage());}
                        if(cards.size()>MAX_ROWS)throw at(row,"Import at most 50,000 cards at once.");
                    }
                }
                front=null;field.setLength(0);state=START;row++;
            }else{
                if(state==ENDED)throw at(row,"Expected a delimiter or end of record after closing quotes.");
                if(ch=='"'){
                    if(state!=START)throw at(row,"Quotes inside an unquoted field are not supported.");
                    state=QUOTED;
                }else{field.append(ch);state=BARE;}
            }
            if(field.length()>MAX_FIELD)throw at(row,"A card side exceeds 4,096 characters.");
        }
        if(cards.isEmpty())throw new IOException("No cards found. Use two columns with a front and a back.");
        return Collections.unmodifiableList(cards);
    }
    private static IOException at(int row,String issue){return new IOException("Record "+row+": "+issue);}
    public static byte[] exportTsv(List<Card> cards)throws IOException{
        if(cards.isEmpty())throw new IOException("This deck has no cards to export.");
        if(cards.size()>MAX_ROWS)throw new IOException("This deck exceeds the 50,000-card export limit.");
        byte[] header="front\tback\n".getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();out.write(header,0,header.length);
        for(Card c:cards){
            if(Thread.currentThread().isInterrupted())throw new IOException("Export canceled.");
            byte[] row=(quotes(c.front)+'\t'+quotes(c.back)+'\n').getBytes(StandardCharsets.UTF_8);
            if(out.size()+row.length>MAX_BYTES)throw new IOException("This deck exceeds the 16 MiB text copy limit.");
            out.write(row,0,row.length);
        }
        return out.toByteArray();
    }
    private static String quotes(String value){return "\""+value.replace("\"","\"\"")+"\"";}
}
