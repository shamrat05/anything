package dev.fastsearch.android;

/** Main-thread latch: exactly one returned capture waits for this Activity's private workspace. */
final class ScanCameraReturn {
    private boolean ready,returned,reading;
    void workspaceReady(){ready=true;}
    boolean ready(){return ready;}
    void returned(){returned=true;}
    boolean confirmed(){return returned;}
    boolean reading(){return reading;}
    void clear(){returned=false;reading=false;}
    boolean begin(boolean hasOwnedSlot){
        if(!ready||!returned||reading||!hasOwnedSlot)return false;
        reading=true;return true;
    }
}
