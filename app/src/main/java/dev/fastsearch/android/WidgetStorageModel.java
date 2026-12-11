package dev.fastsearch.android;

/** Pure storage calculations and privacy policy for Anything Tools. No path or file metadata. */
final class WidgetStorageModel {
    enum Display { HIDDEN, UNAVAILABLE, SNAPSHOT }

    final long available;
    final int usedPercent;

    private WidgetStorageModel(long available,int usedPercent){
        this.available=available;this.usedPercent=usedPercent;
    }

    static boolean canMeasure(boolean optedIn,boolean homeScreen){return optedIn&&homeScreen;}

    static Display display(boolean optedIn,boolean homeScreen,WidgetStorageModel snapshot){
        if(!canMeasure(optedIn,homeScreen))return Display.HIDDEN;
        return snapshot==null?Display.UNAVAILABLE:Display.SNAPSHOT;
    }

    static WidgetStorageModel measure(long total,long free,long available){
        if(total<=0||free<0||free>total||available<0||available>free)return null;
        long used=total-free;
        // Never misrepresent less-than-full as full or a nonempty volume as unused.
        int percent=used==0?0:free==0?100:Math.max(1,Math.min(99,(int)Math.round(100.0*used/total)));
        return new WidgetStorageModel(available,percent);
    }
}
