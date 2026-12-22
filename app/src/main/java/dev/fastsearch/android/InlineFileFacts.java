package dev.fastsearch.android;

import android.content.Context;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import dev.fastsearch.core.FileEntry;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Small, bounded readings for the inline preview of files that have no viewer of their own. */
final class InlineFileFacts {
    private static final int SAMPLE = 4096, MOVING_LIMIT = 24 * 1024 * 1024, LISTED = 40, COUNTED = 2000;

    /** Animated GIF, WebP and HEIF play in place. Null for still images, which keep the zoomable view. */
    static Drawable moving(Context context, FileEntry entry, boolean root) throws Exception {
        String name = entry.name.toLowerCase(Locale.ROOT);
        if (Build.VERSION.SDK_INT < 28 || !(name.endsWith(".gif") || name.endsWith(".webp"))
                || entry.size > MOVING_LIMIT) return null;
        try (ParcelFileDescriptor file = SafeFileAccess.openPreview(context, entry.path(), root);
             FileInputStream input = new FileInputStream(file.getFileDescriptor())) {
            long size = file.getStatSize();
            if (size <= 0 || size > MOVING_LIMIT) return null;
            ByteBuffer data = ByteBuffer.allocateDirect((int) size);
            FileChannel channel = input.getChannel();
            while (data.hasRemaining() && channel.read(data, data.position()) > 0) { /* fill */ }
            data.flip();
            Drawable image = ImageDecoder.decodeDrawable(ImageDecoder.createSource(data), (decoder, info, source) -> {
                int longest = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                if (longest > 1280) decoder.setTargetSampleSize((longest + 1279) / 1280);
            });
            return image instanceof AnimatedImageDrawable ? image : null;
        }
    }

    static String describe(Context context, FileEntry entry, boolean root) throws Exception {
        byte[] head = new byte[SAMPLE];
        int count = 0;
        try (ParcelFileDescriptor file = SafeFileAccess.openPreview(context, entry.path(), root);
             FileInputStream input = new FileInputStream(file.getFileDescriptor())) {
            for (int n; count < head.length && (n = input.read(head, count, head.length - count)) > 0; ) count += n;
        }
        String type = entry.name.contains(".") ? entry.name.substring(entry.name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "";
        String title = type.isEmpty() ? "" : context.getString(R.string.inline_facts_type, type) + "\n";
        if (count == 0) return title + context.getString(R.string.quick_preview_card_this_file_is_empty);
        if (count > 4 && head[0] == 'P' && head[1] == 'K') return title + listing(context, entry, root);
        String text = text(head, count);
        if (text != null) return title + "\n" + text;
        if (count > 2 && (head[0] & 255) == 0x1f && (head[1] & 255) == 0x8b) {
            byte[] inside = new byte[SAMPLE];
            int length = 0;
            try (ParcelFileDescriptor file = SafeFileAccess.openPreview(context, entry.path(), root);
                 GZIPInputStream input = new GZIPInputStream(new FileInputStream(file.getFileDescriptor()))) {
                for (int n; length < inside.length && (n = input.read(inside, length, inside.length - length)) > 0; ) length += n;
            }
            text = text(inside, length);
            if (text != null) return title + "\n" + (text.length() > 1200 ? text.substring(0, 1200) + "…" : text);
        }
        StringBuilder bytes = new StringBuilder();
        for (int i = 0; i < Math.min(count, 16); i++) bytes.append(String.format(Locale.ROOT, "%02X ", head[i] & 255));
        return title + context.getString(R.string.inline_facts_signature, bytes.toString().trim());
    }

    private static String listing(Context context, FileEntry entry, boolean root) throws Exception {
        StringBuilder names = new StringBuilder();
        int items = 0;
        try (ParcelFileDescriptor file = SafeFileAccess.openPreview(context, entry.path(), root);
             ZipInputStream zip = new ZipInputStream(new java.io.BufferedInputStream(new FileInputStream(file.getFileDescriptor()), 65536))) {
            long deadline = android.os.SystemClock.elapsedRealtime() + 1500;
            for (ZipEntry item; items < COUNTED && (item = zip.getNextEntry()) != null; ) {
                if (Thread.currentThread().isInterrupted() || android.os.SystemClock.elapsedRealtime() > deadline) break;
                if (items++ < LISTED) names.append('\n').append(ZipDirectory.safeLabel(item.getName()));
            }
        } catch (java.io.IOException | IllegalArgumentException damaged) {
            if (items == 0) throw damaged;
        }
        java.text.NumberFormat number = java.text.NumberFormat.getIntegerInstance();
        if (items > LISTED) names.append('\n').append(context.getString(R.string.inline_facts_more, number.format(items - LISTED)));
        return context.getString(R.string.inline_facts_archive, number.format(items)) + "\n" + names;
    }

    private static String text(byte[] data, int count) {
        int odd = 0;
        for (int i = 0; i < count; i++) {
            int value = data[i] & 255;
            if (value == 0) return null;
            if (value < 9 || value > 13 && value < 32) odd++;
        }
        if (count == 0 || odd * 50 > count) return null;
        String value = new String(data, 0, count, StandardCharsets.UTF_8);
        int broken = 0;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) == '\uFFFD') broken++;
        return broken * 20 > value.length() ? null : value;
    }

    private InlineFileFacts() { }
}
