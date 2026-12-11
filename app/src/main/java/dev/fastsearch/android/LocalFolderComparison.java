package dev.fastsearch.android;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.BooleanSupplier;

/** Ordinary Android filesystem access only. No URI resolution, process, root or writable descriptor. */
final class LocalFolderComparison {
    static FolderComparison.Result compare(String a,String b,Iterable<String> volumes,BooleanSupplier canceled)throws IOException{
        if(!FolderComparison.allowed(a,volumes)||!FolderComparison.allowed(b,volumes))
            throw refuse(FolderComparison.Reason.SCOPE);
        if(FolderComparison.overlapping(a,b))throw refuse(FolderComparison.Reason.SAME_FOLDER);
        try(CheckedDir left=CheckedDir.absolute(a);CheckedDir right=CheckedDir.absolute(b)){
            if(left.pinned.st.st_dev==right.pinned.st.st_dev&&left.pinned.st.st_ino==right.pinned.st.st_ino)
                throw refuse(FolderComparison.Reason.SAME_FOLDER);
            FolderComparison.Result result=FolderComparison.compare(left,right,canceled);
            left.verifyPath(a);right.verifyPath(b);
            return result;
        }
    }

    private static final class CheckedDir implements FolderComparison.Dir {
        final Pinned pinned;
        CheckedDir(Pinned pinned){this.pinned=pinned;}

        static CheckedDir absolute(String path)throws IOException{
            if(!path.equals(new File(path).getCanonicalPath()))throw refuse(FolderComparison.Reason.SCOPE);
            CheckedDir dir=new CheckedDir(Pinned.open(path,FolderComparison.Type.FOLDER,null));
            try{dir.verifyPath(path);return dir;}
            catch(IOException|RuntimeException failure){dir.close();throw failure;}
        }

        private void verifyPath(String direct)throws IOException{
            try{
                if(!direct.equals(Os.readlink(pinned.proc())))throw refuse(FolderComparison.Reason.CHANGED);
                if(!pinned.token.equals(token(lstat(direct))))throw refuse(FolderComparison.Reason.CHANGED);
            }catch(ErrnoException failure){throw new IOException("Folder unavailable",failure);}
        }

        @Override public void visit(FolderComparison.Visitor visitor)throws IOException{
            try(DirectoryStream<Path> children=Files.newDirectoryStream(Paths.get(pinned.proc()))){
                for(Path child:children){
                    String name=child.getFileName().toString();
                    String path=path(name);
                    StructStat info=lstat(path);
                    FolderComparison.Type type=info.st_dev!=pinned.st.st_dev?FolderComparison.Type.EXCLUDED:type(info);
                    visitor.add(new FolderComparison.Entry(name,type,type==FolderComparison.Type.FILE?info.st_size:0,token(info)));
                }
            }catch(DirectoryIteratorException unavailable){throw unavailable.getCause();}
        }

        @Override public CheckedDir descend(FolderComparison.Entry entry)throws IOException{
            return new CheckedDir(Pinned.open(path(entry.name),FolderComparison.Type.FOLDER,entry.token));
        }
        @Override public FolderComparison.Data open(FolderComparison.Entry entry)throws IOException{
            Pinned leaf=Pinned.open(path(entry.name),FolderComparison.Type.FILE,entry.token);
            try{return new CheckedFile(leaf);}
            catch(IOException|RuntimeException failure){leaf.close();throw failure;}
        }
        @Override public void verify()throws IOException{pinned.verify();}
        @Override public void verify(FolderComparison.Entry entry)throws IOException{
            if(!entry.token.equals(token(lstat(path(entry.name)))))throw refuse(FolderComparison.Reason.CHANGED);
        }
        private String path(String name)throws IOException{
            if(!FolderComparison.safeLeaf(name))throw refuse(FolderComparison.Reason.CHANGED);
            return pinned.proc()+"/"+name;
        }
        @Override public void close()throws IOException{pinned.close();}
    }

    private static final class CheckedFile implements FolderComparison.Data {
        final Pinned leaf;
        final ParcelFileDescriptor.AutoCloseInputStream input;
        CheckedFile(Pinned leaf)throws IOException{
            this.leaf=leaf;
            input=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(leaf.fd.getFileDescriptor()));
        }
        @Override public int read(byte[] buffer,int start,int length)throws IOException{return input.read(buffer,start,length);}
        @Override public void verify()throws IOException{leaf.verify();}
        @Override public void close()throws IOException{
            try{input.close();}finally{leaf.close();}
        }
    }

    private static final class Pinned implements AutoCloseable {
        final ParcelFileDescriptor fd;
        final StructStat st;
        final String token;
        Pinned(ParcelFileDescriptor fd,StructStat st){
            this.fd=fd;this.st=st;this.token=token(st);
        }
        static Pinned open(String path,FolderComparison.Type require,String previous)throws IOException{
            StructStat seen=lstat(path);
            if(require!=type(seen)||previous!=null&&!previous.equals(token(seen)))
                throw refuse(FolderComparison.Reason.CHANGED);
            int flags=OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK;
            if(android.os.Build.VERSION.SDK_INT>=27)flags|=OsConstants.O_CLOEXEC;
            try{
                FileDescriptor raw=Os.open(path,flags,0);
                try{
                    StructStat actual=Os.fstat(raw);
                    if(require!=type(actual)||!token(seen).equals(token(actual)))throw refuse(FolderComparison.Reason.CHANGED);
                    return new Pinned(ParcelFileDescriptor.dup(raw),actual);
                }finally{Os.close(raw);}
            }catch(ErrnoException unavailable){throw new IOException("Local folder or file unavailable",unavailable);}
        }
        String proc(){return "/proc/"+Os.getpid()+"/fd/"+fd.getFd();}
        void verify()throws IOException{
            try{if(!token.equals(token(Os.fstat(fd.getFileDescriptor()))))throw refuse(FolderComparison.Reason.CHANGED);}
            catch(ErrnoException unavailable){throw new IOException("Local folder or file unavailable",unavailable);}
        }
        @Override public void close()throws IOException{fd.close();}
    }

    private static FolderComparison.Type type(StructStat st){
        return OsConstants.S_ISREG(st.st_mode)?FolderComparison.Type.FILE:
                OsConstants.S_ISDIR(st.st_mode)?FolderComparison.Type.FOLDER:FolderComparison.Type.EXCLUDED;
    }
    private static String token(StructStat st){return st.st_mode+":"+RootFileProvider.identity(st);}
    private static StructStat lstat(String path)throws IOException{
        try{return Os.lstat(path);}
        catch(ErrnoException unavailable){
            if(unavailable.errno==OsConstants.ENOENT)throw refuse(FolderComparison.Reason.CHANGED);
            throw new IOException("Local folder or file unavailable",unavailable);
        }
    }
    private static FolderComparison.Refused refuse(FolderComparison.Reason reason){return new FolderComparison.Refused(reason);}
    private LocalFolderComparison(){}
}
