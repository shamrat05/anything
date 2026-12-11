package dev.fastsearch.android;

/** One requested transition per deliberate vertical page swipe; never reacts to unowned scrolling. */
final class BrowserScrollChrome {
    enum Change { NONE, HIDE, SHOW }

    private final int slop, hideDistance, showDistance, startBand;
    private float startX,startY,lastFingerY;
    private boolean tracking;
    private int axis, travel, fingerSign;

    BrowserScrollChrome(int slop,int hideDistance,int showDistance,int startBand){
        this.slop=slop;this.hideDistance=hideDistance;this.showDistance=showDistance;this.startBand=startBand;
    }

    void begin(float x,float y){
        cancel();tracking=true;startX=x;startY=lastFingerY=y;
    }

    void move(float x,float y){
        if(!tracking)return;
        float dx=Math.abs(x-startX),dy=Math.abs(y-startY);
        if(axis==0&&Math.max(dx,dy)>=slop){
            // A mostly horizontal swipe, text gesture or jitter should never hide controls.
            if(dx>dy*1.2f)axis=-1;
            else if(dy>dx*1.2f)axis=1;
        }
        float delta=lastFingerY-y;
        if(axis==1&&Math.abs(delta)>=1f){
            int sign=delta>0?1:-1;
            if(fingerSign!=0&&fingerSign!=sign)travel=0;
            fingerSign=sign;
        }
        lastFingerY=y;
    }

    void scrolled(int previousY,int currentY){
        if(!tracking||axis!=1||fingerSign==0||previousY==currentY)return;
        long delta=(long)currentY-previousY;
        if((delta>0?1:-1)!=fingerSign)return;
        int bound=hideDistance*2;
        travel=(int)Math.max(-bound,Math.min(bound,travel+delta));
    }

    Change finish(boolean hidden,int scrollY){
        Change value=Change.NONE;
        if(tracking&&axis==1){
            if(hidden&&(travel<=-showDistance||(fingerSign<0&&scrollY<=startBand)))value=Change.SHOW;
            else if(!hidden&&scrollY>startBand&&travel>=hideDistance)value=Change.HIDE;
        }
        cancel();
        return value;
    }

    void cancel(){tracking=false;axis=0;travel=0;fingerSign=0;}
}
