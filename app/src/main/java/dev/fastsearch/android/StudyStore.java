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
import dev.fastsearch.core.StudyMemory;
import dev.fastsearch.core.StudyText;

final class StudyStore extends SQLiteOpenHelper {
    static final int LIST_LIMIT=24, MAX_DECKS=1000, MAX_CARDS=100_000, FRESH_A_DAY=20;
    /** A card that is still being learned may come back a little early when nothing else is waiting. */
    private static final long AHEAD=20*60_000L;
    static final String DB="anything-study.db";
    private static final int VERSION=2;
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
        second(db);
    }
    /** Version 2: spaced repetition with FSRS, formatted notes with their own card types, and a look for every deck. */
    private static void second(SQLiteDatabase db){
        db.execSQL("ALTER TABLE decks ADD COLUMN tone INTEGER NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE decks ADD COLUMN fresh INTEGER NOT NULL DEFAULT "+FRESH_A_DAY);
        db.execSQL("ALTER TABLE decks ADD COLUMN goal REAL NOT NULL DEFAULT 0.9");
        for(String column:new String[]{"note INTEGER","ord INTEGER NOT NULL DEFAULT 0","phase INTEGER NOT NULL DEFAULT 0","step INTEGER NOT NULL DEFAULT 0",
                "stability REAL NOT NULL DEFAULT 0","difficulty REAL NOT NULL DEFAULT 0","last INTEGER NOT NULL DEFAULT 0","reps INTEGER NOT NULL DEFAULT 0",
                "lapses INTEGER NOT NULL DEFAULT 0","begun INTEGER NOT NULL DEFAULT 0","asleep INTEGER NOT NULL DEFAULT 0"})
            db.execSQL("ALTER TABLE cards ADD COLUMN "+column);
        db.execSQL("CREATE TABLE kinds(id INTEGER PRIMARY KEY,name TEXT NOT NULL,css TEXT NOT NULL,spec TEXT NOT NULL)");
        db.execSQL("CREATE TABLE notes(id INTEGER PRIMARY KEY,guid TEXT NOT NULL,kind INTEGER NOT NULL REFERENCES kinds(id),fields TEXT NOT NULL,"
                +"tags TEXT NOT NULL DEFAULT '',media TEXT NOT NULL DEFAULT '',edited INTEGER NOT NULL DEFAULT 0)");
        // What was deleted here, so another device does not bring it back.
        db.execSQL("CREATE TABLE dropped(guid TEXT NOT NULL,ord INTEGER NOT NULL,PRIMARY KEY(guid,ord)) WITHOUT ROWID");
        db.execSQL("CREATE INDEX note_guid ON notes(guid)");
        db.execSQL("CREATE INDEX card_note ON cards(note)");
        db.execSQL("CREATE INDEX card_phase ON cards(deck,phase,due)");
        db.execSQL("CREATE INDEX review_time ON reviews(event_time)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int previous,int target){
        if(previous!=1)throw new SQLiteException("No safe migration for this Study database yet. Retain the original database.");
        second(db);
        // Cards that were already reviewed keep their due date; their old step becomes a first estimate of their stability.
        db.execSQL("UPDATE cards SET reps=(SELECT COUNT(*) FROM reviews WHERE card=cards.id),"
                +"lapses=(SELECT COUNT(*) FROM reviews WHERE card=cards.id AND rating='AGAIN' AND rung_before>0),"
                +"last=COALESCE((SELECT MAX(event_time) FROM reviews WHERE card=cards.id),0),"
                +"begun=COALESCE((SELECT MIN(event_time) FROM reviews WHERE card=cards.id),0)");
        int[] days={1,1,3,7,14,30,60,120,240};
        for(int rung=0;rung<days.length;rung++)
            db.execSQL("UPDATE cards SET phase=2,stability="+(rung==0?"0.4":days[rung])+",difficulty=5 WHERE rung="+rung+" AND (reps>0 OR rung>0)");
        db.execSQL("UPDATE cards SET last=MAX(0,due-CAST(stability*86400000 AS INTEGER)) WHERE phase=2 AND last=0");
    }
    @Override public void onDowngrade(SQLiteDatabase db,int previous,int target){
        throw new SQLiteException("This Study database needs a newer app. No cards were changed.");
    }
    static final class Deck {
        final long id;final String name;final int count,due;
        /** Cards waiting now: never seen, still being learned, and to repeat. Together they are "due". */
        int fresh,learning,repeat,known,tone=-1,perDay=FRESH_A_DAY;double goal=StudyMemory.GOAL;
        Deck(long id,String name,int count,int due){this.id=id;this.name=name;this.count=count;this.due=due;}
        int tone(){return tone>0?tone:TONES[(int)Math.floorMod(id-1,(long)TONES.length)];}
        /** The last part of a name such as "Languages::French". */
        String title(){int cut=name.lastIndexOf("::");return cut<0||cut+2>=name.length()?name:name.substring(cut+2).trim();}
        String parent(){int cut=name.lastIndexOf("::");return cut<=0?"":name.substring(0,cut).replace("::"," / ");}
    }
    static final int[] TONES={IconShape.BLUE,IconShape.PINK,IconShape.TEAL,IconShape.AMBER,IconShape.VIOLET,IconShape.GREEN,IconShape.ORANGE,IconShape.CYAN,IconShape.RED};
    static final class Card {
        final long id,deck,due,revision,note,begun;final int rung,ord,reps,lapses;final boolean asleep;final StudyText.Card text;final StudyMemory.State memory;
        Card(Cursor c)throws IOException{
            id=c.getLong(0);deck=c.getLong(1);text=new StudyText.Card(c.getString(2),c.getString(3));
            due=c.getLong(4);rung=c.getInt(5);revision=c.getLong(6);note=c.getLong(7);ord=c.getInt(8);
            memory=new StudyMemory.State(c.getInt(9),c.getInt(10),c.getDouble(11),c.getDouble(12),c.getLong(13));
            reps=c.getInt(14);lapses=c.getInt(15);begun=c.getLong(16);asleep=c.getInt(17)!=0;
        }
    }
    /** What a formatted card is made of. */
    static final class Note {
        final long id,edited;final String guid,tags,media;final StudyKind kind;final List<String> fields;
        Note(long id,String guid,StudyKind kind,List<String> fields,String tags,String media,long edited){
            this.id=id;this.edited=edited;this.guid=guid;this.kind=kind;this.fields=fields;this.tags=tags;this.media=media;
        }
    }
    static final class Preview{
        final int total,newCards,duplicates,availableSlots;
        Preview(int total,int count,int existing){
            this.total=total;newCards=count;duplicates=total-count;
            availableSlots=Math.max(0,MAX_CARDS-existing);
        }
        boolean fits(){return newCards<=availableSlots;}
    }

    /** The start of a day in the place where the phone is now. */
    static long day(long time,int after){
        java.util.Calendar day=java.util.Calendar.getInstance();day.setTimeInMillis(time);
        day.set(java.util.Calendar.HOUR_OF_DAY,0);day.set(java.util.Calendar.MINUTE,0);day.set(java.util.Calendar.SECOND,0);day.set(java.util.Calendar.MILLISECOND,0);
        day.add(java.util.Calendar.DAY_OF_YEAR,after);return day.getTimeInMillis();
    }
    private static int daysBetween(long before,long now){return before<=0?0:(int)Math.max(0,Math.round((day(now,0)-day(before,0))/86_400_000d));}
    private static final String FRESH_LEFT="MAX(0,MIN(SUM(CASE WHEN c.phase=0 AND c.asleep=0 THEN 1 ELSE 0 END),d.fresh-SUM(CASE WHEN c.begun>=? THEN 1 ELSE 0 END)))",
            LEARNING="SUM(CASE WHEN c.phase IN(1,3) AND c.asleep=0 AND c.due<=? THEN 1 ELSE 0 END)",REPEAT="SUM(CASE WHEN c.phase=2 AND c.asleep=0 AND c.due<=? THEN 1 ELSE 0 END)";
    List<Deck> decks(long now){return decks(now,0);}
    Deck deck(long id,long now){List<Deck> one=decks(now,id);return one.isEmpty()?null:one.get(0);}
    private List<Deck> decks(long now,long only){
        List<Deck> all=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery(
                "SELECT d.id,d.name,COUNT(c.id),COALESCE("+FRESH_LEFT+",0),COALESCE("+LEARNING+",0),COALESCE("+REPEAT+",0),"
                        +"COALESCE(SUM(CASE WHEN c.phase=2 AND c.stability>=21 THEN 1 ELSE 0 END),0),d.tone,d.fresh,d.goal FROM decks d"
                        +" LEFT JOIN cards c ON c.deck=d.id"+(only>0?" WHERE d.id="+only:"")+" GROUP BY d.id ORDER BY d.name COLLATE NOCASE,d.id",
                new String[]{id(day(now,0)),id(day(now,1)),id(now)})){
            while(c.moveToNext()){
                int fresh=c.getInt(3),learning=c.getInt(4),repeat=c.getInt(5);
                Deck deck=new Deck(c.getLong(0),c.getString(1),c.getInt(2),fresh+learning+repeat);
                deck.fresh=fresh;deck.learning=learning;deck.repeat=repeat;deck.known=c.getInt(6);deck.tone=c.getInt(7);deck.perDay=c.getInt(8);deck.goal=c.getDouble(9);
                all.add(deck);
            }
        }
        return all;
    }
    void style(long deck,int tone,int perDay,double goal){
        ContentValues row=new ContentValues();row.put("tone",tone);row.put("fresh",Math.max(0,Math.min(9999,perDay)));row.put("goal",Math.max(.7,Math.min(.97,goal)));
        getWritableDatabase().update("decks",row,"id=?",new String[]{id(deck)});
    }
    static Integer dueForWidget(Context app,long now){return dueForWidget(app.getDatabasePath(DB),now);}
    static Integer dueForWidget(File database,long now){
        // This is optional aggregate data. Never create, upgrade or attempt recovery of a Study database here.
        try{
            if(!database.exists())return 0;
            if(!database.isFile())return null;
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(database.getPath(),null,
                    SQLiteDatabase.OPEN_READONLY|SQLiteDatabase.NO_LOCALIZED_COLLATORS,broken->{})){
                if(db.getVersion()!=1&&db.getVersion()!=VERSION)return null;
                try(Cursor rows=db.getVersion()==1?db.rawQuery("SELECT COUNT(*) FROM cards WHERE due<=?",new String[]{id(now)})
                        :db.rawQuery("SELECT COALESCE(SUM(n),0) FROM(SELECT "+FRESH_LEFT+"+"+LEARNING+"+"+REPEAT+" n FROM decks d JOIN cards c ON c.deck=d.id GROUP BY d.id)",
                                new String[]{id(day(now,0)),id(day(now,1)),id(now)})){return rows.moveToFirst()?rows.getInt(0):null;}
            }
        }catch(SQLiteException|SecurityException unavailable){return null;}
    }
    StudyExtras.Progress progress(long now){
        StudyExtras.Progress all=new StudyExtras.Progress();
        SQLiteDatabase db=getReadableDatabase();
        all.cards=count(db,"SELECT COUNT(*) FROM cards",null);
        for(Deck deck:decks(now))all.due+=deck.due;
        all.learned=count(db,"SELECT COUNT(*) FROM cards WHERE phase=2 AND stability>=21",null);
        for(int ahead=0;ahead<all.coming.length;ahead++)
            all.coming[ahead]=count(db,"SELECT COUNT(*) FROM cards WHERE phase>0 AND asleep=0 AND due>=? AND due<?",new String[]{id(ahead==0?0:day(now,ahead)),id(day(now,ahead+1))});
        int answers=count(db,"SELECT COUNT(*) FROM reviews WHERE event_time>=? AND rung_before>0",new String[]{id(day(now,-30))});
        int right=count(db,"SELECT COUNT(*) FROM reviews WHERE event_time>=? AND rung_before>0 AND rating<>'AGAIN'",new String[]{id(day(now,-30))});
        all.kept=answers==0?-1:Math.round(100f*right/answers);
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
            db.execSQL("INSERT OR IGNORE INTO dropped SELECT n.guid,c.ord FROM cards c JOIN notes n ON n.id=c.note WHERE c.id="+card.id);
            db.delete("reviews","card=?",new String[]{id(card.id)});
            db.delete("cards","id=?",new String[]{id(card.id)});
            tidy(db);db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    void deleteDeck(long deck){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            db.execSQL("INSERT OR IGNORE INTO dropped SELECT n.guid,c.ord FROM cards c JOIN notes n ON n.id=c.note WHERE c.deck="+deck);
            db.delete("reviews","card IN (SELECT id FROM cards WHERE deck=?)",new String[]{id(deck)});
            db.delete("cards","deck=?",new String[]{id(deck)});
            db.delete("decks","id=?",new String[]{id(deck)});
            tidy(db);
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    /** Notes and card types that no card uses any more. */
    private static void tidy(SQLiteDatabase db){
        db.execSQL("DELETE FROM notes WHERE id NOT IN(SELECT note FROM cards WHERE note IS NOT NULL)");
        db.execSQL("DELETE FROM kinds WHERE id NOT IN(SELECT kind FROM notes)");
    }
    Set<String> mediaFolders(){
        Set<String> used=new HashSet<>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT DISTINCT media FROM notes WHERE media<>''",null)){while(c.moveToNext())used.add(c.getString(0));}
        return used;
    }
    Note note(long id)throws IOException{
        try(Cursor c=getReadableDatabase().rawQuery("SELECT n.id,n.guid,n.fields,n.tags,n.media,k.id,k.name,k.css,k.spec,n.edited FROM notes n JOIN kinds k ON k.id=n.kind WHERE n.id=?",new String[]{id(id)})){
            if(!c.moveToFirst())throw new IOException("This card changed. Reopen it before editing.");
            return new Note(c.getLong(0),c.getString(1),StudyKind.read(c.getLong(5),c.getString(6),c.getString(7),c.getString(8)),
                    java.util.Arrays.asList(c.getString(2).split("\u001f",-1)),c.getString(3),c.getString(4),c.getLong(9));
        }
    }
    /** Saves formatted fields. A plain card becomes a note of the basic type; all cards of a note change with it. */
    void saveNote(Deck deck,Card old,List<String> fields,String tags,String media,long now)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            Note before=old!=null&&old.note>0?note(old.note):null;
            StudyKind kind=before!=null?before.kind:dev.fastsearch.core.AnkiTemplate.numbers(fields.get(0)).isEmpty()?StudyKind.basic():StudyKind.cloze();
            ContentValues values=new ContentValues();values.put("fields",String.join("\u001f",fields));values.put("tags",tags);values.put("edited",now);
            values.put("media",before!=null&&!before.media.isEmpty()?before.media:media);
            long id;
            if(before==null){
                keep(db,kind);
                values.put("guid",guid());values.put("kind",kind.id);id=db.insertOrThrow("notes",null,values);
            }else{id=before.id;db.update("notes",values,"id=?",new String[]{id(id)});}
            Map<Integer,Card> cards=new HashMap<>();
            if(old!=null)try(Cursor c=db.rawQuery(before==null?CARD+" WHERE id=?":CARD+" WHERE note=?",new String[]{id(before==null?old.id:id)})){
                while(c.moveToNext()){Card card=new Card(c);cards.put(card.ord,card);}
            }
            if(old!=null&&!cards.values().stream().anyMatch(card->card.id==old.id&&card.revision==old.revision))
                throw new IOException("This card changed. Reopen it before editing.");
            Set<Integer> wanted=new HashSet<>(kind.cards(fields));wanted.addAll(cards.keySet());
            if(wanted.isEmpty())throw new IOException("Both front and back are required.");
            for(int ord:wanted){
                Card card=cards.get(ord);
                ContentValues row=new ContentValues();
                String[] sides=kind.words(fields,tags,deck.name,ord);
                row.put("front",sides[0]);row.put("back",sides[1]);row.put("note",id);row.put("ord",ord);
                if(card==null){row.put("deck",old==null?deck.id:old.deck);row.put("due",now);row.put("rung",0);insertCard(db,row);}
                else{row.put("revision",card.revision+1);update(db,row,card.id);}
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    interface Reviewed{void event(long card,long time,int rating,long before,long after,int rungBefore);}
    void eachReview(long deck,Reviewed each)throws IOException{
        try(Cursor c=getReadableDatabase().rawQuery("SELECT r.card,r.event_time,r.rating,r.due_before,r.due_after,r.rung_before FROM reviews r JOIN cards c ON c.id=r.card WHERE c.deck=? ORDER BY r.event_time,r.id",new String[]{id(deck)})){
            while(c.moveToNext()){
                checkCanceled();
                int rating;
                try{rating=StudySchedule.Choice.valueOf(c.getString(2)).ordinal()+1;}catch(IllegalArgumentException unknown){continue;}
                each.event(c.getLong(0),c.getLong(1),rating,c.getLong(3),c.getLong(4),c.getInt(5));
            }
        }
    }
    /** The deck with this name, made when it is missing. */
    long deckNamed(SQLiteDatabase db,String name)throws IOException{
        StringBuilder clean=new StringBuilder();
        for(int i=0;i<name.length();){int code=name.codePointAt(i);i+=Character.charCount(code);if(!Character.isISOControl(code)&&!(code>=0xd800&&code<=0xdfff))clean.appendCodePoint(code);}
        name=clean.toString().trim();
        if(name.length()>72){
            // The end of a long path says more than its beginning.
            int cut=name.indexOf("::",name.length()-70);
            name=cut>0&&cut+2<name.length()?name.substring(cut+2):name.substring(0,Character.isHighSurrogate(name.charAt(71))?71:72);
            name=name.trim();
        }
        if(name.isEmpty())name="Anki";
        try(Cursor c=db.rawQuery("SELECT id FROM decks WHERE name=?",new String[]{name})){if(c.moveToFirst())return c.getLong(0);}
        return createDeck(name);
    }
    /** Rows of a text file; the ones that hold HTML become formatted notes. Returns how many were new. */
    int importTable(long deck,StudyTable table,boolean swap,long now)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            StudyKind basic=StudyKind.basic(),cloze=StudyKind.cloze();
            int added=0,room=MAX_CARDS-cardCount(db,deck);
            for(int i=0;i<table.rows.size();i++){
                checkCanceled();
                String[] row=table.rows.get(i);
                String front=row[swap?1:0],back=row[swap?0:1],tags=row.length>2?row[2]:"";
                boolean gaps=!dev.fastsearch.core.AnkiTemplate.numbers(front).isEmpty(),rich=gaps||table.html&&(front+back).matches("(?s).*[<&\\[].*");
                StudyKind kind=gaps?cloze:basic;
                List<String> fields=java.util.Arrays.asList(rich&&!table.html?dev.fastsearch.core.StudyHtml.escape(front):front,rich&&!table.html?dev.fastsearch.core.StudyHtml.escape(back):back);
                long note=0;
                for(int ord:gaps?kind.cards(fields):java.util.Collections.singletonList(0)){
                    String[] sides;
                    if(rich)sides=kind.words(fields,tags,"",ord);
                    else{StudyText.Card card=new StudyText.Card(front,back);sides=new String[]{card.front,card.back};}
                    if(exists(db,deck,new StudyText.Card(sides[0],sides[1]),-1))continue;
                    if(--room<0)throw new IOException("This deck would exceed 100,000 cards. No cards imported.");
                    if(rich&&note==0){
                        keep(db,kind);
                        ContentValues values=new ContentValues();values.put("guid",guid());values.put("kind",kind.id);values.put("fields",String.join("\u001f",fields));values.put("tags",tags);
                        note=db.insertOrThrow("notes",null,values);
                    }
                    ContentValues card=new ContentValues();card.put("deck",deck);card.put("front",sides[0]);card.put("back",sides[1]);card.put("due",now);card.put("rung",0);card.put("ord",ord);
                    if(rich)card.put("note",note);
                    insertCard(db,card);added++;
                }
            }
            db.setTransactionSuccessful();return added;
        }finally{db.endTransaction();}
    }
    /** Changes whenever a card, a review or a text does. */
    String print(){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT (SELECT COUNT(*)||'-'||TOTAL(revision)||'-'||TOTAL(asleep)||'-'||TOTAL(due)||'-'||TOTAL(reps) FROM cards),(SELECT COUNT(*)||'-'||COALESCE(MAX(edited),0) FROM notes),(SELECT COUNT(*)||'-'||COALESCE(MAX(event_time),0) FROM reviews),(SELECT GROUP_CONCAT(name,'|') FROM (SELECT name FROM decks ORDER BY id))",null)){
            c.moveToFirst();return c.getString(0)+"/"+c.getString(1)+"/"+c.getString(2)+"/"+c.getString(3);
        }
    }
    static String guid(){return Long.toString(Math.abs(new java.security.SecureRandom().nextLong()),36);}
    static void keep(SQLiteDatabase db,StudyKind kind){
        ContentValues row=new ContentValues();row.put("id",kind.id);row.put("name",kind.name);row.put("css",kind.css);row.put("spec",kind.spec());
        db.insertWithOnConflict("kinds",null,row,SQLiteDatabase.CONFLICT_IGNORE);
    }
    /** Two different cards can read the same as plain words, for example two pictures without text. */
    static long insertCard(SQLiteDatabase db,ContentValues row){
        long id=db.insertWithOnConflict("cards",null,row,SQLiteDatabase.CONFLICT_IGNORE);
        if(id>=0)return id;
        row.put("back",apart(row.getAsString("back")));return db.insertOrThrow("cards",null,row);
    }
    static void update(SQLiteDatabase db,ContentValues row,long card){
        if(db.updateWithOnConflict("cards",row,"id=?",new String[]{id(card)},SQLiteDatabase.CONFLICT_IGNORE)>0)return;
        row.put("back",apart(row.getAsString("back")));db.update("cards",row,"id=?",new String[]{id(card)});
    }
    private static String apart(String text){
        StringBuilder mark=new StringBuilder("\u200b");
        for(long bits=new java.util.Random().nextInt(1<<24)|1;bits>0;bits>>=1)mark.append((bits&1)==0?'\u200b':'\u200c');
        return text.substring(0,Math.min(text.length(),StudyText.MAX_FIELD-mark.length()))+mark;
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
            if(count(db,"SELECT COUNT(*) FROM decks",null)>=MAX_DECKS)throw new IOException("Study supports up to 1,000 decks.");
            if(count(db,"SELECT COUNT(*) FROM decks WHERE name=?",new String[]{name})>0)throw new IOException("This deck name already exists.");
            ContentValues row=new ContentValues();row.put("name",name);long deck=db.insertOrThrow("decks",null,row);
            db.setTransactionSuccessful();return deck;
        }finally{db.endTransaction();}
    }
    private static final String CARD="SELECT id,deck,front,back,due,rung,revision,note,ord,phase,step,stability,difficulty,last,reps,lapses,begun,asleep FROM cards";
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
                new String[]{id(deck),id(MAX_CARDS)})){
            while(c.moveToNext()){
                checkCanceled();
                if(!filter.matches(c.getString(2),c.getString(3))||at++<Math.max(0,offset))continue;
                results.add(new Card(c));
                if(results.size()>LIST_LIMIT)break;
            }
        }
        return results;
    }
    /** Learning cards first, then what is due, then new cards up to the daily number, then learning cards a little early. */
    Card next(long deck,long now)throws IOException{
        SQLiteDatabase db=getReadableDatabase();
        Card card=one(db,"phase IN(1,3) AND due<=? ORDER BY due,id",deck,now);
        if(card==null)card=one(db,"phase=2 AND due<=? ORDER BY due,id",deck,now);
        if(card==null){
            Deck now1=deck(deck,now);
            if(now1!=null&&now1.fresh>0)card=one(db,"phase=0 AND ?>=0 ORDER BY due,id",deck,now);
        }
        return card!=null?card:one(db,"phase IN(1,3) AND due<=? ORDER BY due,id",deck,now+AHEAD);
    }
    private static Card one(SQLiteDatabase db,String where,long deck,long limit)throws IOException{
        try(Cursor c=db.rawQuery(CARD+" WHERE deck=? AND asleep=0 AND "+where+" LIMIT 1",new String[]{id(deck),id(limit)})){return c.moveToFirst()?new Card(c):null;}
    }
    /** Answers to show under the four buttons. */
    static StudyMemory.Next[] choices(Card card,double goal,long now){
        return StudyMemory.all(card.memory,now,daysBetween(card.memory.last,now),goal,card.id*31+card.reps+1);
    }
    void sleep(Card card,boolean asleep){
        ContentValues row=new ContentValues();row.put("asleep",asleep?1:0);row.put("revision",card.revision+1);
        getWritableDatabase().update("cards",row,"id=? AND revision=?",new String[]{id(card.id),id(card.revision)});
    }
    Card resumeDue(StudyReviewPosition position,long now)throws IOException{
        // A committed rating or an edit changes revision. Never reveal or grade a stale cursor.
        try(Cursor c=getReadableDatabase().rawQuery(CARD+" WHERE id=? AND deck=? AND revision=? AND due<=? AND asleep=0",
                new String[]{id(position.card),id(position.deck),id(position.revision),id(now+AHEAD)})){
            return c.moveToFirst()?new Card(c):null;
        }
    }
    void save(long deck,Card old,StudyText.Card card,long now)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            if(exists(db,deck,card,old==null?-1:old.id))throw new IOException("That exact front and back already exists in this deck.");
            if(old==null){
                if(cardCount(db,deck)>=MAX_CARDS)throw new IOException("This deck is full. Add a new deck.");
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
        if(cards.size()>StudyText.MAX_ROWS)throw new IOException("Import at most 50,000 cards at once.");
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            int existing=cardCount(db,deck),added=0;
            for(StudyText.Card card:cards){
                checkCanceled();
                if(exists(db,deck,card,-1))continue;
                if(existing+added>=MAX_CARDS)throw new IOException("This deck would exceed 100,000 cards. No cards imported.");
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
                if(!old.reviews.isEmpty()){
                    StudyMemory.State state=StudyMemory.known((int)Math.max(1,(old.due-old.reviews.get(old.reviews.size()-1).time)/86_400_000L),0,old.reviews.get(old.reviews.size()-1).time);
                    card.put("phase",state.phase);card.put("stability",state.stability);card.put("difficulty",state.difficulty);card.put("last",state.last);
                    card.put("reps",old.reviews.size());card.put("begun",old.reviews.get(0).time);
                }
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

    /** Exact, in-memory entitlement to undo one just-committed local answer. */
    static final class GradeReceipt{
        final long event,deck,card,due;final Card before;
        private GradeReceipt(long event,Card before,long due){this.event=event;this.before=before;deck=before.deck;card=before.id;this.due=due;}
    }
    static final class UndoUnavailable extends IOException{
        UndoUnavailable(){super("This answer is no longer the most recent unchanged review. Nothing was undone.");}
    }
    GradeReceipt gradeForSession(Card old,StudySchedule.Choice choice,double goal,long now)throws IOException{
        if(old.revision<0||old.revision>Long.MAX_VALUE-3)
            throw new IOException("This card’s review revision could not be advanced safely.");
        StudyMemory.Next after=choices(old,goal,now)[choice.ordinal()];
        // A review waits for a day, not for an hour of that day.
        long due=after.days>0?day(now,after.days):now+after.delay;
        int rung=rung(after.days);
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues change=memory(after.state);
            change.put("due",due);change.put("rung",rung);change.put("revision",old.revision+1);change.put("reps",old.reps+1);
            if(old.memory.phase==StudyMemory.REVIEW&&choice==StudySchedule.Choice.AGAIN)change.put("lapses",old.lapses+1);
            if(old.begun==0)change.put("begun",now);
            if(db.update("cards",change,"id=? AND deck=? AND revision=? AND due=? AND asleep=0",
                    new String[]{id(old.id),id(old.deck),id(old.revision),id(old.due)})!=1)
                throw new IOException("This card is no longer due or changed. Reopen review.");
            ContentValues log=new ContentValues();
            log.put("card",old.id);log.put("event_time",now);log.put("rating",choice.name());
            log.put("schedule_ver",StudyMemory.VERSION);log.put("rung_before",old.rung);log.put("due_before",old.due);
            log.put("rung_after",rung);log.put("due_after",due);
            long event=db.insertOrThrow("reviews",null,log);
            GradeReceipt receipt=new GradeReceipt(event,old,due);
            checkCanceled();db.setTransactionSuccessful();return receipt;
        }finally{db.endTransaction();}
    }
    static ContentValues memory(StudyMemory.State state){
        ContentValues row=new ContentValues();row.put("phase",state.phase);row.put("step",state.step);row.put("stability",state.stability);
        row.put("difficulty",state.difficulty);row.put("last",state.last);return row;
    }
    /** A rough level from 0 to 8, kept for the history of older versions. */
    static int rung(int days){int[] steps={1,3,7,14,30,60,120,240};int rung=0;while(rung<steps.length&&days>=steps[rung])rung++;return rung;}
    StudyReviewPosition undoLastAnswer(GradeReceipt last)throws IOException{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            checkCanceled();
            Card before=last.before;
            ContentValues restore=memory(before.memory);
            restore.put("due",before.due);restore.put("rung",before.rung);restore.put("reps",before.reps);restore.put("lapses",before.lapses);restore.put("begun",before.begun);
            // Do not roll the revision back: old screen/resume snapshots must stay invalid.
            long revision=before.revision+2;
            restore.put("revision",revision);
            if(db.update("cards",restore,"id=? AND deck=? AND revision=? AND due=?",
                    new String[]{id(last.card),id(last.deck),id(before.revision+1),id(last.due)})!=1)
                throw new UndoUnavailable();
            if(db.delete("reviews","id=? AND id=(SELECT MAX(id) FROM reviews) AND card=?",new String[]{id(last.event),id(last.card)})!=1)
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
