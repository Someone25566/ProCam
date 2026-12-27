package app.procam;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.ResultPoint;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Reads QR codes and other barcodes out of a frame grabbed from the preview.
 *
 * Deliberately free of any Android class so it can be run and measured on a desktop JVM
 * (harness/QrTest.java). The caller owns the pixels: this only reads them.
 *
 * The returned box is the code's own bounding box in fractions of the analysed frame, so the
 * overlay can place it wherever the frame was mapped to on screen.
 */
public final class QrScan {

    public static final class Hit {
        public final String text;
        public final String format;
        /** Left, top, right, bottom of the code, each 0..1 of the analysed frame. */
        public final float left, top, right, bottom;

        public Hit(String text, String format, float left, float top, float right, float bottom) {
            this.text = text;
            this.format = format;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public boolean isUrl() {
            String t = text.trim();
            if (t.regionMatches(true, 0, "http://", 0, 7) || t.regionMatches(true, 0, "https://", 0, 8)) return true;
            // A bare host with a dot and a known-looking TLD, no spaces: "example.com/x".
            if (t.indexOf(' ') >= 0 || t.indexOf('.') < 0) return false;
            int dot = t.indexOf('.');
            String tld = t.substring(dot + 1).split("[/?#]")[0];
            return tld.length() >= 2 && tld.length() <= 24 && tld.matches("[A-Za-z.]+");
        }
    }

    /** 1D symbologies get a wide flat box; everything else gets a box round the code itself. */
    private static final List<BarcodeFormat> LINEAR = Arrays.asList(
            BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.CODE_93,
            BarcodeFormat.CODABAR, BarcodeFormat.ITF,
            BarcodeFormat.EAN_8, BarcodeFormat.EAN_13,
            BarcodeFormat.UPC_A, BarcodeFormat.UPC_E);

    private static final Map<DecodeHintType, Object> PLAIN = new EnumMap<>(DecodeHintType.class);
    private static final Map<DecodeHintType, Object> HARD = new EnumMap<>(DecodeHintType.class);

    static {
        List<BarcodeFormat> fmts = new ArrayList<>(Arrays.asList(
                BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC,
                BarcodeFormat.PDF_417));
        fmts.addAll(LINEAR);
        PLAIN.put(DecodeHintType.POSSIBLE_FORMATS, fmts);
        HARD.putAll(PLAIN);
        HARD.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
    }

    // One reader per thread; the app only ever scans from its single detector thread.
    private static final MultiFormatReader READER = new MultiFormatReader();

    private QrScan() {}

    /** ARGB pixels (as Bitmap.getPixels gives them) to luma, then decode. */
    public static Hit scan(int[] argb, int w, int h) {
        byte[] luma = new byte[w * h];
        for (int i = 0; i < w * h; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            luma[i] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
        }
        return scanLuma(luma, w, h);
    }

    /**
     * A scan with a rescue pass. A code can be too small for the detector's fixed 8x8 sampling
     * grid when the grab is small or the code sits on a sheet with a tight white margin; doubling
     * every pixel keeps each edge exactly where it was and gives the binariser more to work with.
     * The second pass is only paid when the first came back empty, and the caller alternates
     * `deep` so a frame with nothing in it does not cost two full scans every time.
     */
    public static Hit scanRobust(int[] argb, int w, int h, boolean deep) {
        Hit hit = scan(argb, w, h);
        if (hit != null || !deep) return hit;
        int w2 = w * 2, h2 = h * 2;
        byte[] luma = new byte[w2 * h2];
        for (int y = 0; y < h2; y++) {
            int sy = (y >> 1) * w;
            int dy = y * w2;
            for (int x = 0; x < w2; x++) {
                int p = argb[sy + (x >> 1)];
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                luma[dy + x] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
            }
        }
        return scanLuma(luma, w2, h2);
    }

    public static Hit scanLuma(byte[] luma, int w, int h) {
        PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(luma, w, h, 0, 0, w, h, false);
        BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
        Result r;
        try {
            r = READER.decode(bmp, PLAIN);
        } catch (Exception quick) {
            try {
                r = READER.decode(bmp, HARD);
            } catch (Exception hard) {
                return null;
            } finally {
                READER.reset();
            }
        }
        if (r == null || r.getText() == null) return null;
        String fmt = r.getBarcodeFormat() == null ? "?" : r.getBarcodeFormat().name();
        float[] box = boxOf(r, LINEAR.contains(r.getBarcodeFormat()), w, h);
        return new Hit(r.getText(), fmt, box[0], box[1], box[2], box[3]);
    }

    /**
     * The detector reports the centres of a QR's three finder patterns (plus any alignment
     * pattern), and the guard bars of a 1D code. Those sit inside the printed symbol, so the
     * box is grown by a fraction of the span to land on the code's edges rather than inside it.
     */
    private static float[] boxOf(Result r, boolean linear, int w, int h) {
        ResultPoint[] pts = r.getResultPoints();
        if (pts == null || pts.length < 2) return new float[] {0.1f, 0.1f, 0.9f, 0.9f};
        // ResultPoint coordinates are source pixels; the caller wants fractions of the frame.
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        int n = 0;
        for (ResultPoint p : pts) {
            if (p == null) continue;
            minX = Math.min(minX, p.getX());
            maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY());
            maxY = Math.max(maxY, p.getY());
            n++;
        }
        if (n < 2) return new float[] {0.1f, 0.1f, 0.9f, 0.9f};

        float spanX = maxX - minX;
        float spanY = maxY - minY;
        if (linear) {
            // Guard bars only describe the middle line of the code, so give it height.
            float padX = Math.max(spanX * 0.04f, 2f);
            float halfH = Math.max(spanY * 0.5f, spanX * 0.18f);
            float cy = (minY + maxY) * 0.5f;
            return norm(minX - padX, cy - halfH, maxX + padX, cy + halfH, w, h);
        }
        // The three finder centres sit 3.5 modules in from each edge, so they span N-7 of the
        // symbol's N modules. Growing by 3.5/(N-7) of the span puts the frame on the code's own
        // edge: 19% for the 21 to 33 module codes people actually print, a little tight on the
        // largest versions and a little loose on the smallest.
        float padX = spanX * 0.19f;
        float padY = spanY * 0.19f;
        // A rotated (45 deg) QR has its finder centres in a diamond; grow enough to cover it.
        return norm(minX - padX, minY - padY, maxX + padX, maxY + padY, w, h);
    }

    private static float[] norm(float l, float t, float r, float b, int w, int h) {
        return new float[] {
                Math.max(0f, l / w), Math.max(0f, t / h),
                Math.min(1f, r / w), Math.min(1f, b / h)};
    }
}
