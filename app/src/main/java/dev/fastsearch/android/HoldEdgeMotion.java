package dev.fastsearch.android;

/** Signed scroll velocity (pixels per second) for a held point at the edge of a list viewport. */
final class HoldEdgeMotion {
    private static final float EDGE_DP=56f, MIN_DP_PER_SECOND=96f, MAX_DP_PER_SECOND=960f;
    private HoldEdgeMotion() {}

    static float velocity(float x,float y,int left,int top,int right,int bottom,float density){
        float band=Math.min(EDGE_DP*density,(bottom-top)/4f);
        if(!(band>0)||!(x>=left&&x<right&&y>=top&&y<bottom))return 0f;
        float distanceTop=y-top,distanceBottom=bottom-y;
        boolean upward=distanceTop<distanceBottom;
        float distance=upward?distanceTop:distanceBottom;
        if(distance>=band)return 0f;
        float depth=1f-distance/band;
        float step=density*(MIN_DP_PER_SECOND+(MAX_DP_PER_SECOND-MIN_DP_PER_SECOND)*depth*depth);
        return upward?-step:step;
    }

    /** Don't turn one delayed frame into a jump across several targets. */
    static float movement(float velocity,long elapsedMillis){
        return velocity*Math.max(0L,Math.min(elapsedMillis,32L))/1000f;
    }
}
