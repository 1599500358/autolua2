package com.autolua.engine.extension.display;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Hardware-accelerated PNG/JPEG encoding and optional downscaling backed by Android Bitmap (Skia).
 * Used from JNI Display.cpp with zero extra native binary size.
 */
public final class DisplayCodec {
    public static final int FORMAT_PNG = 0;
    public static final int FORMAT_JPEG = 1;

    private DisplayCodec() {
    }

    /**
     * Encodes tightly packed RGBA_8888 (4 bytes/pixel) or RGB_888 (3 bytes/pixel) bytes.
     * Returns null on error.
     */
    public static byte[] encode(
            ByteBuffer packedPixels,
            int width,
            int height,
            int pixelStride,
            int format,
            int quality,
            int maxWidth,
            int[] outSize
    ) {
        if (packedPixels == null || width <= 0 || height <= 0) {
            return null;
        }
        Bitmap bitmap = null;
        Bitmap scaled = null;
        try {
            packedPixels.rewind();
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            if (pixelStride == 4) {
                bitmap.copyPixelsFromBuffer(packedPixels);
            } else if (pixelStride == 3) {
                int count = width * height;
                byte[] rgba = new byte[count * 4];
                for (int i = 0, j = 0; i < count; i++, j += 4) {
                    rgba[j] = packedPixels.get();
                    rgba[j + 1] = packedPixels.get();
                    rgba[j + 2] = packedPixels.get();
                    rgba[j + 3] = (byte) 0xFF;
                }
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba));
            } else {
                return null;
            }

            Bitmap target = bitmap;
            if (maxWidth > 0 && width > maxWidth) {
                int targetW = maxWidth;
                int targetH = Math.max(1, (int) Math.round((double) height * targetW / (double) width));
                scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true);
                target = scaled;
            }

            if (outSize != null && outSize.length >= 2) {
                outSize[0] = target.getWidth();
                outSize[1] = target.getHeight();
            }

            Bitmap.CompressFormat compressFormat = (format == FORMAT_JPEG)
                    ? Bitmap.CompressFormat.JPEG
                    : Bitmap.CompressFormat.PNG;
            int clampedQuality = (format == FORMAT_JPEG)
                    ? (quality <= 0 ? 80 : Math.max(10, Math.min(100, quality)))
                    : 100;

            ByteArrayOutputStream baos = new ByteArrayOutputStream(
                    format == FORMAT_JPEG ? Math.max(16 * 1024, (target.getWidth() * target.getHeight()) / 8) : 64 * 1024
            );
            if (!target.compress(compressFormat, clampedQuality, baos)) {
                return null;
            }
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (scaled != null && scaled != bitmap) {
                scaled.recycle();
            }
            if (bitmap != null) {
                bitmap.recycle();
            }
        }
    }
}
