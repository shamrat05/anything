package dev.fastsearch.android;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

/** Bounded, byte-exact policy shared by provider snapshots and host fixtures. */
final class ConnectedCopyPolicy {
    static final int MAX_BYTES=8*1024*1024;
    static final int BLOCK=64*1024;
    private ConnectedCopyPolicy(){}

    static boolean eligible(boolean folder,boolean virtual,long bytes){
        return !folder&&!virtual&&bytes>=0&&bytes<=MAX_BYTES;
    }
    static boolean sameMetadata(String id,String name,String type,long size,long modified,
                                String liveId,String liveName,String liveType,long liveSize,long liveModified){
        return id.equals(liveId)&&name.equals(liveName)&&type.equals(liveType)
                &&size==liveSize&&(modified<=0||modified==liveModified);
    }
    static String filename(String label){
        String clean=label.replaceAll("[^\\p{L}\\p{M}\\p{N} ._()_-]","_")
                .replaceAll("^[ .]+|[ .]+$","");
        int dot=clean.lastIndexOf('.');
        String suffix=dot>0?clean.substring(dot):"";
        if(!suffix.matches("\\.[A-Za-z0-9]{1,12}"))suffix="";
        if(clean.codePointCount(0,clean.length())>100){
            int limit=100-suffix.length();
            clean=clean.substring(0,clean.offsetByCodePoints(0,limit)).replaceAll("[ .]+$","")+suffix;
        }
        return clean.isEmpty()?"Local copy":clean;
    }
    static byte[] read(InputStream source,long size,BooleanSupplier canceled)throws IOException{
        if(!eligible(false,false,size))throw new IOException("This file needs a known size of 8 MiB or less.");
        byte[] copy=new byte[(int)size];
        for(int at=0;at<copy.length;){
            check(canceled);
            int count=source.read(copy,at,Math.min(BLOCK,copy.length-at));
            if(count<=0)throw new IOException("The provider returned fewer bytes than listed. Nothing was saved.");
            at+=count;
        }
        check(canceled);
        if(source.read()!=-1)throw new IOException("The provider returned more bytes than listed. Nothing was saved.");
        check(canceled);
        return copy;
    }
    static boolean match(byte[] original,int offset,byte[] returned,int count){
        if(offset<0||count<0||count>returned.length||count>original.length-offset)return false;
        for(int i=0;i<count;i++)if(original[offset+i]!=returned[i])return false;
        return true;
    }
    static void check(BooleanSupplier canceled)throws IOException{
        if(Thread.currentThread().isInterrupted()||canceled.getAsBoolean())throw new IOException("Local copy canceled.");
    }
}
