package dev.fastsearch.android;

import java.util.Arrays;

/** Runs the actual detector and recipe policy without Android dependencies. */
final class ScanSmartCropProbe {
    private static final int W=220,H=172,BACKGROUND=0xff213047,PAGE=0xfff6f6e9;
    private static int checks;
    public static void main(String[] args){
        int[] left=scene(new int[]{18,20,164,20,164,139,18,139});
        int[] right=scene(new int[]{40,28,197,28,197,153,40,153});
        int[] beforeA=left.clone(),beforeB=right.clone();
        ScanSmartCrop.Crop a=ScanSmartCrop.suggest(left,W,H),b=ScanSmartCrop.suggest(right,W,H);
        check(a!=null&&b!=null,"both separately framed pages should be detected");
        check(a.outline.x(0)+50<b.outline.x(0)&&a.outline.x(1)+80<b.outline.x(1),
                "distinct normalized geometry; no reuse across pages");
        check(a.outline.y(0)+20<b.outline.y(0),"different top boundaries retained");
        check(Arrays.equals(left,beforeA)&&Arrays.equals(right,beforeB),"input pixels unchanged");
        ScanSmartCrop.Crop skewed=ScanSmartCrop.suggest(scene(new int[]{29,32,189,17,196,132,22,151}),W,H);
        check(skewed!=null&&skewed.applyTo(ScanPageTuning.ORIGINAL,false).straightened(),"genuine skew chooses perspective");
        check(skewed.outline.y(0)-skewed.outline.y(1)>50,"skewed edge stays sloped");
        check(skewed.canApplyAutomatically(),"well-framed independent straight edges qualify for automatic crop");
        ScanSmartCrop.Crop verySmall=ScanSmartCrop.suggest(scene(new int[]{55,44,163,44,163,118,55,118}),W,H);
        check(verySmall==null||!verySmall.canApplyAutomatically(),"small isolated matches are not automatically cropped");
        int[] dim=scene(new int[]{20,22,196,22,196,146,20,146});
        for(int i=0;i<dim.length;i++){
            int gray=ScanPageTuning.luminance(dim[i]);
            int darkened=gray*58/100;
            dim[i]=0xff000000|darkened*0x010101;
        }
        int[] dimOriginal=dim.clone();
        ScanSmartCrop.Crop dimCrop=ScanSmartCrop.suggest(dim,W,H);
        check(dimCrop!=null&&dimCrop.canApplyAutomatically(),"dim but clear paper edges are handled without brightening the original");
        check(Arrays.equals(dim,dimOriginal),"exposure-assisted edge checks do not modify the captured photo");
        int[] white=new int[W*H];Arrays.fill(white,PAGE);
        check(ScanSmartCrop.suggest(white,W,H)==null,"no four edges on all-white frame");
        int[] dark=new int[W*H];Arrays.fill(dark,BACKGROUND);
        check(ScanSmartCrop.suggest(dark,W,H)==null,"no four edges on dark frame");
        check(ScanSmartCrop.suggest(new int[16],4,4)==null&&ScanSmartCrop.suggest(new int[W*H-1],W,H)==null,
                "size/pixel count checked before processing");
        int[] stripe=new int[W*H];Arrays.fill(stripe,BACKGROUND);
        for(int y=63;y<110;y++)for(int x=0;x<W;x++)stripe[y*W+x]=PAGE;
        check(ScanSmartCrop.suggest(stripe,W,H)==null,"bright stripe is not a bounded page");
        ScanPageTuning.Recipe manual=new ScanPageTuning.Recipe(ScanPageTuning.Mode.BW,27,211,35,25,50,15);
        check(a.applyTo(manual,true)==manual,"manual geometry must remain exactly unchanged");
        ScanPageTuning.Recipe gray=new ScanPageTuning.Recipe(ScanPageTuning.Mode.GRAY,19,191,0,0,0,0);
        ScanPageTuning.Recipe grayCrop=a.applyTo(gray,true);
        check(grayCrop.mode==ScanPageTuning.Mode.GRAY&&grayCrop.contrast==19&&grayCrop.threshold==191&&grayCrop.cropped(),
                "existing cleanup style, contrast, and cutoff retained");
        ScanPageTuning.Recipe plain=a.applyTo(ScanPageTuning.ORIGINAL,false),color=a.applyTo(ScanPageTuning.ORIGINAL,true);
        check(plain.cropped()&&plain.mode==ScanPageTuning.Mode.ORIGINAL,"default applies crop only");
        check(color.cropped()&&color.mode==ScanPageTuning.Mode.COLOR&&color.contrast==15,
                "optional light cleanup only on original preset");
        check(color.left==plain.left&&color.top==plain.top&&color.right==plain.right&&color.bottom==plain.bottom,
                "cleanup does not modify selected geometry");
        System.out.println("PASS "+checks+" real smart crop detection/preservation cases");
    }

    private static int[] scene(int[] corners){
        int[] pixels=new int[W*H];
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            boolean inside=true;
            for(int i=0;i<4;i++){
                int j=(i+1)%4;
                int ax=corners[2*i],ay=corners[2*i+1],bx=corners[2*j],by=corners[2*j+1];
                if((long)(bx-ax)*(y-ay)-(long)(by-ay)*(x-ax)<0){inside=false;break;}
            }
            pixels[y*W+x]=inside?PAGE:BACKGROUND;
        }
        // Handwritten-text analogue in the inner area, away from the page edges.
        for(int y=61;y<117;y+=12)for(int x=63;x<138;x++)pixels[y*W+x]=0xff324054;
        return pixels;
    }
    private static void check(boolean yes,String why){if(!yes)throw new AssertionError(why);checks++;}
}
