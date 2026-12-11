package dev.fastsearch.android;

/** A local, portable-to-test cursor. This contains no card or deck text. */
final class StudyReviewPosition {
    static final int MAX_LENGTH=96;
    final long deck,card,revision;
    final boolean revealed;

    StudyReviewPosition(long deck,long card,long revision,boolean revealed){
        if(deck<=0||card<=0||revision<0)throw new IllegalArgumentException("Invalid review position");
        this.deck=deck;this.card=card;this.revision=revision;this.revealed=revealed;
    }
    String encode(){return "1:"+deck+":"+card+":"+revision+":"+(revealed?"1":"0");}
    static StudyReviewPosition parse(String encoded){
        if(encoded==null||encoded.isEmpty()||encoded.length()>MAX_LENGTH)return null;
        String[] part=encoded.split(":",-1);
        if(part.length!=5||!part[0].equals("1")||!(part[4].equals("0")||part[4].equals("1")))return null;
        try{
            StudyReviewPosition pos=new StudyReviewPosition(Long.parseLong(part[1]),Long.parseLong(part[2]),
                    Long.parseLong(part[3]),part[4].equals("1"));
            return pos.encode().equals(encoded)?pos:null;
        }catch(IllegalArgumentException badRecord){return null;}
    }
}
