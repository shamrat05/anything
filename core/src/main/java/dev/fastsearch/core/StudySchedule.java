package dev.fastsearch.core;

/** Stable local rung scheduler; no FSRS/Deck sync or inferred retention. */
public final class StudySchedule {
    private static final long MINUTE=60_000L,DAY=86_400_000L;
    private static final int[] DAYS={0,1,3,7,14,30,60,120,240};
    public static final int VERSION=1,MAX_RUNG=DAYS.length-1;
    public enum Choice{AGAIN,HARD,GOOD,EASY}
    public static final class Next {
        public final int rung;public final long due,delay;
        Next(int rung,long due,long delay){this.rung=rung;this.due=due;this.delay=delay;}
        public String interval(){
            if(delay<60*MINUTE)return delay/MINUTE+"m";
            if(delay<DAY)return delay/(60*MINUTE)+"h";
            return delay/DAY+"d";
        }
    }
    public static Next after(int rung,Choice rating,long wallTime){
        if(rung<0||rung>MAX_RUNG||wallTime<0||wallTime>Long.MAX_VALUE-DAYS[MAX_RUNG]*DAY)
            throw new IllegalArgumentException("Invalid review state");
        int now;long interval;
        switch(rating){
            case AGAIN: now=0;interval=10*MINUTE;break;
            case HARD: now=rung;interval=now==0?DAY/2:DAYS[now]*DAY;break;
            case GOOD: now=Math.min(MAX_RUNG,rung+1);interval=DAY*DAYS[now];break;
            default: now=Math.min(MAX_RUNG,rung+2);interval=DAY*DAYS[now];break;
        }
        return new Next(now,wallTime+interval,interval);
    }
    private StudySchedule(){}
}
