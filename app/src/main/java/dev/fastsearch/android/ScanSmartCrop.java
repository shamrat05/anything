package dev.fastsearch.android;

/** Pure smart-crop policy: every evaluated thumbnail supplies its own four page edges. */
final class ScanSmartCrop {
    private ScanSmartCrop(){}
    static final class Crop {
        final ScanPerspective.Quad outline;
        private final ScanPerspective.Quad perspective;
        private final int left,top,right,bottom;

        private Crop(ScanPerspective.Quad outline,ScanPerspective.Quad perspective,int[] trim){
            this.outline=outline;this.perspective=perspective;
            left=trim==null?0:trim[0];top=trim==null?0:trim[1];right=trim==null?0:trim[2];bottom=trim==null?0:trim[3];
        }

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
        int[] trim=ScanPageTuning.suggest(pixels,width,height);
        // Keep genuine page skew when all four sloped edges are independently supported.
        if(perspective!=null&&safe(perspective,width,height)
                &&(trim==null||skew(perspective)>35))return new Crop(perspective,perspective,null);
        if(trim!=null){
            ScanPerspective.Quad box=ScanPerspective.Quad.rectangle(trim[0],trim[1],trim[2],trim[3]);
            if(safe(box,width,height))return new Crop(box,null,trim);
        }
        return perspective!=null&&safe(perspective,width,height)?new Crop(perspective,perspective,null):null;
    }
    private static boolean safe(ScanPerspective.Quad quad,int width,int height){
        return quad!=null&&!quad.fullFrame()&&quad.plan(width,height)!=null;
    }
    private static int skew(ScanPerspective.Quad q){
        return Math.max(Math.max(Math.abs(q.y(0)-q.y(1)),Math.abs(q.y(3)-q.y(2))),
                Math.max(Math.abs(q.x(0)-q.x(3)),Math.abs(q.x(1)-q.x(2))));
    }
}
