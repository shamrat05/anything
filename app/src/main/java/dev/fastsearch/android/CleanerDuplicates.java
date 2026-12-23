package dev.fastsearch.android;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import dev.fastsearch.core.DuplicateFinder;
import dev.fastsearch.core.FileEntry;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Normal-permission shared storage only. Never reopens through root or a provider fallback. */
final class CleanerDuplicates {
    private static final DuplicateFinder.DigestCache HASHES=new DuplicateFinder.DigestCache();
    private static final class LocalAccess implements DuplicateFinder.Access {
        @Override public DuplicateFinder.DigestCache digestCache(){
            return android.os.Build.VERSION.SDK_INT>=27?HASHES:null;
        }
        // Resolve the process user's primary location once, not during the index-row loop.
        final String primary=Environment.getExternalStorageDirectory().getAbsolutePath();
        final String backing=primary.startsWith("/storage/emulated/")
                ? "/data/media/"+new File(primary).getName() : null;
        private boolean within(String path,String root){return path.equals(root)||path.startsWith(root+"/");}
        @Override public boolean eligible(FileEntry entry){
            String path=entry.parent;
            // Android keeps its own bookkeeping there; the same small file in each folder is not a wasted copy.
            if(path.endsWith("/.thumbnails"))return false;
            if(within(path,primary))return publicFolder(path,primary.length());
            if(backing!=null&&within(path,backing))return publicFolder(path,backing.length());
            if(!path.startsWith("/storage/"))return false;
            int ending=path.indexOf('/',9);
            if(ending<0)ending=path.length();
            int length=ending-9;
            // Direct mounted FAT/exFAT or adopted volume; never another Android user's tree.
            if(length!=9&&length!=36)return false;
            for(int i=0;i<length;i++){
                char ch=path.charAt(9+i);
                boolean dash=length==9?i==4:i==8||i==13||i==18||i==23;
                if(dash?ch!='-':!(ch>='0'&&ch<='9'||ch>='A'&&ch<='F'||ch>='a'&&ch<='f'))return false;
            }
            return publicFolder(path,ending);
        }
        private boolean publicFolder(String path,int mountEnd){
            if(path.length()==mountEnd)return true;
            int relative=mountEnd+1;
            if(!segment(path,relative,"android"))return true;
            if(!segment(path,relative+8,"media"))return false;
            int firstPackage=relative+14;
            return firstPackage>=path.length()
                    ||!(segment(path,firstPackage,"android")
                        ||segment(path,firstPackage,"com.google.android.providers.media.module")
                        ||path.regionMatches(true,firstPackage,"com.android.",0,12));
        }
        private boolean segment(String path,int start,String token){
            int end=start+token.length();
            return end<=path.length()&&path.regionMatches(true,start,token,0,token.length())
                    &&(end==path.length()||path.charAt(end)=='/');
        }
        String path(FileEntry entry)throws IOException{
            if(!eligible(entry))throw new IOException("Outside shared storage.");
            String indexed=entry.path();
            // Even a root index names shared media through the app's ordinary FUSE path.
            // Never reopen a denied file via its backing path or via a root helper.
            return backing!=null&&within(indexed,backing)?primary+indexed.substring(backing.length()):indexed;
        }
        @Override public DuplicateFinder.Stamp peek(FileEntry entry)throws IOException{
            if(android.os.Build.VERSION.SDK_INT<27)return null;
            try{
                StructStat stat=Os.lstat(path(entry));
                return stat.st_ctim.tv_nsec==0?null:of(stat);
            }catch(ErrnoException gone){throw new IOException(gone);}
        }
        @Override public DuplicateFinder.ReadFile open(FileEntry entry)throws IOException{
            String path=path(entry);
            try{
                // Reject symlink ancestors and non-regular paths before opening anything.
                if(!path.equals(new File(path).getCanonicalPath())||!OsConstants.S_ISREG(Os.lstat(path).st_mode))
                    throw new IOException("Not a regular direct path.");
                // openLocal adds NOFOLLOW, NONBLOCK and checks the descriptor's direct pathname.
                return new DirectFile(path,SafeFileAccess.openLocal(path));
            }catch(IOException unavailable){throw unavailable;}
            catch(Exception unavailable){throw new IOException("File is not readable as a regular shared-storage file.",unavailable);}
        }
    }

    static DuplicateFinder.Result scan(Iterable<FileEntry> entries,BooleanSupplier cancel)throws IOException{
        return scan(entries,DuplicateFinder.Limits.DEFAULT,cancel);
    }
    static DuplicateFinder.Result scan(Iterable<FileEntry> entries,DuplicateFinder.Limits limits,
                                       BooleanSupplier cancel)throws IOException{
        return DuplicateFinder.scan(entries,new LocalAccess(),limits,cancel);
    }

    /** Contents compared in an earlier session count while a file keeps its identity and change time. */
    static DuplicateFinder.Result scan(Iterable<FileEntry> entries,BooleanSupplier cancel,File memory)throws IOException{
        if(memory!=null&&!remembered){
            remembered=true;
            try(java.io.DataInputStream saved=new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(memory)))){
                HASHES.load(saved);
            }catch(IOException|RuntimeException none){/* Compared again below. */}
        }
        try{return scan(entries,DuplicateFinder.Limits.DEFAULT,cancel);}
        finally{if(memory!=null)remember(memory);}
    }
    private static volatile boolean remembered;
    private static synchronized void remember(File memory){
        File next=new File(memory.getPath()+".new");
        try(java.io.DataOutputStream out=new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(next)))){
            HASHES.save(out);
        }catch(IOException full){next.delete();return;}
        if(!next.renameTo(memory))next.delete();
    }

    static boolean revalidate(DuplicateFinder.Group group,DuplicateFinder.Member target,
                              DuplicateFinder.Member keeper,BooleanSupplier cancel)throws IOException{
        return DuplicateFinder.revalidate(group,target,keeper,new LocalAccess(),cancel);
    }

    /** Background-only. No request for write access, no mutation, never a safe-to-trash token. */
    static DuplicateCleanupPreflight.Report preflight(java.util.List<DuplicateReview.Choice> snapshot,
                                                     BooleanSupplier cancel)throws IOException{
        LocalAccess access=new LocalAccess();
        return DuplicateCleanupPreflight.check(snapshot,(choice,stop)->
                DuplicateFinder.revalidate(choice.proof,choice.target,choice.keeper,access,stop),cancel);
    }

    static String ordinaryPath(FileEntry entry)throws IOException{return new LocalAccess().path(entry);}

    static boolean stillMatches(DuplicateFinder.Member member)throws IOException{
        try(DuplicateFinder.ReadFile file=new LocalAccess().open(member.entry)){
            return file.stillSame(member.evidence);
        }
    }

    static DuplicateFinder.Stamp descriptorStamp(ParcelFileDescriptor descriptor)throws IOException{
        try{return of(Os.fstat(descriptor.getFileDescriptor()));}
        catch(ErrnoException error){throw new IOException("Media descriptor identity is unavailable.",error);}
    }

    /**
     * Keep a verified ordinary shared-storage FD open while MediaStore resolves its typed URI.
     * Accept only the exact scan object from both handles, not a matching name or file content.
     */
    static boolean matchesProviderDescriptor(ContentResolver resolver,Uri uri,DuplicateFinder.Member member,
                                             Consumer<String> trace)throws IOException{
        try(DuplicateFinder.ReadFile direct=new LocalAccess().open(member.entry)){
            if(!direct.stillSame(member.evidence))return mismatch(trace,"direct_before_open");
            try(ParcelFileDescriptor provider=resolver.openFileDescriptor(uri,"r")){
                if(provider==null)return mismatch(trace,"provider_missing");
                DuplicateFinder.Stamp current=descriptorStamp(provider);
                if(!member.evidence.same(current)){
                    if(trace!=null){
                        DuplicateFinder.Stamp before=member.evidence;
                        trace.accept("provider_first_stamp_object_"+before.objectKey.equals(current.objectKey)
                                +"_size_"+(before.size==current.size)+"_links_"+(before.linkCount==current.linkCount)
                                +"_revision_"+before.revision.equals(current.revision));
                    }
                    return false;
                }
                if(!direct.stillSame(member.evidence))return mismatch(trace,"direct_after_open");
                if(!member.evidence.same(descriptorStamp(provider)))return mismatch(trace,"provider_final_stamp");
                return true;
            }
        }
    }

    private static boolean mismatch(Consumer<String> trace,String reason){
        if(trace!=null)trace.accept(reason);
        return false;
    }

    /**
     * Recheck the exact same-parent Trash name before accessing the ordinary no-root path.
     * Caller must have proved the supplied URI and values belong to the bound MediaStore row.
     */
    static boolean matchesMovedProviderDescriptor(ContentResolver resolver,Uri uri,DuplicateFinder.Member member,
                                                   String volumeRoot,String oldPath,String movedPath,
                                                   String movedName,long expires,String reviewedSha256,
                                                   long receiptBudget){
        DuplicateFinder.Stamp original=member.evidence;
        try{
            if(!CleanerMediaRules.generatedTrashPath(volumeRoot,oldPath,member.entry.name,movedPath,movedName,expires)
                    ||!oldPath.equals(ordinaryPath(member.entry))||!ordinaryAbsent(oldPath)
                    ||!oldPath.equals(new File(oldPath).getCanonicalPath())
                    ||!movedPath.equals(new File(movedPath).getCanonicalPath()))return false;
            // Refuse symlinks, recycled names and unrelated inodes before opening the moved path.
            DuplicateFinder.Stamp named=of(Os.lstat(movedPath));
            if(!sameMovedObject(original,named))return false;
            try(DirectFile direct=new DirectFile(movedPath,SafeFileAccess.openLocal(movedPath))){
                DuplicateFinder.Stamp pinned=direct.stamp();
                if(!named.same(pinned)||!direct.stillSame(pinned))return false;
                // The active ordinary descriptor makes MediaProvider select the same shared FUSE
                // view where supported. Any device/inode or revision mismatch remains unverified.
                try(ParcelFileDescriptor provider=resolver.openFileDescriptor(uri,"r")){
                    if(provider==null||!pinned.same(descriptorStamp(provider)))return false;
                    // Rename may change revision. Verify bytes from the same pinned descriptor
                    // before reporting the reviewed duplicate, not just an equal-size inode.
                    return CleanerTrashReceiptProof.matches(direct,pinned,reviewedSha256,receiptBudget)
                            &&direct.stillSame(pinned)&&pinned.same(descriptorStamp(provider))
                            &&ordinaryAbsent(oldPath);
                }
            }
        }catch(Exception unavailable){return false;}
    }

    private static boolean ordinaryAbsent(String path){
        try{Os.lstat(path);return false;}
        catch(ErrnoException error){return error.errno==OsConstants.ENOENT;}
    }

    private static boolean sameMovedObject(DuplicateFinder.Stamp original,DuplicateFinder.Stamp current){
        // Rename can legitimately change ctime but never the original device, inode, file
        // size, or link count. Full current revision must match between the two pinned handles.
        return original.objectKey.equals(current.objectKey)&&original.size==current.size
                &&original.linkCount==1&&current.linkCount==1;
    }

    private static final class DirectFile implements DuplicateFinder.ReadFile{
        final String path;
        final ParcelFileDescriptor descriptor;
        final ParcelFileDescriptor.AutoCloseInputStream input;
        private boolean precise;
        @Override public boolean cacheableRevision(){return precise;}
        DirectFile(String path,ParcelFileDescriptor descriptor){
            this.path=path;this.descriptor=descriptor;
            input=new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        }
        @Override public DuplicateFinder.Stamp stamp()throws IOException{
            try{
                StructStat stat=Os.fstat(descriptor.getFileDescriptor());
                // Some shared volumes expose only whole seconds, even on modern Android.
                precise=android.os.Build.VERSION.SDK_INT>=27&&stat.st_ctim.tv_nsec!=0;
                return of(stat);
            }
            catch(ErrnoException unavailable){throw new IOException("File descriptor metadata is unavailable.",unavailable);}
        }
        @Override public InputStream stream(){return input;}
        @Override public boolean stillSame(DuplicateFinder.Stamp before)throws IOException{
            if(!before.same(stamp())||!path.equals(new File(path).getCanonicalPath()))return false;
            try{
                return before.same(of(Os.lstat(path)))
                        &&path.equals(Os.readlink("/proc/self/fd/"+descriptor.getFd()));
            }catch(ErrnoException unavailable){return false;}
        }
        @Override public void close()throws IOException{input.close();}
    }

    private static DuplicateFinder.Stamp of(StructStat stat)throws IOException{
        if(!OsConstants.S_ISREG(stat.st_mode)||stat.st_size<0)throw new IOException("Not a regular file.");
        return new DuplicateFinder.Stamp(stat.st_dev+":"+stat.st_ino,RootFileProvider.identity(stat),stat.st_size,stat.st_nlink);
    }
    private CleanerDuplicates(){}
}
