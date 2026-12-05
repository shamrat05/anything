package dev.fastsearch.android;

final class BrowserFinishedDownloadReceiptTest {
    private static int checks;
    private static void check(boolean condition,String context){
        if(!condition)throw new AssertionError(context);
        checks++;
    }

    public static void main(String[] args){
        BrowserFinishedDownloadReceipt receipt=BrowserFinishedDownloadReceipt.create(
                142,"clip (1).mp4","Download/Archive/Videos/",23,98,10_023,1_000,71);
        check(receipt!=null,"exact verified publish receipt");
        check(receipt.matchesRow(142,"clip (1).mp4","Download/Archive/Videos/",true,false),"collision name and subfolder preserved");
        check(receipt.matchesFile(true,23,98,10_023,1_000,71),"exact verified single-link file");
        check(!receipt.matchesRow(143,"clip (1).mp4","Download/Archive/Videos/",true,false),"another job with same display rejected");
        check(!receipt.matchesRow(142,"clip.mp4","Download/Archive/Videos/",true,false),"unverified pre-collision name rejected");
        check(!receipt.matchesRow(142,"clip (1).mp4","Download/Videos/",true,false),"moved result won't open a different destination");
        check(!receipt.matchesRow(142,"clip (1).mp4","Download/Archive/Videos/",false,false),"foreign same-name row rejected");
        check(!receipt.matchesRow(142,"clip (1).mp4","Download/Archive/Videos/",true,true),"pending item cannot be opened");
        check(!receipt.matchesFile(false,23,98,10_023,1_000,71),"nonregular or multiply linked file rejected");
        check(!receipt.matchesFile(true,24,98,10_023,1_000,71),"different mount identity rejected");
        check(!receipt.matchesFile(true,23,99,10_023,1_000,71),"recycled row ID with replacement rejected");
        check(!receipt.matchesFile(true,23,98,9_999,1_000,71),"size changed since verified publish");
        check(!receipt.matchesFile(true,23,98,10_023,1_001,71),"mtime seconds changed");
        check(!receipt.matchesFile(true,23,98,10_023,1_000,72),"mtime nanoseconds changed");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download/",0,1,1,0,0)!=null,"root Downloads accepted");
        check(BrowserFinishedDownloadReceipt.create(0,"clip.mp4","Download/",0,1,1,0,0)==null,"no id rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Documents/",0,1,1,0,0)==null,"other storage rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download/../",0,1,1,0,0)==null,"relative traversal rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download//",0,1,1,0,0)==null,"empty folder rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"one/two.mp4","Download/",0,1,1,0,0)==null,"path as display rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"one\\two.mp4","Download/",0,1,1,0,0)==null,"alternate separator rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download/",0,0,1,0,0)==null,"no stored inode rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download/",0,1,0,0,0)==null,"empty partial output rejected");
        check(BrowserFinishedDownloadReceipt.create(1,"clip.mp4","Download/",0,1,1,0,-1)==null,"missing subsecond timestamp rejected");
        System.out.println("PASS "+checks+" finished-download exact receipt checks");
    }
}
