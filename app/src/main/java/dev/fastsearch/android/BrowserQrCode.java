package dev.fastsearch.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;

/** Decodes one QR code locally from a selected image or a camera preview. */
final class BrowserQrCode {
    private static final int MAX_EDGE = 1600;
    private static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_SOURCE_PIXELS = 80_000_000L;

    private BrowserQrCode() {}

    static String read(ContentResolver resolver, Uri uri) throws IOException {
        if (!"content".equals(uri.getScheme())) return null;
        byte[] image;
        try (InputStream stream = resolver.openInputStream(uri)) {
            if (stream == null) return null;
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = stream.read(buffer)) > 0) {
                if (count > MAX_IMAGE_BYTES - encoded.size()) return null;
                encoded.write(buffer, 0, count);
            }
            image = encoded.toByteArray();
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (options.outWidth < 1 || options.outHeight < 1
                || (long) options.outWidth * options.outHeight > MAX_SOURCE_PIXELS) return null;
        int edge = Math.max(options.outWidth, options.outHeight);
        options.inSampleSize = 1;
        while (edge / options.inSampleSize > MAX_EDGE) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        try {
            return read(bitmap);
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    static String read(Bitmap bitmap) {
        if (bitmap == null || bitmap.getWidth() > MAX_EDGE || bitmap.getHeight() > MAX_EDGE) return null;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        RGBLuminanceSource source = new RGBLuminanceSource(width, height, pixels);
        try {
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                    Collections.singletonMap(DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
        } catch (ReaderException unreadable) {
            return null;
        }
    }
}
