package dev.fastsearch.android;

/** Bounded inverse homography for an ordered quadrilateral on the EXIF-oriented source. */
final class ScanPerspective {
    static final int UNIT=1000, MIN_INPUT_EDGE=16;
    private static final int MIN_SIDE=46, MIN_CROSS=2000, MIN_DOUBLED_AREA=150_000;
    private ScanPerspective(){}

    static final class Quad {
        private final int[] q; // TL, TR, BR, BL; x/y pairs, 0..UNIT
        private final double a,b,c,d,e,f,g,h;

        private Quad(int[] points,double g,double h){
            q=points;this.g=g;this.h=h;
            c=x(0)/(double)UNIT;f=y(0)/(double)UNIT;
            a=(x(1)/(double)UNIT)*(1+g)-c;b=(x(3)/(double)UNIT)*(1+h)-c;
            d=(y(1)/(double)UNIT)*(1+g)-f;e=(y(3)/(double)UNIT)*(1+h)-f;
        }
        int x(int corner){return q[2*corner];}
        int y(int corner){return q[2*corner+1];}

        static Quad rectangle(int left,int top,int right,int bottom){
            return of(left,top,UNIT-right,top,UNIT-right,UNIT-bottom,left,UNIT-bottom);
        }
        static Quad of(int... points){
            if(points==null||points.length!=8)return null;
            int[] q=points.clone();
            for(int p:q)if(p<0||p>UNIT)return null;
            if(q[2]-q[0]<MIN_SIDE||q[4]-q[6]<MIN_SIDE||q[7]-q[1]<MIN_SIDE||q[5]-q[3]<MIN_SIDE)return null;
            int area=0;
            for(int i=0;i<4;i++){
                int p=2*i,n=2*((i+1)&3),m=2*((i+2)&3);
                int dx=q[n]-q[p],dy=q[n+1]-q[p+1];
                if(dx*(q[m+1]-q[n+1])-dy*(q[m]-q[n])<MIN_CROSS)return null;
                area+=q[p]*q[n+1]-q[p+1]*q[n];
            }
            if(area<MIN_DOUBLED_AREA)return null;
            double dx1=q[2]-q[4],dx2=q[6]-q[4],dx3=q[0]-q[2]+q[4]-q[6];
            double dy1=q[3]-q[5],dy2=q[7]-q[5],dy3=q[1]-q[3]+q[5]-q[7];
            double det=dx1*dy2-dx2*dy1;
            if(Math.abs(det)<MIN_CROSS)return null;
            double g=(dx3*dy2-dx2*dy3)/det,h=(dx1*dy3-dx3*dy1)/det;
            // The denominator is affine. Bounding its corner values bounds the entire page
            // and rejects near-poles or extreme corner stretching before any bitmap allocation.
            if(!stable(1+g)||!stable(1+h)||!stable(1+g+h))return null;
            return new Quad(q,g,h);
        }
        Quad move(int corner,int x,int y){
            if(corner<0||corner>=4)return null;
            int[] next=q.clone();next[2*corner]=x;next[2*corner+1]=y;
            return of(next);
        }
        boolean fullFrame(){return q[0]==0&&q[1]==0&&q[2]==UNIT&&q[3]==0&&q[4]==UNIT&&q[5]==UNIT&&q[6]==0&&q[7]==UNIT;}
        double sourceX(double x,double y){return (a*x+b*y+c)/(1+g*x+h*y);}
        double sourceY(double x,double y){return (d*x+e*y+f)/(1+g*x+h*y);}

        Plan plan(int inputWidth,int inputHeight){
            if(inputWidth<MIN_INPUT_EDGE||inputHeight<MIN_INPUT_EDGE||inputWidth>2400||inputHeight>2400
                    ||(long)inputWidth*inputHeight>3_200_000)return null;
            double w=(length(0,1,inputWidth,inputHeight)+length(3,2,inputWidth,inputHeight))/2;
            double hSize=(length(0,3,inputWidth,inputHeight)+length(1,2,inputWidth,inputHeight))/2;
            double limit=Math.max(inputWidth,inputHeight);
            double scale=Math.min(1,Math.min(limit/Math.max(w,hSize),Math.sqrt((double)inputWidth*inputHeight/(w*hSize))));
            int outW=Math.max(1,(int)Math.floor(w*scale+1e-7)),outH=Math.max(1,(int)Math.floor(hSize*scale+1e-7));
            if((long)outW*outH>(long)inputWidth*inputHeight)return null;
            return new Plan(outW,outH,new float[]{
                    (float)(inputWidth*a/outW),(float)(inputWidth*b/outH),(float)(inputWidth*c),
                    (float)(inputHeight*d/outW),(float)(inputHeight*e/outH),(float)(inputHeight*f),
                    (float)(g/outW),(float)(h/outH),1f
            });
        }
        private double length(int i,int j,int w,int h){
            return Math.hypot((x(i)-x(j))*(double)w/UNIT,(y(i)-y(j))*(double)h/UNIT);
        }
        private static boolean stable(double z){return z>=0.25&&z<=4;}
    }

    static final class Plan {
        final int width,height;
        private final float[] map;
        Plan(int w,int h,float[] map){width=w;height=h;this.map=map;}
        /** Android Matrix order, maps rectangular output pixels to the selected source pixels. */
        float[] destinationToSource(){return map.clone();}
    }
}
