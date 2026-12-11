package dev.fastsearch.core;

/** Unit conversion for a snapshot only; unsupported and reported zero are distinct. */
public final class BatteryReadings {
    private static final long MAX_CURRENT_UA=100_000_000L, MAX_ESTIMATE_MS=30L*24*60*60*1000;
    public static final long UNKNOWN_CURRENT=Long.MIN_VALUE;
    public static final long UNKNOWN_ETA=-1;
    private BatteryReadings(){}
    public static Double milliamps(long microamps){
        if(microamps==Long.MIN_VALUE||microamps==Integer.MIN_VALUE
                ||microamps < -MAX_CURRENT_UA||microamps > MAX_CURRENT_UA)return null;
        return microamps/1000.0;
    }
    public static Double volts(int millivolts){
        return millivolts>0&&millivolts<=100_000?millivolts/1000.0:null;
    }
    public static Double celsius(int tenths){
        return tenths>=-800&&tenths<=1500?tenths/10.0:null;
    }
    public static Integer percent(int level,int max){
        if(max<=0||level<0||level>max)return null;
        return (int)((100L*level)/max);
    }
    /** Null is unavailable; rounding up avoids predicting an earlier time than Android reported. */
    public static Long remainingMinutes(long milliseconds,boolean charging){
        if(!charging||milliseconds<=0||milliseconds>MAX_ESTIMATE_MS)return null;
        return (milliseconds+59_999L)/60_000L;
    }
}
