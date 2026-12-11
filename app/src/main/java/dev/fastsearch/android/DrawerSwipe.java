package dev.fastsearch.android;

/** Classifies the drawer swipe in logical-start coordinates and density-independent pixels. */
final class DrawerSwipe {
    static final int HOLD=0, REJECT=1, OPEN=2;
    private DrawerSwipe(){}

    static float openProgress(float closeDistance,float width){
        return 1f-clamp(closeDistance/Math.max(1f,width));
    }

    static float homeOffsetX(float open,boolean rtl){return rtl?-open:open;}

    static float homeScale(float open){return 1f-.015f*open;}

    // Let the footer settle sharp into place, rather than ghosting across Home.
    static float footerOpacity(float open){return clamp((open-.34f)/.66f);}

    static float closeBackdropFade(float startingFade,float elapsed){
        // Keep the frost until the controls have had time to slide away.
        return startingFade+(1f-startingFade)*clamp((elapsed-.48f)/.52f);
    }

    private static float clamp(float value){return Math.max(0f,Math.min(1f,value));}

    static boolean canStart(float startFromEdge,float backGestureInset){
        // Android's outer Back region is never excluded. Leave a small buffer around it.
        float start=backGestureInset>0?backGestureInset+4f:0f;
        return startFromEdge>=start&&startFromEdge<=start+28f;
    }

    static boolean shouldCommitClose(float distance,float width){
        float threshold=Math.min(168f,Math.max(88f,width*3f/10f));
        return distance>=threshold;
    }

    static boolean stayedWithinTapSlop(float dx,float dy,float slop){
        return Math.abs(dx)<=slop&&Math.abs(dy)<=slop;
    }

    static int classify(float inward,float cross){
        float vertical=Math.abs(cross);
        if(inward< -10f||vertical>=16f&&vertical>=inward*.85f)return REJECT;
        return inward>=52f&&inward>vertical*1.7f?OPEN:HOLD;
    }
}
