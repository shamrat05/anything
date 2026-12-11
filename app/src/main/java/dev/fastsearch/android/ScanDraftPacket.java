package dev.fastsearch.android;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.*;

/** Bounded private draft snapshots. A visible packet exists only after a complete verified commit. */
// Draft save/reopen retain a real free-space reserve, not reclaimable cache estimates.
@SuppressWarnings("UsableSpace")
final class ScanDraftPacket {
    static final int MAX_DRAFTS=6, MAX_PAGES=32, MAX_MARK=2<<20;
    static final long MAX_IMAGE=20L<<20, MAX_SOURCE=160L<<20, MAX_LIBRARY=384L<<20;
    private static final long MAX_PACKET=MAX_SOURCE+(long)MAX_PAGES*MAX_MARK+(1L<<20);
    private static final long RESERVE=24L<<20;
    private static final int MAGIC=0x41534431, MAX_META=16<<10;
    private static final String META="draft.bin", SUFFIX=".scan", WRITING_SUFFIX=".partial";
    private static final Object LOCK=new Object();

    interface Cancel {void check()throws IOException;}
    static final class Entry {
        final int turns;
        final ScanPageTuning.Recipe tuning;
        final float[] mark;  // normalized x, y, size, opacity
        final File photo, markFile;
        Entry(File photo,int turns,ScanPageTuning.Recipe tuning,File markFile,float[] mark){
            this.photo=photo;this.turns=turns;this.tuning=tuning;this.markFile=markFile;
            this.mark=mark==null?null:mark.clone();
        }
    }
    static final class Summary {
        final String id,name;
        final int pages;
        final long timestamp;
        final boolean damaged;
        Summary(String id,String name,int pages,long timestamp,boolean damaged){
            this.id=id;this.name=name;this.pages=pages;this.timestamp=timestamp;this.damaged=damaged;
        }
    }
    static final class Restored {
        final File directory;
        final List<Entry> entries;
        Restored(File directory,List<Entry> entries){this.directory=directory;this.entries=entries;}
    }
    private static final class Fingerprint {
        final long length;
        final byte[] digest;
        Fingerprint(long length,byte[] digest){this.length=length;this.digest=digest;}
        boolean same(Fingerprint other){
            return length==other.length&&MessageDigest.isEqual(digest,other.digest);
        }
    }
    private static final class Record {
        final Entry options;
        final Fingerprint photo,mark;
        Record(Entry options,Fingerprint photo,Fingerprint mark){
            this.options=options;this.photo=photo;this.mark=mark;
        }
    }
    private static final class Manifest {
        final Summary summary;
        final List<Record> records;
        Manifest(Summary summary,List<Record> records){this.summary=summary;this.records=records;}
    }
    private ScanDraftPacket(){}

    static Summary save(File library,String name,List<Entry> entries,Cancel cancel)throws IOException{
        validateName(name);
        if(entries.isEmpty()||entries.size()>MAX_PAGES)throw new IOException("Choose 1–32 scan pages to keep.");
        synchronized(LOCK){
            Path root=ensureRoot(library);
            cleanInterrupted(root);
            long source=0,marks=0;
            for(Entry entry:entries){
                checkEntry(entry,false);
                source+=localSize(entry.photo,MAX_IMAGE);
                if(entry.markFile!=null)marks+=localSize(entry.markFile,MAX_MARK);
            }
            if(source>MAX_SOURCE)throw new IOException("The draft exceeds the 160 MiB source limit.");
            long projected=source+marks+(1L<<20);
            long occupied=0;
            int drafts=0;
            try(DirectoryStream<Path> files=Files.newDirectoryStream(root,"*"+SUFFIX)){
                for(Path file:files)if(validPathFile(file)){
                    occupied+=Files.size(file);drafts++;
                }
            }
            if(drafts>=MAX_DRAFTS||occupied+projected>MAX_LIBRARY)
                throw new IOException("Saved drafts are full. Delete a draft before keeping another copy.");
            if(root.toFile().getUsableSpace()-RESERVE<projected)
                throw new IOException("Not enough free space to keep this draft. The current scan is unchanged.");
            cancel.check();
            String id=UUID.randomUUID().toString();
            long timestamp=System.currentTimeMillis();
            Summary summary=new Summary(id,name,entries.size(),timestamp,false);
            Path temporary=Files.createTempFile(root,"draft-",WRITING_SUFFIX);
            boolean published=false;
            try{
                List<Record> records=new ArrayList<>();
                try(FileOutputStream file=new FileOutputStream(temporary.toFile());
                    ZipOutputStream output=new ZipOutputStream(new BufferedOutputStream(file,64*1024))){
                    // Draft photos and transparent marks are already compressed; keep byte identity.
                    output.setLevel(Deflater.NO_COMPRESSION);
                    for(int index=0;index<entries.size();index++){
                        cancel.check();
                        Entry entry=entries.get(index);
                        Fingerprint photo=writeFile(output,photoName(index),entry.photo,MAX_IMAGE,cancel);
                        Fingerprint mark=entry.markFile==null?null:
                                writeFile(output,markName(index),entry.markFile,MAX_MARK,cancel);
                        records.add(new Record(entry,photo,mark));
                    }
                    writeMeta(output,summary,records);
                    output.finish();output.flush();file.getFD().sync();
                }
                try(ZipFile zip=new ZipFile(temporary.toFile())){
                    Manifest checked=manifest(zip,id);
                    if(!name.equals(checked.summary.name)||records.size()!=checked.records.size())
                        throw new IOException("The saved draft could not be verified.");
                    transfer(zip,checked,null,cancel);
                }
                cancel.check();
                try{Files.move(temporary,root.resolve(id+SUFFIX),StandardCopyOption.ATOMIC_MOVE);}
                catch(AtomicMoveNotSupportedException failure){
                    throw new IOException("Could not safely commit this private draft. The current scan is unchanged.",failure);
                }
                published=true;
                return summary;
            }finally{if(!published)Files.deleteIfExists(temporary);}
        }
    }

    static List<Summary> list(File library,Cancel cancel)throws IOException{
        synchronized(LOCK){
            Path root=ensureRoot(library);
            cleanInterrupted(root);
            List<Summary> found=new ArrayList<>();
            try(DirectoryStream<Path> files=Files.newDirectoryStream(root,"*"+SUFFIX)){
                for(Path file:files){
                    cancel.check();
                    if(!validPathFile(file))continue;
                    String filename=file.getFileName().toString();
                    String id=filename.substring(0,filename.length()-SUFFIX.length());
                    try(ZipFile zip=open(file)){
                        found.add(manifest(zip,id).summary);
                    }catch(IOException damaged){
                        found.add(new Summary(id,"Unreadable saved draft",0,Files.getLastModifiedTime(file).toMillis(),true));
                    }
                }
            }
            found.sort(Comparator.comparingLong((Summary row)->row.timestamp).reversed().thenComparing(row->row.id));
            return found;
        }
    }

    static Restored restore(File library,String id,File cache,Cancel cancel)throws IOException{
        synchronized(LOCK){
            Path path=resolve(library,id);
            File workspace=null;
            boolean ready=false;
            try(ZipFile zip=open(path)){
                Manifest manifest=manifest(zip,id);
                long bytes=0;
                for(Record record:manifest.records)bytes+=record.photo.length+(record.mark==null?0:record.mark.length);
                if(cache.getUsableSpace()-RESERVE<bytes)
                    throw new IOException("Not enough free space to reopen this draft. It's still saved.");
                workspace=Files.createTempDirectory(cache.toPath(),"document-scan-").toFile();
                List<Entry> entries=transfer(zip,manifest,workspace,cancel);
                cancel.check();
                ready=true;return new Restored(workspace,entries);
            }finally{if(!ready&&workspace!=null)dropWorkspace(workspace);}
        }
    }

    static void delete(File library,String id)throws IOException{
        synchronized(LOCK){Files.delete(resolve(library,id));}
    }

    /** Scanner-created flat directories only; no recursive deletion or external paths. */
    static void dropWorkspace(File workspace){
        File[] files=workspace.listFiles();
        if(files!=null)for(File file:files)file.delete();
        workspace.delete();
    }

    private static Path ensureRoot(File root)throws IOException{
        Path path=root.toPath();
        Files.createDirectories(path);
        if(!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("The saved draft library is unavailable.");
        return path;
    }
    private static Path resolve(File library,String id)throws IOException{
        if(!validId(id))throw new IOException("The saved draft could not be identified.");
        Path chosen=ensureRoot(library).resolve(id+SUFFIX);
        if(!Files.isRegularFile(chosen,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("This saved draft is no longer available.");
        return chosen;
    }
    private static boolean validPathFile(Path path){
        String filename=path.getFileName().toString();
        return filename.endsWith(SUFFIX)&&validId(filename.substring(0,filename.length()-SUFFIX.length()))
                &&Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS);
    }
    private static boolean validId(String id){
        try{return id!=null&&id.equals(UUID.fromString(id).toString());}
        catch(IllegalArgumentException invalid){return false;}
    }
    private static void cleanInterrupted(Path root)throws IOException{
        // The process-wide lock ensures that no in-process write is active.
        try(DirectoryStream<Path> files=Files.newDirectoryStream(root,"draft-*"+WRITING_SUFFIX)){
            for(Path file:files)if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(file);
        }
    }
    private static ZipFile open(Path path)throws IOException{
        long bytes=Files.size(path);
        if(bytes<1||bytes>MAX_PACKET)throw new IOException("The saved draft is outside its size limit.");
        return new ZipFile(path.toFile());
    }
    private static Fingerprint writeFile(ZipOutputStream output,String name,File file,long cap,Cancel cancel)throws IOException{
        long expected=localSize(file,cap);
        output.putNextEntry(new ZipEntry(name));
        try(InputStream input=Files.newInputStream(file.toPath())){
            Fingerprint result=copy(input,output,expected,cancel);
            output.closeEntry();
            return result;
        }
    }
    private static long localSize(File file,long cap)throws IOException{
        if(file==null||!Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("A draft image is no longer available.");
        long n=Files.size(file.toPath());
        if(n<1||n>cap)throw new IOException("A draft image exceeds its size limit.");
        return n;
    }
    private static Fingerprint copy(InputStream input,OutputStream output,long expected,Cancel cancel)throws IOException{
        MessageDigest digest;
        try{digest=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException unavailable){throw new IOException("Can't verify the saved draft.",unavailable);}
        byte[] buffer=new byte[64*1024];
        long n=0;int read;
        while((read=input.read(buffer))!=-1){
            cancel.check();
            n+=read;
            if(read==0||n>expected)throw new IOException("A saved draft image changed size.");
            digest.update(buffer,0,read);
            if(output!=null)output.write(buffer,0,read);
        }
        if(n!=expected)throw new IOException("A saved draft image is incomplete.");
        return new Fingerprint(n,digest.digest());
    }

    private static void validateName(String name)throws IOException{
        if(name==null||name.length()>48||name.trim().isEmpty())
            throw new IOException("Enter a draft name with up to 48 characters.");
        for(int i=0;i<name.length();i++){
            char v=name.charAt(i);
            if(Character.isISOControl(v)||v==0x2028||v==0x2029)
                throw new IOException("The draft name must be one line.");
        }
    }

    private static void checkEntry(Entry entry,boolean metadataOnly)throws IOException{
        if(entry==null||entry.tuning==null||entry.tuning.mode==null||entry.turns<0||entry.turns>3
                ||(!metadataOnly&&(entry.mark==null)!=(entry.markFile==null)))
            throw new IOException("A saved scan page has invalid settings.");
        if(entry.mark!=null){
            if(entry.mark.length!=4)throw new IOException("A saved visual mark has invalid settings.");
            for(float value:entry.mark)if(!Float.isFinite(value)||value<0||value>1)
                throw new IOException("A saved visual mark has invalid settings.");
        }
    }

    private static List<Entry> transfer(ZipFile zip,Manifest saved,File target,Cancel cancel)throws IOException{
        List<Entry> result=new ArrayList<>();
        for(int index=0;index<saved.records.size();index++){
            cancel.check();
            Record row=saved.records.get(index);
            File photo=readBlob(zip,photoName(index),row.photo,target,cancel);
            File mark=row.mark==null?null:readBlob(zip,markName(index),row.mark,target,cancel);
            if(target!=null)result.add(new Entry(photo,row.options.turns,row.options.tuning,mark,row.options.mark));
        }
        return result;
    }
    private static File readBlob(ZipFile zip,String name,Fingerprint expected,File target,Cancel cancel)throws IOException{
        ZipEntry item=zip.getEntry(name);
        if(item==null||item.isDirectory()||item.getSize()!=expected.length)
            throw new IOException("A saved draft image is incomplete. No pages were restored.");
        File output=target==null?null:new File(target,name);
        try(InputStream input=zip.getInputStream(item);
            OutputStream out=output==null?null:Files.newOutputStream(output.toPath(),StandardOpenOption.CREATE_NEW)){
            if(!copy(input,out,expected.length,cancel).same(expected))
                throw new IOException("A saved draft image did not match its original. No pages were restored.");
        }
        return output;
    }
    private static String photoName(int n){return "page-"+(n+1)+".img";}
    private static String markName(int n){return "mark-"+(n+1)+".png";}
    private static void writeMeta(ZipOutputStream zip,Summary summary,List<Record> records)throws IOException{
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(buffer)){
            out.writeInt(MAGIC);out.writeUTF(summary.name);out.writeLong(summary.timestamp);out.writeByte(records.size());
            for(Record record:records){
                Entry settings=record.options;
                ScanPageTuning.Recipe t=settings.tuning;
                out.writeByte(settings.turns);out.writeByte(t.mode.ordinal());
                out.writeByte(t.contrast);out.writeByte(t.threshold);
                out.writeShort(t.left);out.writeShort(t.top);out.writeShort(t.right);out.writeShort(t.bottom);
                out.writeBoolean(t.corners!=null);
                if(t.corners!=null)for(int i=0;i<4;i++){
                    out.writeShort(t.corners.x(i));out.writeShort(t.corners.y(i));
                }
                writeFingerprint(out,record.photo);
                out.writeBoolean(record.mark!=null);
                if(record.mark!=null){
                    for(float v:settings.mark)out.writeFloat(v);
                    writeFingerprint(out,record.mark);
                }
            }
        }
        if(buffer.size()>MAX_META)throw new IOException("Saved scan settings are too large.");
        zip.putNextEntry(new ZipEntry(META));buffer.writeTo(zip);zip.closeEntry();
    }
    private static void writeFingerprint(DataOutputStream out,Fingerprint value)throws IOException{
        out.writeLong(value.length);out.write(value.digest);
    }
    private static Fingerprint readFingerprint(DataInputStream in,long cap)throws IOException{
        long length=in.readLong();
        if(length<1||length>cap)throw new IOException("A saved draft image has an invalid size.");
        byte[] digest=new byte[32];in.readFully(digest);return new Fingerprint(length,digest);
    }
    private static Manifest manifest(ZipFile zip,String id)throws IOException{
        ZipEntry meta=zip.getEntry(META);
        if(meta==null||meta.isDirectory()||meta.getSize()<1||meta.getSize()>MAX_META
                ||zip.size()<2||zip.size()>MAX_PAGES*2+1)
            throw new IOException("The saved scan format could not be read.");
        byte[] raw=new byte[(int)meta.getSize()];
        try(DataInputStream metadata=new DataInputStream(zip.getInputStream(meta))){
            metadata.readFully(raw);
            if(metadata.read()!=-1)throw new IOException("The saved scan settings exceed their bounds.");
        }
        long source=0;
        Set<String> expected=new HashSet<>();
        expected.add(META);
        try(DataInputStream a=new DataInputStream(new ByteArrayInputStream(raw))){
            if(a.readInt()!=MAGIC)throw new IOException("This saved scan format is not supported.");
            String name=a.readUTF();validateName(name);
            long timestamp=a.readLong();int count=a.readUnsignedByte();
            if(timestamp<=0||count<1||count>MAX_PAGES)throw new IOException("The saved scan settings are invalid.");
            List<Record> records=new ArrayList<>();
            for(int i=0;i<count;i++){
                int turns=a.readUnsignedByte(),mode=a.readUnsignedByte();
                int contrast=a.readUnsignedByte(),threshold=a.readUnsignedByte();
                int l=a.readUnsignedShort(),t=a.readUnsignedShort(),r=a.readUnsignedShort(),b=a.readUnsignedShort();
                if(mode>=ScanPageTuning.Mode.values().length||contrast>60||threshold<1||threshold>254
                        ||l+r>750||t+b>750)throw new IOException("A saved scan adjustment is invalid.");
                ScanPerspective.Quad corners=null;
                if(a.readBoolean()){
                    int[] coordinates=new int[8];
                    for(int pos=0;pos<8;pos++)coordinates[pos]=a.readUnsignedShort();
                    corners=ScanPerspective.Quad.of(coordinates);
                    if(corners==null||corners.fullFrame()||l+t+r+b!=0)
                        throw new IOException("A saved scan crop is invalid.");
                }
                ScanPageTuning.Recipe tuning=new ScanPageTuning.Recipe(ScanPageTuning.Mode.values()[mode],
                        contrast,threshold,l,t,r,b,corners);
                Fingerprint photo=readFingerprint(a,MAX_IMAGE),mark=null;
                source+=photo.length;
                expected.add(photoName(i));
                float[] position=null;
                if(a.readBoolean()){
                    position=new float[4];
                    for(int j=0;j<4;j++)position[j]=a.readFloat();
                    mark=readFingerprint(a,MAX_MARK);
                    expected.add(markName(i));
                }
                Entry settings=new Entry(null,turns,tuning,null,position);
                checkEntry(settings,true);
                records.add(new Record(settings,photo,mark));
            }
            if(source>MAX_SOURCE||expected.size()!=zip.size()||a.read()!=-1)
                throw new IOException("The saved scan contains incomplete data.");
            Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements())if(!expected.remove(entries.nextElement().getName()))
                throw new IOException("The saved scan contains an unexpected item.");
            if(!expected.isEmpty())throw new IOException("The saved scan is incomplete.");
            return new Manifest(new Summary(id,name,count,timestamp,false),records);
        }
    }
}
