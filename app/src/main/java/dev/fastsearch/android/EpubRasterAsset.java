package dev.fastsearch.android;

/** Passive PNG/JPEG identification. Final dimension checks run before Android raster decode. */
final class EpubRasterAsset {
    static final long MAX_SOURCE_PIXELS=16_000_000;
    static final int MAX_DIMENSION=8192;
    private EpubRasterAsset(){}
    static boolean matches(String type,byte[] bytes){
        if(bytes==null)return false;
        if("image/jpeg".equals(type))return bytes.length>=8&&(bytes[0]&255)==255&&(bytes[1]&255)==216&&(bytes[2]&255)==255;
        if(!"image/png".equals(type)||bytes.length<33)return false;
        int[] signature={137,80,78,71,13,10,26,10};
        for(int i=0;i<signature.length;i++)if((bytes[i]&255)!=signature[i])return false;
        if(read32(bytes,8)!=13||bytes[12]!='I'||bytes[13]!='H'||bytes[14]!='D'||bytes[15]!='R')return false;
        return bounds(read32(bytes,16),read32(bytes,20));
    }
    private static int read32(byte[] data,int at){
        return (data[at]&255)<<24|(data[at+1]&255)<<16|(data[at+2]&255)<<8|(data[at+3]&255);
    }
    static boolean bounds(int width,int height){
        return width>=1&&height>=1&&width<=MAX_DIMENSION&&height<=MAX_DIMENSION&&(long)width*height<=MAX_SOURCE_PIXELS;
    }
    static int sample(int width,int height){
        if(!bounds(width,height))return 0;
        int sample=1;
        while((width+sample-1)/sample>1280||(height+sample-1)/sample>1280
                ||(long)((width+sample-1)/sample)*((height+sample-1)/sample)>1_100_000)sample*=2;
        return sample;
    }
}
