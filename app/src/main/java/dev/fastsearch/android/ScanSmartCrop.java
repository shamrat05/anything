package dev.fastsearch.android;

/** Pure smart-crop policy: every evaluated thumbnail supplies its own four page edges. */
final class ScanSmartCrop {
    private ScanSmartCrop(){}
    static final class Crop {
        final ScanPerspective.Quad outline;
        private final ScanPerspective.Quad perspective;
        private final boolean ready;
        private final int left,top,right,bottom;

        private Crop(ScanPerspective.Quad outline,ScanPerspective.Quad perspective,int[] trim,boolean ready){
            this.outline=outline;this.perspective=perspective;this.ready=ready;
            left=trim==null?0:trim[0];top=trim==null?0:trim[1];right=trim==null?0:trim[2];bottom=trim==null?0:trim[3];
        }

        boolean canApplyAutomatically(){return ready;}

        ScanPageTuning.Recipe applyTo(ScanPageTuning.Recipe original,boolean colorCleanup){
            // A suggestion is never permission to replace geometry that already exists.
            if(original.cropped())return original;
            boolean preset=colorCleanup&&original.mode==ScanPageTuning.Mode.ORIGINAL;
            return new ScanPageTuning.Recipe(preset?ScanPageTuning.Mode.COLOR:original.mode,
                    preset?15:original.contrast,original.threshold,left,top,right,bottom,perspective);
        }
    }
    static Crop suggest(int[] pixels,int width,int height){
        if(pixels==null||width<48||height<48||(long)width*height>100_000L||pixels.length!=width*height)return null;
        ScanPerspective.Quad perspective=ScanCornerSuggestion.find(pixels,width,height);
        if(perspective==null)perspective=exposureAdjustedEdges(pixels,width,height);
        int[] trim=ScanPageTuning.suggest(pixels,width,height);
        // Only four independently supported full edges are enough for an automatic result.
        // Keep generous, potentially document-containing selections in review instead.
        boolean ready=safeForAutomatic(perspective,width,height);
        if(ready)return new Crop(perspective,perspective,null,true);
        // Keep genuine page skew when all four sloped edges are independently supported.
        if(perspective!=null&&safe(perspective,width,height)
                &&(trim==null||skew(perspective)>35))return new Crop(perspective,perspective,null,false);
        if(trim!=null){
            ScanPerspective.Quad box=ScanPerspective.Quad.rectangle(trim[0],trim[1],trim[2],trim[3]);
            if(safe(box,width,height))return new Crop(box,null,trim,false);
        }
        return perspective!=null&&safe(perspective,width,height)?new Crop(perspective,perspective,null,false):null;
    }
    private static ScanPerspective.Quad exposureAdjustedEdges(int[] pixels,int width,int height){
        int[] histogram=new int[256];
        for(int pixel:pixels){
            if((pixel>>>24)<240)return null;
            histogram[ScanPageTuning.luminance(pixel)]++;
        }
        int low=percentile(histogram,pixels.length/12);
        int high=percentile(histogram,pixels.length*11/12);
        // Try exposure compensation for a genuinely dim, high-contrast photo only.
        // Flat light paper on a similarly light table still needs reliable edges.
        if(high>=178||high<88||high-low<76)return null;
        int[] adjusted=new int[pixels.length];
        for(int i=0;i<pixels.length;i++){
            int value=(ScanPageTuning.luminance(pixels[i])-low)*230/(high-low);
            value=Math.max(0,Math.min(255,value));
            adjusted[i]=0xff000000|value*0x010101;
        }
        return ScanCornerSuggestion.find(adjusted,width,height);
    }

    private static int percentile(int[] histogram,int at){
        int count=0;
        for(int value=0;value<histogram.length;value++){
            count+=histogram[value];
            if(count>at)return value;
        }
        return 255;
    }

    private static boolean safeForAutomatic(ScanPerspective.Quad quad,int width,int height){
        if(!safe(quad,width,height))return false;
        long area=0;
        for(int i=0;i<4;i++){
            int next=(i+1)%4,x=quad.x(i),y=quad.y(i);
            if(x<12||x>988||y<12||y>988)return false;
            area+=(long)x*quad.y(next)-(long)y*quad.x(next);
        }
        // 40–93% of the image; smaller or near-frame-filling matches need review.
        return area>=800_000&&area<=1_860_000;
    }
    private static boolean safe(ScanPerspective.Quad quad,int width,int height){
        return quad!=null&&!quad.fullFrame()&&quad.plan(width,height)!=null;
    }
    private static int skew(ScanPerspective.Quad q){
        return Math.max(Math.max(Math.abs(q.y(0)-q.y(1)),Math.abs(q.y(3)-q.y(2))),
                Math.max(Math.abs(q.x(0)-q.x(3)),Math.abs(q.x(1)-q.x(2))));
    }
}
