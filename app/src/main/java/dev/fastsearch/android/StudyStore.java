package dev.fastsearch.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.IOException;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;

import dev.fastsearch.core.StudySchedule;
import dev.fastsearch.core.StudyBackup;
import dev.fastsearch.core.StudyCardFilter;
import dev.fastsearch.core.StudyText;

final class StudyStore extends SQLiteOpenHelper {
    static final int LIST_LIMIT=24, MAX_DECKS=128;
    static final String DB="anything-study.db";
    private static final int VERSION=1;
    StudyStore(Context context){this(context,DB);}
    StudyStore(Context context,String filename){
        // Android's default corruption handler can delete the database. Preserve it for recovery.
        super(context.getApplicationContext(),filename,null,VERSION,broken->{});
    }
    @Override public void onConfigure(SQLiteDatabase db){db.setForeignKeyConstraintsEnabled(true);}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE decks(id INTEGER PRIMARY KEY,name TEXT NOT NULL UNIQUE COLLATE BINARY)");
        db.execSQL("CREATE TABLE cards(id INTEGER PRIMARY KEY,deck INTEGER NOT NULL REFERENCES decks(id),"
                +"front TEXT NOT NULL COLLATE BINARY,back TEXT NOT NULL COLLATE BINARY,"
                +"due INTEGER NOT NULL CHECK(due>=0),rung INTEGER NOT NULL CHECK(rung BETWEEN 0 AND 8),"
                +"revision INTEGER NOT NULL DEFAULT 0,UNIQUE(deck,front,back))");
        db.execSQL("CREATE INDEX queue ON cards(deck,due,id)");
        db.execSQL("CREATE TABLE reviews(id INTEGER PRIMARY KEY,card INTEGER NOT NULL REFERENCES cards(id),"
                +"event_time INTEGER NOT NULL,rating TEXT NOT NULL,schedule_ver INTEGER NOT NULL,"
                +"rung_before INTEGER NOT NULL,due_before INTEGER NOT NULL,rung_after INTEGER NOT NULL,due_after INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX card_history ON reviews(card,event_time,id)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int previous,int target){
        throw new SQLiteException("No safe migration for this Study database yet. Retain the original database.");
    }
    @Override public void onDowngrade(SQLiteDatabase db,int previous,int target){
        throw new SQLiteException("This Study database needs a newer app. No cards were changed.");
    }
    static final class Deck {
        final long id;final String name;final int count,due;
        Deck(long id,String name,int count,int due){this.id=id;this.name=name;this.count=count;this.due=due;}
    }
    static final class Card {
        final long id,deck,due,revision;final int rung;final StudyText.Card text;
        Card(Cursor c)throws IOException{
            id=c.getLong(0);deck=c.getLong(1);text=new StudyText.Card(c.getString(2),c.getString(3));
            due=c.getLong(4);rung=c.getInt(5);revision=c.getLong(6);
        }
    }
    static final class Preview{
        final int total,newCards,duplicates,availableSlots;
        Preview(int total,int count,int existing){
            this.total=total;newCards=count;duplicates=total-count;
            availableSlots=Math.max(0,StudyText.MAX_ROWS-existing);
        }
        boolean fits(){return newCards<=availableSlots;}
    }

    List<Deck> decks(long now){
        List<Deck> all=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery(
                "SELECT d.id,d.name,COUNT(c.id),SUM(CASE WHEN c.due<=? THEN 1 ELSE 0 END) FROM decks d"
                        +" LEFT JOIN cards c ON c.deck=d.id GROUP BY d.id ORDER BY d.name COLLATE NOCASE,d.id",
                new String[]{id(now)})){
            while(c.moveToNext())all.add(new Deck(c.getLong(0),c.getString(1),c.getInt(2),c.getInt(3)));
        }
        return all;
    }
    static Integer dueForWidget(Context app,long now){return dueForWidget(app.getDatabasePath(DB),now);}
    static Integer dueForWidget(File database,long now){
        // This is optional aggregate data. Never create, upgrade or attempt recovery of a Study database here.
        try{
            if(!database.exists())return 0;
            if(!database.isFile())return null;
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(database.getPath(),null,
                    SQLiteDatabase.OPEN_READONLY|SQLiteDatabase.NO_LOCALIZED_COLLATORS,broken->{})){
                if(db.getVersion()!=VERSION)return null;
                try(Cursor rows=db.rawQuery("SELECT COALESCE(SUM((SELECT COUNT(*) FROM cards WHERE deck=decks.id AND due<=?)),0) FROM decks",
                        new String[]{id(now)})){return rows.moveToFirst()?rows.getInt(0):null;}
            }
        }catch(SQLiteException|SecurityException unavailable){return null;}
    }
    StudyExtras.Progress progress(long now){
        StudyExtras.Progress all=new StudyExtras.Progress();
        SQLiteDatabase db=getReadableDatabase();
        all.cards=count(db,"SELECT COUNT(*) FROM cards",null);
        all.due=count(db,"SELECT COUNT(*) FROM cards WHERE due<=?",new String[]{id(now)});
        all.learned=count(db,"SELECT COUNT(*) FROM cards WHERE rung>=3",null);
        java.util.Calendar day=java.util.Calendar.getInstance();day.setTimeInMillis(now);
        day.set(java.util.Calendar.HOUR_OF_DAY,0);day.set(java.util.Calendar.MINUTE,0);day.set(java.util.Calendar.SECOND,0);day.set(java.util.Calendar.MILLISECOND,0);
        long until=Long.MAX_VALUE;
        boolean alive=true;
        for(int back=0;back<3650;back++){
            long from=day.getTimeInMillis();
            int reviews=count(db,"SELECT COUNT(*) FROM reviews WHERE event_time>=? AND event_time<?",new String[]{id(from),id(until)});
            if(back<7)all.days[6-back]=reviews;
            // A row of days is still alive on a day that is not over yet.
            if(alive&&reviews>0)all.streak++;else if(back>0)alive=false;
            if(back>=6&&!alive)break;
            until=from;day.add(java.util.Calendar.DAY_OF_YEAR,-1);
        }
        return all;
    }
    void deleteCard(Card card){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            db.delete("reviews","card=?",new String[]{id(card.id)});
            db.delete("cards","id=?",new String[]{id(card.id)});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    void deleteDeck(long deck){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            db.delete("reviews","card IN (SELECT id FROM cards WHERE deck=?)",new String[]{id(deck)});
            db.delete("cards","deck=?",new String[]{id(deck)});
            db.delete("decks","id=?",new String[]{id(deck)});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    void renameDeck(long deck,String name)throws IOException{
        name=name.trim();
        if(name.isEmpty()||name.length()>72||name.codePoints().anyMatch(Character::isISOControl))
            throw new IOException("Enter a deck name of 1–72 characters on one line.");
        SQLiteDatabase db=getWritableDatabase();
        if(count(db,"SELECT COUNT(*) FROM decks WHERE name=? AND id<>?",new String[]{name,id(deck)})>0)throw new IOException("This deck name already exists.");
        ContentValues row=new ContentValues();row.put("name",name);
        db.update("decks",row,"id=?",new String[]{id(deck)});
    }
    long createDeck(String name)throws IOException{
        name=name==null?"":name.trim();
        if(name.isEmpty()||name.length()>72||name.codePoints().anyMatch(Character::isISOControl))
            throw new IOException("Enter a deck name of 1–72 characters on one line.");
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            if(count(db,"SELECT COUNT(*) FROM decks",null)>=MAX_DECKS)throw new IOException("Study supports up to 128 decks.");
            if(count(db,"SELECT COUNT(*) FROM decks WHERE name=?",new String[]{name})>0)throw new IOException("This deck name already exists.");
            ContentValues row=new ContentValues();row.put("name",name);long deck=db.insertOrThrow("decks",null,row);
            db.setTransactionSuccessful();return deck;
        }finally{db.endTransaction();}
    }
    private static final String CARD="SELECT id,deck,front,back,due,rung,revision FROM cards";
    List<Card> cards(long deck,int offset)throws IOException{
        List<Card> results=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery(CARD+" WHERE deck=? ORDER BY id LIMIT ? OFFSET ?",
                new String[]{id(deck),id(LIST_LIMIT+1),id(Math.max(0,offset))})){
            while(c.moveToNext())results.add(new Card(c));
        }
        return results;
    }
    List<Card> cardsMatching(long deck,int offset,StudyCardFilter filter)throws IOException{
        if(filter.isEmpty())return cards(deck,offset);
        List<Card> results=new ArrayList<>();
        int at=0;
        try(Cursor c=getReadableDatabase().rawQuery(CARD+" WHERE deck=? ORDER BY id LIMIT ?",
                new String[]{id(deck),id(StudyText.MAX_ROWS)})){
            while(c.moveToNext()){
                checkCanceled();
                if(!filter.matches(c.getString(2),c.getString(3))||at++<Math.max(0,offset))continue;
                results.add(new Card(c));
                if(results.size()>LIST_LIMIT)break;
            }
        }
        return results;
    }
    Card next(long deck,long now)throws IOException{
        try(Cursor c=getReadableDatabase().rawQuery(CARD+" WHERE deck=? AND due<=? ORDER BY due,id LIMIT 1",
                new String[]{id(deck),id(now)})){return c.moveToFirst()?new Card(c):null;}
    }
    Card resumeDue(StudyReviewPosition position,long now)throws IOException{
        // A committed rating or an edit changes revision. Never reveal or grade a stale cursor.
        try(Cursor c=getReadableDatabase().rawQuery(CARD+" WHERE id=? AND deck=? AND revision=? AND due<=?",
                new String[]{id(position.card),id(position.deck),id(position.revision),id(now)})){
            return c.moveToFirst()?new Card(c):null;
        }
    }
    void save(long deck,Card old,StudyText.Card card,long now)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            if(exists(db,deck,card,old==null?-1:old.id))throw new IOException("That exact front and back already exists in this deck.");
            if(old==null){
                if(cardCount(db,deck)>=StudyText.MAX_ROWS)throw new IOException("This deck is full. Add a new deck.");
                db.insertOrThrow("cards",null,newCard(deck,card,now));
            }else{
                ContentValues values=text(card);values.put("revision",old.revision+1);
                if(db.update("cards",values,"id=? AND deck=? AND revision=?",
                        new String[]{id(old.id),id(deck),id(old.revision)})!=1)
                    throw new IOException("This card changed. Reopen it before editing.");
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    Preview preview(long deck,List<StudyText.Card> cards)throws IOException{
        SQLiteDatabase db=getReadableDatabase();Set<StudyText.Card> seen=new HashSet<>();
        try(Cursor current=db.rawQuery("SELECT front,back FROM cards WHERE deck=?",new String[]{id(deck)})){
            while(current.moveToNext())seen.add(new StudyText.Card(current.getString(0),current.getString(1)));
        }
        final int existing=seen.size();
        int pending=0;
        for(StudyText.Card c:cards){checkCanceled();if(seen.add(c))pending++;}
        return new Preview(cards.size(),pending,existing);
    }

    Preview importCards(long deck,List<StudyText.Card> cards,long now)throws IOException{
        if(cards.size()>StudyText.MAX_ROWS)throw new IOException("Import at most 2,000 cards at once.");
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            int existing=cardCount(db,deck),added=0;
            for(StudyText.Card card:cards){
                checkCanceled();
                if(exists(db,deck,card,-1))continue;
                if(existing+added>=StudyText.MAX_ROWS)throw new IOException("This deck would exceed 2,000 cards. No cards imported.");
                db.insertOrThrow("cards",null,newCard(deck,card,now));added++;
            }
            checkCanceled();db.setTransactionSuccessful();return new Preview(cards.size(),added,existing);
        }finally{db.endTransaction();}
    }
    List<StudyText.Card> export(long deck)throws IOException{
        List<StudyText.Card> all=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT front,back FROM cards WHERE deck=? ORDER BY id",
                new String[]{id(deck)})){
            while(c.moveToNext()){checkCanceled();all.add(new StudyText.Card(c.getString(0),c.getString(1)));}
        }
        return all;
    }
    StudyBackup.Deck backup(long deck)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransactionNonExclusive();
        try{
            String title;
            try(Cursor meta=db.rawQuery("SELECT name FROM decks WHERE id=?",new String[]{id(deck)})){
                if(!meta.moveToFirst())throw new IOException("This deck is no longer available.");
                title=meta.getString(0);
            }
            long cards,utf8;
            try(Cursor size=db.rawQuery("SELECT COUNT(*),COALESCE(SUM(length(CAST(front AS BLOB))+length(CAST(back AS BLOB))),0)"
                    +" FROM cards WHERE deck=?",new String[]{id(deck)})){
                if(!size.moveToFirst())throw new IOException("Could not check backup size.");
                cards=size.getLong(0);utf8=size.getLong(1);
            }
            long events;
            try(Cursor total=db.rawQuery("SELECT COUNT(*) FROM reviews r JOIN cards c ON c.id=r.card WHERE c.deck=?",
                    new String[]{id(deck)})){
                if(!total.moveToFirst())throw new IOException("Could not check review history size.");
                events=total.getLong(0);
            }
            StudyBackup.checkSize(utf8,cards,events);
            Map<Long,List<StudyBackup.Review>> related=new HashMap<>();
            try(Cursor log=db.rawQuery("SELECT r.card,r.event_time,r.rating,r.schedule_ver,r.rung_before,r.due_before,r.rung_after,r.due_after"
                    +" FROM reviews r JOIN cards c ON c.id=r.card WHERE c.deck=? ORDER BY r.card,r.id",
                    new String[]{id(deck)})){
                while(log.moveToNext()){
                    checkCanceled();
                    StudySchedule.Choice rating;
                    try{rating=StudySchedule.Choice.valueOf(log.getString(2));}
                    catch(IllegalArgumentException unknown){throw new IOException("Unsupported stored review rating.");}
                    related.computeIfAbsent(log.getLong(0),key->new ArrayList<>()).add(new StudyBackup.Review(
                            log.getLong(1),rating,log.getInt(3),log.getInt(4),log.getLong(5),log.getInt(6),log.getLong(7)));
                }
            }
            List<StudyBackup.Card> result=new ArrayList<>();
            try(Cursor card=db.rawQuery(CARD+" WHERE deck=? ORDER BY id",new String[]{id(deck)})){
                while(card.moveToNext()){
                    checkCanceled();Card row=new Card(card);
                    List<StudyBackup.Review> history=related.get(row.id);
                    result.add(new StudyBackup.Card(row.text,row.due,row.rung,row.revision,
                            history==null?java.util.Collections.emptyList():history));
                }
            }
            db.setTransactionSuccessful();
            return new StudyBackup.Deck(title,result);
        }finally{db.endTransaction();}
    }

    Deck restoreCopy(StudyBackup.Deck verified,long now)throws IOException{
        StudyBackup.validate(verified);
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            if(count(db,"SELECT COUNT(*) FROM decks",null)>=MAX_DECKS)
                throw new IOException("Study is at its deck limit. No backup data was restored.");
            String copy=copyName(db,verified.name);
            ContentValues deck=new ContentValues();deck.put("name",copy);
            long deckId=db.insertOrThrow("decks",null,deck);
            int dueCards=0;
            for(StudyBackup.Card old:verified.cards){
                checkCanceled();
                ContentValues card=newCard(deckId,old.text,old.due);
                card.put("rung",old.rung);card.put("revision",old.revision);
                long newId=db.insertOrThrow("cards",null,card);
                if(old.due<=now)dueCards++;
                for(StudyBackup.Review event:old.reviews){
                    checkCanceled();
                    ContentValues values=new ContentValues();
                    values.put("card",newId);values.put("event_time",event.time);values.put("rating",event.rating.name());
                    values.put("schedule_ver",event.version);values.put("rung_before",event.beforeRung);
                    values.put("due_before",event.beforeDue);values.put("rung_after",event.afterRung);values.put("due_after",event.afterDue);
                    db.insertOrThrow("reviews",null,values);
                }
            }
            checkCanceled();db.setTransactionSuccessful();
            return new Deck(deckId,copy,verified.cards.size(),dueCards);
        }finally{db.endTransaction();}
    }
    private static String copyName(SQLiteDatabase db,String original)throws IOException{
        for(int attempt=1;attempt<=MAX_DECKS;attempt++){
            String suffix=attempt==1?" (restored)":" (restored "+attempt+")";
            int end=Math.min(original.length(),72-suffix.length());
            if(end>0&&Character.isHighSurrogate(original.charAt(end-1)))end--;
            String candidate=original.substring(0,end).trim()+suffix;
            if(StudyBackup.validName(candidate)&&count(db,"SELECT COUNT(*) FROM decks WHERE name=?",new String[]{candidate})==0)return candidate;
        }
        throw new IOException("Could not allocate a unique restored deck name.");
    }

    StudySchedule.Next grade(Card old,StudySchedule.Choice choice,long now)throws IOException{
        return gradeForSession(old,choice,now).after;
    }
    /** Exact, in-memory entitlement to undo one just-committed local answer. */
    static final class GradeReceipt{
        final long event,deck,card,time,beforeDue,beforeRevision;
        final int beforeRung;
        final StudySchedule.Choice choice;
        final StudySchedule.Next after;
        private GradeReceipt(long event,Card old,StudySchedule.Choice choice,long time,StudySchedule.Next after){
            this.event=event;deck=old.deck;card=old.id;beforeDue=old.due;beforeRevision=old.revision;
            beforeRung=old.rung;this.choice=choice;this.time=time;this.after=after;
        }
    }
    static final class UndoUnavailable extends IOException{
        UndoUnavailable(){super("This answer is no longer the most recent unchanged review. Nothing was undone.");}
    }
    GradeReceipt gradeForSession(Card old,StudySchedule.Choice choice,long now)throws IOException{
        if(old.revision<0||old.revision>Long.MAX_VALUE-3)
            throw new IOException("This card’s review revision could not be advanced safely.");
        StudySchedule.Next after=StudySchedule.after(old.rung,choice,now);
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues change=new ContentValues();
            change.put("due",after.due);change.put("rung",after.rung);change.put("revision",old.revision+1);
            if(db.update("cards",change,"id=? AND deck=? AND revision=? AND due=? AND rung=? AND due<=?",
                    new String[]{id(old.id),id(old.deck),id(old.revision),id(old.due),id(old.rung),id(now)})!=1)
                throw new IOException("This card is no longer due or changed. Reopen review.");
            ContentValues log=new ContentValues();
            log.put("card",old.id);log.put("event_time",now);log.put("rating",choice.name());
            log.put("schedule_ver",StudySchedule.VERSION);log.put("rung_before",old.rung);log.put("due_before",old.due);
            log.put("rung_after",after.rung);log.put("due_after",after.due);
            long event=db.insertOrThrow("reviews",null,log);
            GradeReceipt receipt=new GradeReceipt(event,old,choice,now,after);
            checkCanceled();db.setTransactionSuccessful();return receipt;
        }finally{db.endTransaction();}
    }
    StudyReviewPosition undoLastAnswer(GradeReceipt last)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            checkCanceled();
            ContentValues restore=new ContentValues();
            restore.put("due",last.beforeDue);restore.put("rung",last.beforeRung);
            // Do not roll the revision back: old screen/resume snapshots must stay invalid.
            long revision=last.beforeRevision+2;
            restore.put("revision",revision);
            if(db.update("cards",restore,"id=? AND deck=? AND revision=? AND due=? AND rung=?",
                    new String[]{id(last.card),id(last.deck),id(last.beforeRevision+1),
                            id(last.after.due),id(last.after.rung)})!=1)
                throw new UndoUnavailable();
            if(db.delete("reviews","id=? AND id=(SELECT MAX(id) FROM reviews) AND card=? AND event_time=?"
                    +" AND rating=? AND schedule_ver=? AND rung_before=? AND due_before=? AND rung_after=? AND due_after=?",
                    new String[]{id(last.event),id(last.card),id(last.time),last.choice.name(),id(StudySchedule.VERSION),
                            id(last.beforeRung),id(last.beforeDue),id(last.after.rung),id(last.after.due)})!=1)
                throw new UndoUnavailable();
            StudyReviewPosition position=new StudyReviewPosition(last.deck,last.card,revision,true);
            checkCanceled();db.setTransactionSuccessful();return position;
        }finally{db.endTransaction();}
    }
    static void checkCanceled()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new IOException("Study operation canceled.");
    }
    private static ContentValues text(StudyText.Card c){
        ContentValues fields=new ContentValues();fields.put("front",c.front);fields.put("back",c.back);return fields;
    }
    private static ContentValues newCard(long deck,StudyText.Card card,long now){
        ContentValues values=text(card);values.put("deck",deck);values.put("due",now);values.put("rung",0);return values;
    }
    private static boolean exists(SQLiteDatabase db,long deck,StudyText.Card c,long exclude){
        try(Cursor row=db.rawQuery("SELECT 1 FROM cards WHERE deck=? AND front=? AND back=? AND id!=? LIMIT 1",
                new String[]{id(deck),c.front,c.back,id(exclude)})){return row.moveToFirst();}
    }
    private static int cardCount(SQLiteDatabase db,long deck){return count(db,"SELECT COUNT(*) FROM cards WHERE deck=?",new String[]{id(deck)});}
    private static int count(SQLiteDatabase db,String sql,String[] args){
        try(Cursor c=db.rawQuery(sql,args)){if(!c.moveToFirst())return 0;return c.getInt(0);}
    }
    private static String id(long id){return Long.toString(id);}
}
