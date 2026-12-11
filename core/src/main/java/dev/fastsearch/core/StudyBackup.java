package dev.fastsearch.core;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Versioned logical deck backup, not a database, executable SQL, an archive, or an deck package. */
public final class StudyBackup {
    public static final int MAX_BYTES=16*1024*1024,MAX_EVENTS=100_000;
    private static final byte[] MAGIC={'A','N','Y','S','T','U','D','Y'};
    private static final int VERSION=1,DIGEST=32,HEADER=MAGIC.length+4+4+DIGEST;
    private static final long EVENT_BYTES=31, CARD_BYTES=29;
    private StudyBackup(){}
    public static final class Deck {
        public final String name;
        public final List<Card> cards;
        public Deck(String name,List<Card> cards){
            this.name=name;this.cards=Collections.unmodifiableList(new ArrayList<>(cards));
        }
        public int reviewCount(){int n=0;for(Card card:cards)n+=card.reviews.size();return n;}
    }
    public static final class Card {
        public final StudyText.Card text;
        public final long due,revision;
        public final int rung;
        public final List<Review> reviews;
        public Card(StudyText.Card text,long due,int rung,long revision,List<Review> reviews){
            this.text=text;this.due=due;this.rung=rung;this.revision=revision;
            this.reviews=Collections.unmodifiableList(new ArrayList<>(reviews));
        }
    }
    public static final class Review {
        public final long time,beforeDue,afterDue;
        public final int version,beforeRung,afterRung;
        public final StudySchedule.Choice rating;
        public Review(long time,StudySchedule.Choice rating,int version,int beforeRung,long beforeDue,int afterRung,long afterDue){
            this.time=time;this.rating=rating;this.version=version;this.beforeRung=beforeRung;this.beforeDue=beforeDue;
            this.afterRung=afterRung;this.afterDue=afterDue;
        }
    }
    public static boolean validName(String name){
        if(name==null||name.isEmpty()||name.length()>72||!name.equals(name.trim()))return false;
        for(int i=0;i<name.length();){
            int cp=name.codePointAt(i);i+=Character.charCount(cp);
            if(Character.isISOControl(cp)||(cp>=0xd800&&cp<=0xdfff))return false;
        }
        return true;
    }
    public static void checkSize(long utf8TextBytes,long cards,long events)throws IOException{
        if(utf8TextBytes<0||utf8TextBytes>MAX_BYTES||cards<0||cards>StudyText.MAX_ROWS||events<0||events>MAX_EVENTS
                ||utf8TextBytes+cards*CARD_BYTES+events*EVENT_BYTES+HEADER+296>MAX_BYTES)
            throw new IOException("The deck exceeds the limit of 16 MiB, 2,000 cards or 100,000 reviews. No data was changed.");
    }
    public static void validate(Deck deck)throws IOException{
        if(!validName(deck.name)||deck.cards.size()>StudyText.MAX_ROWS)throw invalid();
        Set<StudyText.Card> unique=new HashSet<>();long count=0,size=0;
        for(Card card:deck.cards){
            canceled();
            if(card==null||card.text==null||!unique.add(card.text)||card.due<0||card.rung<0
                    ||card.rung>StudySchedule.MAX_RUNG||card.revision<card.reviews.size()||card.revision==Long.MAX_VALUE)
                throw invalid();
            count+=card.reviews.size();
            size+=card.text.front.getBytes(StandardCharsets.UTF_8).length+card.text.back.getBytes(StandardCharsets.UTF_8).length;
            checkSize(size,deck.cards.size(),count);
            Review previous=null;
            for(Review review:card.reviews){
                canceled();
                if(review==null||review.rating==null||review.version!=StudySchedule.VERSION||review.beforeDue<0
                        ||review.time<review.beforeDue
                        ||previous!=null&&(previous.afterDue!=review.beforeDue||previous.afterRung!=review.beforeRung
                                          ||review.time<previous.time)
                        ||previous==null&&review.beforeRung!=0)throw invalid();
                StudySchedule.Next expected;
                try{expected=StudySchedule.after(review.beforeRung,review.rating,review.time);}
                catch(RuntimeException problem){throw invalid();}
                if(expected.due!=review.afterDue||expected.rung!=review.afterRung)throw invalid();
                previous=review;
            }
            if(previous==null&&card.rung!=0||previous!=null&&(previous.afterDue!=card.due||previous.afterRung!=card.rung))
                throw invalid();
        }
    }

    public static byte[] encode(Deck deck)throws IOException{
        validate(deck);
        long bytes=HEADER+8+deck.name.getBytes(StandardCharsets.UTF_8).length;
        for(Card card:deck.cards){
            canceled();
            bytes+=CARD_BYTES+card.text.front.getBytes(StandardCharsets.UTF_8).length
                    +card.text.back.getBytes(StandardCharsets.UTF_8).length+EVENT_BYTES*card.reviews.size();
        }
        if(bytes>MAX_BYTES)throw invalid();
        ByteBuffer out=ByteBuffer.allocate((int)bytes);
        out.position(HEADER);
        string(out,deck.name);out.putInt(deck.cards.size());
        for(Card card:deck.cards){
            canceled();string(out,card.text.front);string(out,card.text.back);
            out.putLong(card.due).put((byte)card.rung).putLong(card.revision).putInt(card.reviews.size());
            for(Review event:card.reviews){
                canceled();
                out.putLong(event.time).put((byte)event.rating.ordinal()).putInt(event.version)
                        .put((byte)event.beforeRung).putLong(event.beforeDue).put((byte)event.afterRung).putLong(event.afterDue);
            }
        }
        if(out.hasRemaining())throw invalid();
        byte[] digest=sha(out.array(),HEADER,out.capacity()-HEADER);
        out.position(0);out.put(MAGIC).putInt(VERSION).putInt(out.capacity()-HEADER).put(digest);
        return out.array();
    }
    public static Deck decode(byte[] backup)throws IOException{
        if(backup==null||backup.length<HEADER||backup.length>MAX_BYTES)throw invalid();
        ByteBuffer frame=ByteBuffer.wrap(backup);byte[] marker=new byte[MAGIC.length],digest=new byte[DIGEST];
        frame.get(marker);
        if(!Arrays.equals(marker,MAGIC))throw new IOException("This is not an Anything Study backup.");
        if(frame.getInt()!=VERSION)throw new IOException("Unsupported Study backup version. The file was not restored.");
        int length=frame.getInt();frame.get(digest);
        if(length!=frame.remaining()||!MessageDigest.isEqual(digest,sha(backup,HEADER,length)))
            throw new IOException("The backup is incomplete or its checksum does not match.");
        canceled();
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(backup,HEADER,length))){
            String name=string(in,72);int cardCount=in.readInt(),events=0;
            if(cardCount<0||cardCount>StudyText.MAX_ROWS||cardCount>in.available()/CARD_BYTES)throw invalid();
            List<Card> cards=new ArrayList<>(cardCount);
            StudySchedule.Choice[] ratings=StudySchedule.Choice.values();
            for(int i=0;i<cardCount;i++){
                canceled();
                StudyText.Card text=new StudyText.Card(string(in,StudyText.MAX_FIELD),string(in,StudyText.MAX_FIELD));
                long due=in.readLong();int rung=in.readUnsignedByte();long revision=in.readLong();
                int total=in.readInt();
                if(total<0||total>MAX_EVENTS-events||total>in.available()/EVENT_BYTES)throw invalid();
                events+=total;List<Review> reviews=new ArrayList<>(total);
                for(int j=0;j<total;j++){
                    canceled();
                    long time=in.readLong();int choice=in.readUnsignedByte();int version=in.readInt();
                    if(choice>=ratings.length)throw invalid();
                    reviews.add(new Review(time,ratings[choice],version,in.readUnsignedByte(),in.readLong(),
                            in.readUnsignedByte(),in.readLong()));
                }
                cards.add(new Card(text,due,rung,revision,reviews));
            }
            if(in.read()!=-1)throw invalid();
            Deck verified=new Deck(name,cards);validate(verified);return verified;
        }catch(EOFException wrong){throw invalid();}
    }

    private static void string(ByteBuffer out,String value){
        byte[] bytes=value.getBytes(StandardCharsets.UTF_8);out.putInt(bytes.length).put(bytes);
    }
    private static String string(DataInputStream in,int chars)throws IOException{
        int length=in.readInt();
        if(length<0||length>chars*4||length>in.available())throw invalid();
        byte[] bytes=new byte[length];in.readFully(bytes);
        try{
            String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if(text.length()>chars)throw invalid();
            return text;
        }catch(CharacterCodingException badUnicode){throw invalid();}
    }
    private static IOException invalid(){return new IOException("The backup contains invalid card or review data. Nothing was restored.");}
    private static void canceled()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new IOException("Backup operation canceled.");
    }
    private static byte[] sha(byte[] bytes,int start,int count){
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            digest.update(bytes,start,count);return digest.digest();
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
