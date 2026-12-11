package dev.fastsearch.android;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Verifies and installs immutable, application-bundled model bytes; never takes user input. */
final class OcrModelStore {
    private static final long MAX_MODEL=8L<<20;
    interface Source {InputStream open()throws IOException;}
    private OcrModelStore(){}

    static void ensure(Path target,String expected,Source bundled)throws IOException{
        interrupted();
        if(Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)&&Files.size(target)<=MAX_MODEL){
            try(InputStream existing=Files.newInputStream(target,LinkOption.NOFOLLOW_LINKS)){
                if(expected.equals(digest(existing,null)))return;
            }catch(InterruptedIOException canceled){throw canceled;}
            catch(IOException corrupt){/* Replace the private unreadable/corrupted model with the bundled one. */}
        }
        Path temporary=Files.createTempFile(target.getParent(),"ocr-model-", ".tmp");
        try{
            try(InputStream in=bundled.open();FileOutputStream out=new FileOutputStream(temporary.toFile())){
                if(!expected.equals(digest(in,out)))throw new IOException("The bundled offline language data failed verification.");
                out.getFD().sync();
            }
            interrupted();
            try{Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(java.nio.file.AtomicMoveNotSupportedException unavailable){
                // In the same private directory; only validated complete bytes are ever moved.
                Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING);
            }
        }finally{Files.deleteIfExists(temporary);}
    }

    private static String digest(InputStream input,FileOutputStream copy)throws IOException{
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] bytes=new byte[65536];long total=0;
            for(int n;(n=input.read(bytes))!=-1;){
                interrupted();
                if(n==0||total+n>MAX_MODEL)throw new IOException("The offline language data exceeds its verification limit.");
                total+=n;digest.update(bytes,0,n);if(copy!=null)copy.write(bytes,0,n);
            }
            StringBuilder hex=new StringBuilder(64);
            for(byte b:digest.digest()){
                int v=b&255;
                hex.append(Character.forDigit(v>>>4,16)).append(Character.forDigit(v&15,16));
            }
            return hex.toString();
        }catch(NoSuchAlgorithmException unavailable){throw new IOException("Offline model verification is unavailable.",unavailable);}
    }
    private static void interrupted()throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Canceled.");
    }
}
