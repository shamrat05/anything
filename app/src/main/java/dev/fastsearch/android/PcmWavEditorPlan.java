package dev.fastsearch.android;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;

final class PcmWavEditorPlan {
    private PcmWavEditorPlan(){}
    static long frame(String seconds,PcmWavStage.Layout source)throws IOException{
        final String value=seconds==null?"":seconds.trim();
        if(!value.matches("[0-9]{1,7}(\\.[0-9]{1,6})?"))
            throw new IOException("Enter seconds, for example 2.500.");
        BigDecimal time=new BigDecimal(value);
        // The displayed end uses ceiling; snap it to the final frame on round-trip.
        if(time.compareTo(new BigDecimal(end(source)))>0)
            throw new IOException("Choose a time within this WAV.");
        return Math.min(source.frames(),time.multiply(BigDecimal.valueOf(source.rate))
                .setScale(0,RoundingMode.HALF_UP).longValueExact());
    }
    static String end(PcmWavStage.Layout source){return time(source.frames(),source.rate,RoundingMode.CEILING);}
    static String midpoint(PcmWavStage.Layout source){
        return time(source.frames()/2,source.rate,RoundingMode.HALF_UP);
    }
    private static String time(long frames,long rate,RoundingMode rounding){
        return BigDecimal.valueOf(frames).divide(BigDecimal.valueOf(rate),6,rounding)
                .stripTrailingZeros().toPlainString();
    }
}
