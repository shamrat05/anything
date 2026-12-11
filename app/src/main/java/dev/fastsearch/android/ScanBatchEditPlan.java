package dev.fastsearch.android;

/** Immutable per-page change. The same recipe is used by live previews and the draft commit. */
final class ScanBatchEditPlan {
    final ScanPageTuning.Recipe recipe;
    final int turns;

    private ScanBatchEditPlan(ScanPageTuning.Recipe recipe,int turns){
        this.recipe=recipe;
        this.turns=turns;
    }

    static ScanBatchEditPlan of(ScanPageTuning.Recipe existing,int turns,ScanPageTuning.Mode preset,int delta){
        ScanPageTuning.Recipe target=existing;
        if(preset!=null){
            int contrast=preset==ScanPageTuning.Mode.COLOR?20:0;
            int threshold=ScanPageTuning.DEFAULT_THRESHOLD;
            if(preset!=existing.mode||contrast!=existing.contrast||threshold!=existing.threshold)
                target=new ScanPageTuning.Recipe(preset,contrast,threshold,existing.left,existing.top,
                        existing.right,existing.bottom,existing.corners);
        }
        return new ScanBatchEditPlan(target,Math.floorMod(turns+delta,4));
    }

    boolean changes(ScanPageTuning.Recipe existing,int existingTurns){return recipe!=existing||turns!=existingTurns;}
}
