package dev.fastsearch.android;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/** Private staging only. Copies plain PCM sample frames, not cues, tags or other metadata. */
final class PcmWavStage {
    private static final long U32 = 0xffff_ffffL;
    private static final int RIFF = 0x52494646, WAVE = 0x57415645;
    private static final int FMT = 0x666d7420, DATA = 0x64617461;
    private static final int BUFFER = 64 * 1024;

    private PcmWavStage() {}

    static final class Slice {
        final File file;
        final long start, end;
        Slice(File file, long start, long end) {
            this.file = file;
            this.start = start;
            this.end = end;
        }
    }

    static final class Layout {
        final long rate, offset, bytes;
        final int channels, bits, frameBytes;
        Layout(long rate, int channels, int bits, long offset, long bytes) {
            this.rate = rate;
            this.channels = channels;
            this.bits = bits;
            this.offset = offset;
            this.bytes = bytes;
            frameBytes = channels * bits / 8;
        }
        long frames() { return bytes / frameBytes; }
        boolean compatible(Layout other) {
            return rate == other.rate && channels == other.channels && bits == other.bits;
        }
    }

    private static final class Part {
        final Slice slice;
        final Layout layout;
        final long length, modified;
        Part(Slice slice) throws IOException {
            this.slice = slice;
            if (!slice.file.isFile()) throw new IOException("Choose a regular WAV file.");
            length = slice.file.length();
            modified = slice.file.lastModified();
            layout = inspect(slice.file);
            if (slice.start < 0 || slice.end <= slice.start || slice.end > layout.frames())
                throw new IOException("Choose a nonempty whole-frame range within the file.");
            checkUnchanged();
        }
        long bytes() { return (slice.end - slice.start) * layout.frameBytes; }
        void checkUnchanged() throws IOException {
            if (slice.file.length() != length || slice.file.lastModified() != modified)
                throw new IOException("An input changed during the operation.");
        }
    }

    static Layout inspect(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            return inspect(input);
        }
    }

    private static Layout inspect(RandomAccessFile input) throws IOException {
        long limit = input.length();
        if (limit < 44 || input.readInt() != RIFF || read32(input) != limit - 8
                || input.readInt() != WAVE) throw invalid();
        long cursor = 12, rate = 0, offset = -1, bytes = 0;
        int channels = 0, bits = 0, chunks = 0;
        while (cursor < limit) {
            checkCanceled();
            if (limit - cursor < 8 || ++chunks > 16384) throw invalid();
            input.seek(cursor);
            int type = input.readInt();
            long size = read32(input);
            long from = cursor + 8, next = from + size + (size & 1);
            if (next > limit) throw invalid();
            if (type == FMT) {
                if (rate != 0 || (size != 16 && size != 18) || read16(input) != 1)
                    throw new IOException("Only plain PCM WAV is supported without conversion.");
                channels = read16(input);
                rate = read32(input);
                long byteRate = read32(input);
                int align = read16(input);
                bits = read16(input);
                if (channels < 1 || channels > 2 || (bits != 8 && bits != 16)
                        || rate == 0 || align != channels * bits / 8 || byteRate != rate * align
                        || (size == 18 && read16(input) != 0)) throw invalid();
            } else if (type == DATA) {
                if (offset >= 0) throw invalid();
                offset = from;
                bytes = size;
            } else if (type == 0x4c495354 && size >= 4 && input.readInt() == 0x7761766c) {
                throw new IOException("Segmented WAV audio is not supported.");
            }
            cursor = next;
        }
        if (rate == 0 || offset < 0 || bytes == 0 || bytes % (channels * bits / 8) != 0)
            throw invalid();
        return new Layout(rate, channels, bits, offset, bytes);
    }

    /** Input paths and stage directory are supplied by the caller after storage authorization. */
    static File stage(List<Slice> slices, File privateDirectory) throws IOException {
        if (slices == null || slices.isEmpty() || slices.size() > 64)
            throw new IOException("Choose between 1 and 64 WAV ranges.");
        long bytes = 0;
        List<Part> parts = new ArrayList<>(slices.size());
        Layout format = null;
        for (Slice slice : slices) {
            checkCanceled();
            Part part = new Part(slice);
            if (format == null) format = part.layout;
            else if (!format.compatible(part.layout))
                throw new IOException("WAV files must have the same sample rate, channels and bit depth.");
            parts.add(part);
            bytes += part.bytes();
            if (36 + bytes + (bytes & 1) > U32)
                throw new IOException("The output exceeds the RIFF WAV size limit.");
        }
        File stage = File.createTempFile("pcm-", ".wav", privateDirectory);
        try {
            MessageDigest sourceDigest = digest();
            byte[] buffer = new byte[BUFFER];
            try (RandomAccessFile output = new RandomAccessFile(stage, "rw")) {
                header(output, format, bytes);
                for (Part part : parts) {
                    part.checkUnchanged();
                    try (RandomAccessFile input = new RandomAccessFile(part.slice.file, "r")) {
                        Layout opened = inspect(input);
                        if (!opened.compatible(part.layout) || opened.offset != part.layout.offset
                                || opened.bytes != part.layout.bytes) throw invalid();
                        input.seek(opened.offset + part.slice.start * opened.frameBytes);
                        transfer(input, output, part.bytes(), buffer, sourceDigest);
                    }
                    part.checkUnchanged();
                }
                if ((bytes & 1) != 0) output.write(0);
                output.getFD().sync();
            }
            try (RandomAccessFile reopened = new RandomAccessFile(stage, "r")) {
                Layout copy = inspect(reopened);
                if (copy.bytes != bytes || !copy.compatible(format)) throw invalid();
                reopened.seek(copy.offset);
                MessageDigest result = digest();
                transfer(reopened, null, bytes, buffer, result);
                if (!MessageDigest.isEqual(sourceDigest.digest(), result.digest()))
                    throw new IOException("The staged WAV did not match the input samples.");
            }
            for (Part part : parts) part.checkUnchanged();
            checkCanceled();
            return stage;
        } catch (IOException | RuntimeException failure) {
            try { Files.deleteIfExists(stage.toPath()); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Mix two owned, immutable PCM snapshots from time zero. A missing tail is silence. */
    static File mix(File first,File second,int firstPercent,File privateDirectory)throws IOException{
        if(firstPercent<0||firstPercent>100)throw new IOException("Choose a balance between 0 and 100 percent.");
        Part a=new Part(new Slice(first,0,inspect(first).frames()));
        Part b=new Part(new Slice(second,0,inspect(second).frames()));
        if(!a.layout.compatible(b.layout))
            throw new IOException("Choose two WAVs with the same sample rate, channels and bit depth.");
        Layout format=a.layout;
        long total=Math.max(a.bytes(),b.bytes());
        if(36+total+(total&1)>U32)throw new IOException("The mix exceeds the RIFF WAV size limit.");
        File stage=File.createTempFile("pcm-mix-",".wav",privateDirectory);
        try{
            int size=BUFFER-BUFFER%format.frameBytes;
            byte[] left=new byte[size],right=new byte[size],mixed=new byte[size];
            MessageDigest expected=digest();
            try(RandomAccessFile one=new RandomAccessFile(first,"r");
                RandomAccessFile two=new RandomAccessFile(second,"r");
                RandomAccessFile output=new RandomAccessFile(stage,"rw")){
                requireOpenPart(one,a);requireOpenPart(two,b);
                header(output,format,total);
                for(long at=0;at<total;){
                    checkCanceled();
                    int count=(int)Math.min(size,total-at);
                    int lc=(int)Math.max(0,Math.min(count,a.bytes()-at));
                    int rc=(int)Math.max(0,Math.min(count,b.bytes()-at));
                    one.readFully(left,0,lc);two.readFully(right,0,rc);
                    int step=format.bits/8;
                    for(int i=0;i<count;i+=step){
                        int x=i<lc?sample(left,i,step):0,y=i<rc?sample(right,i,step):0;
                        int sum=x*firstPercent+y*(100-firstPercent);
                        int value=(sum+(sum<0?-50:50))/100;
                        if(step==1)mixed[i]=(byte)(value+128);
                        else{mixed[i]=(byte)value;mixed[i+1]=(byte)(value>>8);}
                    }
                    expected.update(mixed,0,count);output.write(mixed,0,count);at+=count;
                }
                if((total&1)!=0)output.write(0);
                output.getFD().sync();
            }
            try(RandomAccessFile output=new RandomAccessFile(stage,"r")){
                Layout checked=inspect(output);
                if(checked.bytes!=total||!checked.compatible(format))throw invalid();
                output.seek(checked.offset);
                MessageDigest observed=digest();transfer(output,null,total,mixed,observed);
                if(!MessageDigest.isEqual(expected.digest(),observed.digest()))throw new IOException("Couldn’t verify the mixed copy.");
            }
            a.checkUnchanged();b.checkUnchanged();checkCanceled();
            return stage;
        }catch(IOException|RuntimeException failure){
            try{Files.deleteIfExists(stage.toPath());}catch(IOException cleanup){failure.addSuppressed(cleanup);}
            throw failure;
        }
    }
    private static void requireOpenPart(RandomAccessFile input,Part part)throws IOException{
        Layout opened=inspect(input);
        if(!opened.compatible(part.layout)||opened.offset!=part.layout.offset||opened.bytes!=part.layout.bytes)
            throw invalid();
        input.seek(opened.offset);
    }
    private static int sample(byte[] audio,int at,int width){
        if(width==1)return (audio[at]&255)-128;
        return (short)((audio[at]&255)|(audio[at+1]<<8));
    }

    private static void transfer(RandomAccessFile input, RandomAccessFile output, long bytes,
            byte[] buffer, MessageDigest digest) throws IOException {
        while (bytes > 0) {
            checkCanceled();
            int count = (int) Math.min(bytes, buffer.length);
            input.readFully(buffer, 0, count);
            if (output != null) output.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            bytes -= count;
        }
    }

    static void header(RandomAccessFile out, Layout f, long bytes) throws IOException {
        out.writeInt(RIFF); write32(out, 36 + bytes + (bytes & 1)); out.writeInt(WAVE);
        out.writeInt(FMT); write32(out, 16); write16(out, 1); write16(out, f.channels);
        write32(out, f.rate); write32(out, f.rate * f.frameBytes);
        write16(out, f.frameBytes); write16(out, f.bits);
        out.writeInt(DATA); write32(out, bytes);
    }

    private static long read32(RandomAccessFile f) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
    }
    private static int read16(RandomAccessFile f) throws IOException {
        return Short.reverseBytes(f.readShort()) & 0xffff;
    }
    private static void write32(RandomAccessFile f, long n) throws IOException {
        f.writeInt(Integer.reverseBytes((int) n));
    }
    private static void write16(RandomAccessFile f, int n) throws IOException {
        f.writeShort(Short.reverseBytes((short) n));
    }
    private static IOException invalid() { return new IOException("Invalid or unsupported PCM WAV structure."); }
    private static void checkCanceled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Canceled.");
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
