package dev.fastsearch.android;

/** Suggests a bright sheet with four independently supported straight edges. Never applies a crop. */
final class ScanCornerSuggestion {
    private static final int SCANS=25;
    private ScanCornerSuggestion(){}
    static ScanPerspective.Quad find(int[] pixels,int width,int height){
        if(pixels==null||width<48||height<48||(long)width*height>100_000||pixels.length!=width*height)return null;
        int[] lum=new int[pixels.length];
        for(int i=0;i<lum.length;i++)lum[i]=(pixels[i]>>>24)<240?-1:ScanPageTuning.luminance(pixels[i]);
        Line top=edge(lum,width,height,true,false),bottom=edge(lum,width,height,true,true);
        Line left=edge(lum,width,height,false,false),right=edge(lum,width,height,false,true);
        if(top==null||bottom==null||left==null||right==null)return null;
        double[][] points={meet(top,left),meet(top,right),meet(bottom,right),meet(bottom,left)};
        for(double[] p:points)if(p==null||p[0]<4||p[0]>width-5||p[1]<4||p[1]>height-5)return null;
        if(!support(lum,width,height,points[0],points[1],true,false)
                ||!support(lum,width,height,points[1],points[2],false,true)
                ||!support(lum,width,height,points[3],points[2],true,true)
                ||!support(lum,width,height,points[0],points[3],false,false))return null;
        int[] coordinates=new int[8];
        for(int i=0;i<4;i++){
            // Extend a couple of thumbnail pixels outward to avoid shaving the page.
            coordinates[2*i]=(int)Math.round((points[i][0]+(i==0||i==3?-2:2))*1000/width);
            coordinates[2*i+1]=(int)Math.round((points[i][1]+(i<2?-2:2))*1000/height);
        }
        return ScanPerspective.Quad.of(coordinates);
    }
    private static Line edge(int[] lum,int w,int h,boolean horizontal,boolean reverse){
        int length=horizontal?w:h, depth=horizontal?h:w,n=0;
        int[] xs=new int[SCANS],ys=new int[SCANS];
        for(int i=0;i<SCANS;i++){
            int x=length/4+(length/2-1)*i/(SCANS-1);
            for(int d=4;d<=depth*2/5;d++){
                int y=reverse?depth-1-d:d,step=reverse?-1:1;
                if(contrast(lum,w,h,x,y,step,horizontal)){
                    xs[n]=x;ys[n]=y;n++;break;
                }
            }
        }
        int minimum=SCANS*4/5;
        if(n<minimum)return null;
        // Use a median pair slope so a few bright foreground marks cannot set the candidate edge.
        double[] slopes=new double[n*(n-1)/2];int count=0;
        for(int a=0;a<n;a++)for(int b=a+1;b<n;b++)
            if(xs[b]-xs[a]>=length/10)slopes[count++]=(ys[b]-ys[a])/(double)(xs[b]-xs[a]);
        if(count==0)return null;
        java.util.Arrays.sort(slopes,0,count);
        double slope=slopes[count/2];
        if(Math.abs(slope)>0.6)return null;
        double[] offsets=new double[n];
        for(int i=0;i<n;i++)offsets[i]=ys[i]-slope*xs[i];
        java.util.Arrays.sort(offsets);double offset=offsets[n/2];
        int agreeing=0;
        for(int i=0;i<n;i++)if(Math.abs(ys[i]-slope*xs[i]-offset)<=1.65)agreeing++;
        return agreeing>=minimum?new Line(slope,offset):null;
    }
    private static boolean contrast(int[] lum,int w,int h,int x,int y,int step,boolean horizontal){
        int depth=horizontal?h:w;
        if(y-3*step<0||y-3*step>=depth||y+3*step<0||y+3*step>=depth)return false;
        int outside=0,inside=0;
        for(int i=1;i<=3;i++){
            int ext=pixel(lum,w,x,y-i*step,horizontal),in=pixel(lum,w,x,y+i*step,horizontal);
            if(ext<0||in<0)return false;
            outside+=ext;inside+=in;
        }
        return outside<=3*143&&inside>=3*174&&inside-outside>=3*52;
    }
    private static boolean support(int[] lum,int w,int h,double[] a,double[] b,boolean horizontal,boolean reverse){
        int qualified=0;
        for(int i=1;i<=19;i++){
            double t=i/20.0;
            int x=(int)Math.round(a[horizontal?0:1]*(1-t)+b[horizontal?0:1]*t);
            int y=(int)Math.round(a[horizontal?1:0]*(1-t)+b[horizontal?1:0]*t);
            int step=reverse?-1:1;
            if(contrast(lum,w,h,x,y,step,horizontal)||contrast(lum,w,h,x,y-1,step,horizontal)
                    ||contrast(lum,w,h,x,y+1,step,horizontal))qualified++;
        }
        return qualified>=16;
    }
    private static int pixel(int[] lum,int w,int along,int depth,boolean horizontal){
        return lum[horizontal?depth*w+along:along*w+depth];
    }
    private static double[] meet(Line horizontal,Line vertical){
        double divisor=1-horizontal.slope*vertical.slope;
        if(Math.abs(divisor)<0.64)return null;
        double x=(vertical.offset+vertical.slope*horizontal.offset)/divisor;
        return new double[]{x,horizontal.slope*x+horizontal.offset};
    }
    private static final class Line {
        final double slope,offset;
        Line(double slope,double offset){this.slope=slope;this.offset=offset;}
    }
}
