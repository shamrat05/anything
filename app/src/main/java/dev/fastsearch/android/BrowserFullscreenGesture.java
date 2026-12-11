package dev.fastsearch.android;

/** Bounded one-shot binding between an eligible page and one trusted Android input sequence. */
final class BrowserFullscreenGesture<T> {
    private static final long MAX_TAP_MS=500, MAX_AGE_MS=900;
    private final float slop;
    private T downPage, recentPage;
    private int downDevice;
    private float downX,downY;
    private long downAt,recentAt;

    BrowserFullscreenGesture(float slop){this.slop=slop;}

    void down(T page,int device,float x,float y,long time){
        cancel();
        if(page==null||device<=0||!position(x,y)||time<0)return;
        downPage=page;downDevice=device;downX=x;downY=y;downAt=time;
    }

    void move(int device,float x,float y){
        if(downPage!=null&&(device!=downDevice||!near(x,y)))cancel();
    }

    void up(int device,float x,float y,long time){
        T eligible=downPage;
        boolean tap=eligible!=null&&device==downDevice&&near(x,y)&&time>=downAt&&time-downAt<=MAX_TAP_MS;
        cancel();
        if(tap){recentPage=eligible;recentAt=time;}
    }

    void key(T page,long time){
        cancel();
        if(page!=null&&time>=0){recentPage=page;recentAt=time;}
    }

    T take(long now){
        T result=recentPage!=null&&now>=recentAt&&now-recentAt<=MAX_AGE_MS?recentPage:null;
        cancel();
        return result;
    }

    void cancel(){downPage=null;recentPage=null;}

    private boolean near(float x,float y){
        if(!position(x,y))return false;
        double dx=(double)x-downX,dy=(double)y-downY;
        return dx*dx+dy*dy<=slop*slop;
    }
    private static boolean position(float x,float y){return Float.isFinite(x)&&Float.isFinite(y);}
}
