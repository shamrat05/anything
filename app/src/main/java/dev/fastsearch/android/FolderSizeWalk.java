package dev.fastsearch.android;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Bounded logical size: regular files including hidden files, not links or special nodes. */
final class FolderSizeWalk {
    static final int ENTRY_LIMIT = 120_000;
    private static final int MAX_DEPTH = 48;
    long bytes;
    boolean readable, partial, denied;
    private boolean stopped;
    private int remaining;
    private final BooleanSupplier shouldStop;

    private FolderSizeWalk(int limit, BooleanSupplier shouldStop) {
        remaining=limit;
        this.shouldStop=shouldStop;
    }

    static FolderSizeWalk measure(Path folder, int limit, BooleanSupplier shouldStop) {
        return measureWithin(null,folder,limit,shouldStop);
    }

    /** Use only the public alias for an ordinary folder under this Android user's backing storage. */
    static String sharedFolderAlias(String path, String backing, String alias) {
        String prefix=backing+"/", publicPrefix=alias+"/";
        String relative=path.startsWith(prefix)?path.substring(prefix.length())
                :path.startsWith(publicPrefix)?path.substring(publicPrefix.length()):null;
        if(relative==null||relative.isEmpty()||relative.length()>4096||relative.indexOf('\0')>=0)return null;
        String[] parts=relative.split("/",-1);
        // Android restricts app data/obb and sometimes other Android subdirectories in the public
        // alias. A filtered view must not be treated as an exact total of the backing folder.
        if(parts[0].equals("Android"))return null;
        for(String part:parts)if(part.isEmpty()||part.equals(".")||part.equals(".."))return null;
        return publicPrefix+relative;
    }

    static FolderSizeWalk measureWithin(Path anchor, Path folder, int limit, BooleanSupplier shouldStop) {
        FolderSizeWalk result = new FolderSizeWalk(limit, shouldStop);
        try {
            if(result.stopRequested())return result;
            if(anchor!=null){
                if(!folder.startsWith(anchor)||folder.equals(anchor))return result;
                Path component=anchor;
                for(Path name:anchor.relativize(folder)){
                    if(result.stopRequested())return result;
                    component=component.resolve(name);
                    if(!attributes(component).isDirectory())return result;
                }
            }
            BasicFileAttributes top=attributes(folder);
            if(top.isDirectory())result.visit(folder,top,0);
        } catch(AccessDeniedException|SecurityException denied){result.denied=result.partial=true;}
        catch(IOException unavailable){result.partial=true;}
        return result;
    }

    private void visit(Path folder, BasicFileAttributes before, int depth) {
        if(depth>=MAX_DEPTH||stopRequested()) { partial=true;return; }
        try(DirectoryStream<Path> children=Files.newDirectoryStream(folder)) {
            if(!sameDirectory(before,attributes(folder))) {partial=true;return;}
            if(depth==0)readable=true;
            for(Path child:children) {
                if(stopRequested())return;
                if(remaining--==0) { stopped=partial=true;return; }
                try {
                    BasicFileAttributes info=attributes(child);
                    if(info.isDirectory())visit(child,info,depth+1);
                    else if(info.isRegularFile()){
                        long size=info.size();
                        if(size<0||bytes>Long.MAX_VALUE-size){bytes=Long.MAX_VALUE;partial=true;}
                        else bytes+=size;
                    }
                } catch(IOException|SecurityException unavailable){partial=true;}
                if(stopped)return;
            }
            if(!sameDirectory(before,attributes(folder)))partial=true;
        } catch(AccessDeniedException|SecurityException blocked){if(depth==0&&!readable)denied=true;partial=true;}
        catch(IOException|DirectoryIteratorException unavailable){partial=true;}
    }

    private boolean stopRequested() {
        if(stopped||shouldStop.getAsBoolean()){stopped=partial=true;return true;}
        return false;
    }

    private static BasicFileAttributes attributes(Path path)throws IOException{
        return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean sameDirectory(BasicFileAttributes before,BasicFileAttributes after){
        return after.isDirectory()&&Objects.equals(before.fileKey(),after.fileKey())
                &&before.lastModifiedTime().equals(after.lastModifiedTime());
    }
}
