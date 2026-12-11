package dev.fastsearch.android;

/** Shared delay choices and interaction policy for the photo/video chrome. */
final class ViewerAutoHidePolicy {
    static final String PREFERENCE="viewerChromeSeconds";
    static final int DEFAULT_SECONDS=3;
    private static final int[] SECONDS={3,5,10,30,0};

    static int indexOf(int seconds){
        for(int i=0;i<SECONDS.length;i++)if(SECONDS[i]==seconds)return i;
        return 0;
    }

    static int choice(int index){
        return index>=0&&index<SECONDS.length?SECONDS[index]:DEFAULT_SECONDS;
    }

    static int delayMillis(int seconds){return choice(indexOf(seconds))*1000;}

    static boolean canHide(boolean displayingMedia,boolean accessibility,boolean keyboardFocus,
            boolean touching,boolean busy){
        return displayingMedia&&!accessibility&&!keyboardFocus&&!touching&&!busy;
    }

    private ViewerAutoHidePolicy(){}
}
