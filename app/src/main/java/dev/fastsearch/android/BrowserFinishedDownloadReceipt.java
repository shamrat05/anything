package dev.fastsearch.android;

/** Scalar snapshot of an exact Downloads row at the instant of verified publication. */
final class BrowserFinishedDownloadReceipt {
    final long rowId, device, inode, size, modifiedSeconds, modifiedNanos;
    final String display, path;

    private BrowserFinishedDownloadReceipt(long rowId,String display,String path,long device,long inode,long size,
                                           long modifiedSeconds,long modifiedNanos){
        this.rowId=rowId;this.display=display;this.path=path;this.device=device;this.inode=inode;
        this.size=size;this.modifiedSeconds=modifiedSeconds;this.modifiedNanos=modifiedNanos;
    }

    static BrowserFinishedDownloadReceipt create(long rowId,String display,String path,long device,long inode,long size,
                                                 long modifiedSeconds,long modifiedNanos){
        if(rowId<=0||!localName(display)||path==null||!path.startsWith("Download/")||!path.endsWith("/")
                ||path.length()>1024||inode==0||size<=0||modifiedNanos<0||modifiedNanos>=1_000_000_000L)return null;
        if(!"Download/".equals(path)){
            for(String folder:path.substring("Download/".length(),path.length()-1).split("/",-1))
                if(!localName(folder))return null;
        }
        return new BrowserFinishedDownloadReceipt(rowId,display,path,device,inode,size,modifiedSeconds,modifiedNanos);
    }

    private static boolean localName(String name){
        return name!=null&&!name.isEmpty()&&name.length()<=255&&!name.equals(".")&&!name.equals("..")
                &&name.chars().noneMatch(c->c<32||c==127||c=='/'||c=='\\');
    }

    boolean matchesRow(long actualId,String actualDisplay,String actualPath,boolean owned,boolean pending){
        return owned&&!pending&&rowId==actualId&&display.equals(actualDisplay)&&path.equals(actualPath);
    }

    boolean matchesFile(boolean regular,long actualDevice,long actualInode,long actualSize,
                        long actualModifiedSeconds,long actualModifiedNanos){
        return regular&&device==actualDevice&&inode==actualInode&&size==actualSize
                &&modifiedSeconds==actualModifiedSeconds&&modifiedNanos==actualModifiedNanos;
    }
}
