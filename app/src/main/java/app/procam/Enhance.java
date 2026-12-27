package app.procam;

/**
 * Post-capture still pipeline. Pure Java on YUV 4:2:0 planes, no Android classes, so the exact
 * same code that ships in the APK can be compiled and run on a desktop for verification.
 *
 * The output is written one row at a time through a RowSink. Nothing full-resolution is ever held
 * besides the three input planes: the upscale and the sharpening run in strips. That is what makes
 * a 16 MP photo on a phone with a small heap work instead of dying with OutOfMemoryError.
 *
 * Order of operations and why:
 *  1. Light luma denoise: grain goes, edges stay.
 *  2. Grey-edge white balance, measured only on near-neutral pixels, so a frame full of warm skin
 *     or a sunset is not pulled to grey.
 *  3. Base/detail split: a 16x downsample is the tone base, the residual is texture. The tone
 *     curve is applied to the base only, so lifting shadows does not lift noise.
 *  4. Shadow lift + highlight shoulder + a little midtone contrast, recombined with the detail
 *     above a noise floor (below it, detail is left alone - that is what keeps skin smooth).
 *  5. Chroma-only edge-aware denoise, then vibrance with warm skin hues held back. Chroma is
 *     scaled by the luma gain so lifted shadows do not turn grey-green.
 *  6. Lanczos-3 upscale on luma, Catmull-Rom on chroma, in strips.
 *  7. Detail-preserving unsharp mask with a halo clamp, per row.
 */
public final class Enhance {

    public static final class Settings {
        public float wb = 0.7f;
        /** How much of a colour cast in the shadows is removed. */
        public float shadowCast = 0.7f;
        public float shadowLift = 0.18f;
        public float highlightRoll = 0.50f;
        public float localContrast = 0.28f;
        public float chromaDenoise = 0.85f;
        public float lumaDenoise = 0.80f;
        public float vibrance = 0.28f;
        public float contrast = 0.08f;
        public boolean despeckle = true;
        public float sharpen = 0.30f;
        /** linear upscale factor for the luma plane; chroma follows at half size */
        public float scale = 1.41f;
        /** hard ceiling on output pixels, chosen by the caller from the device's heap */
        public int maxPixels = 24_000_000;

        /** 0 = Natural, 1 = Balanced, 2 = Strong */
        public static Settings preset(int level) {
            Settings s = new Settings();
            switch (level) {
                case 0:
                    s.shadowLift = 0.12f; s.localContrast = 0.18f; s.vibrance = 0.15f;
                    s.sharpen = 0.20f; s.chromaDenoise = 0.55f; s.wb = 0.5f;
                    break;
                case 2:
                    s.shadowLift = 0.26f; s.localContrast = 0.42f; s.vibrance = 0.42f;
                    s.sharpen = 0.36f; s.chromaDenoise = 0.85f; s.highlightRoll = 0.62f; s.wb = 0.85f;
                    break;
                default:
                    break;
            }
            return s;
        }
    }

    /** Receives one finished output row as ARGB ints. */
    public interface RowSink {
        void row(int y, int[] argb);
    }

    public static final class Stats {
        public int width, height;
        public float appliedScale;
        public String notes = "";
    }

    private Enhance() {}

    // ---------------------------------------------------------------- public entry

    /** Output size for a given source and budget. Used by the app before it allocates the bitmap. */
    public static int[] plan(int w, int h, float scale, int maxPixels) {
        if ((long) (w * scale) * (long) (h * scale) > maxPixels)
            scale = (float) Math.sqrt((double) maxPixels / ((double) w * h));
        if (scale < 1f) scale = 1f;
        int W = Math.max(2, ((int) Math.round(w * scale)) & ~1);
        int H = Math.max(2, ((int) Math.round(h * scale)) & ~1);
        return new int[]{W, H};
    }

    /** Runs the whole pipeline and streams the result out row by row. */
    public static Stats processToSink(byte[] y, byte[] u, byte[] v, int w, int h,
                                      Settings s, RowSink sink) {
        Stats st = new Stats();
        int[] wh = plan(w, h, s.scale, s.maxPixels);
        int W = wh[0], H = wh[1];
        st.width = W; st.height = H; st.appliedScale = (float) W / w;

        if (s.despeckle) despeckle(y, w, h);
        // Two passes when the setting is high: one 3x3 pass at these thresholds only takes about a
        // tenth off the grain, which is not enough to stop a noisy sensor looking like a noisy
        // sensor once the sharpener has finished with it.
        if (s.lumaDenoise > 0.01f) {
            denoiseY(y, w, h, s.lumaDenoise);
            // A second pass only where the frame is actually noisy: it doubles the cost of this
            // stage, and a clean daylight shot gains nothing from it.
            if (s.lumaDenoise > 0.6f && noiseLevel(y, w, h) > 2.0f) denoiseY(y, w, h, s.lumaDenoise * 0.9f);
        }

        float[] gains = wbGains(u, v, y, w, h);
        float gu = 1f + (gains[0] - 1f) * s.wb;
        float gv = 1f + (gains[1] - 1f) * s.wb;

        int bw = Math.max(1, w / 16), bh = Math.max(1, h / 16);
        int[] base = downsample(y, w, h, bw, bh);
        byte[] yt = new byte[w * h];
        toneMap(y, yt, base, bw, bh, w, h, s);
        base = null;

        int cw = (w + 1) / 2, ch = (h + 1) / 2;
        byte[] uu = new byte[cw * ch], vv = new byte[cw * ch];
        chroma(u, v, y, yt, uu, vv, w, h, cw, ch, gu, gv, s);
        // One more pass over the colour planes, guided by luma so an edge keeps its colour but a
        // flat area of skin loses the speckle. Colour noise is what makes a processed phone photo
        // look digital at 100%; a single 3x3 pass was not enough on this sensor.
        if (s.chromaDenoise > 0.35f && noiseLevel(y, w, h) > 2.0f)
            chromaPass(uu, vv, y, w, h, cw, ch, s.chromaDenoise * 0.85f);
        y = null; u = null; v = null;

        int cW = (W + 1) / 2, cH = (H + 1) / 2;

        // resample tables, built once
        int[] hxIdx = new int[W * 6], hxWt = new int[W * 6];
        buildTable(w, W, hxIdx, hxWt);
        int[] vyIdx = new int[H * 6], vyWt = new int[H * 6];
        buildTable(h, H, vyIdx, vyWt);
        int[] cxIdx = new int[cW * 4], cxWt = new int[cW * 4];
        buildTable4(cw, cW, cxIdx, cxWt);
        int[] cyIdx = new int[cH * 4], cyWt = new int[cH * 4];
        buildTable4(ch, cH, cyIdx, cyWt);

        final int strip = 48;
        int[] argb = new int[W];
        int[] yRow = new int[W], yRowUp = new int[W], yRowDn = new int[W];
        int[] uRow = new int[cW], vRow = new int[cW];

        for (int y0 = 0; y0 < H; y0 += strip) {
            int y1 = Math.min(H, y0 + strip);
            // source rows needed for this strip, with the Lanczos margin
            int sy0 = Math.max(0, (int) Math.floor(y0 / (double) W * w) - 3);
            int sy1 = Math.min(h, (int) Math.ceil(y1 / (double) W * w) + 4);
            if (sy1 - sy0 < 1) sy1 = Math.min(h, sy0 + 1);
            int rows = sy1 - sy0;
            byte[] stripY = new byte[rows * W];

            // horizontal pass into the strip
            for (int r = 0; r < rows; r++) {
                int srow = (sy0 + r) * w, drow = r * W;
                for (int x = 0; x < W; x++) {
                    int o = x * 6, acc = 0;
                    for (int t = 0; t < 6; t++) acc += (yt[srow + hxIdx[o + t]] & 255) * hxWt[o + t];
                    int val = acc >> 10;
                    stripY[drow + x] = (byte) (val > 255 ? 255 : (val < 0 ? 0 : val));
                }
            }
            // chroma rows for this strip (half resolution, no sharpening)
            int cy0 = y0 / 2, cy1 = Math.min(cH, (y1 + 1) / 2 + 1);
            int cuy0 = Math.max(0, (int) Math.floor(cy0 / (double) cW * cw) - 2);
            int cuy1 = Math.min(ch, (int) Math.ceil(cy1 / (double) cW * cw) + 3);
            if (cuy1 - cuy0 < 1) cuy1 = Math.min(ch, cuy0 + 1);
            int crows = cuy1 - cuy0;
            byte[] stripU = new byte[crows * cW], stripV = new byte[crows * cW];
            for (int r = 0; r < crows; r++) {
                int srow = (cuy0 + r) * cw, drow = r * cW;
                for (int x = 0; x < cW; x++) {
                    int o = x * 4, accU = 0, accV = 0;
                    for (int t = 0; t < 4; t++) {
                        int si = srow + cxIdx[o + t];
                        accU += (uu[si] & 255) * cxWt[o + t];
                        accV += (vv[si] & 255) * cxWt[o + t];
                    }
                    int pu = accU >> 10, pv = accV >> 10;
                    stripU[drow + x] = (byte) (pu > 255 ? 255 : (pu < 0 ? 0 : pu));
                    stripV[drow + x] = (byte) (pv > 255 ? 255 : (pv < 0 ? 0 : pv));
                }
            }

            // Three rolling rows: the vertical filter runs once per output row and the result is
            // reused as a neighbour. Sampling all three neighbours every row did the same work
            // three times and was the biggest cost in the pipeline.
            int[] above = yRowUp, cur = yRow, below = yRowDn;
            sampleRow(stripY, W, rows, sy0, vyIdx, vyWt, Math.max(0, y0 - 1) * 6, above);
            sampleRow(stripY, W, rows, sy0, vyIdx, vyWt, y0 * 6, cur);
            sampleRow(stripY, W, rows, sy0, vyIdx, vyWt, Math.min(H - 1, y0 + 1) * 6, below);

            for (int yy = y0; yy < y1; yy++) {
                int vy = yy * 6;
                if (s.sharpen > 0.01f) sharpenRow(above, cur, below, W, s.sharpen);
                int[] tmp = above; above = cur; cur = below; below = tmp;
                sampleRow(stripY, W, rows, sy0, vyIdx, vyWt, Math.min(H - 1, yy + 2) * 6, below);

                int cyOut = Math.min(cH - 1, yy / 2);
                int vyc = cyOut * 4;
                int baseRow = (cyIdx[vyc] - cuy0) * cW;
                int baseRow2 = (cyIdx[vyc + 1] - cuy0) * cW;
                int baseRow3 = (cyIdx[vyc + 2] - cuy0) * cW;
                int baseRow4 = (cyIdx[vyc + 3] - cuy0) * cW;
                int w0 = cyWt[vyc], w1 = cyWt[vyc + 1], w2 = cyWt[vyc + 2], w3 = cyWt[vyc + 3];
                for (int x = 0; x < cW; x++) {
                    int pu = ((stripU[baseRow + x] & 255) * w0 + (stripU[baseRow2 + x] & 255) * w1
                            + (stripU[baseRow3 + x] & 255) * w2 + (stripU[baseRow4 + x] & 255) * w3) >> 10;
                    int pv = ((stripV[baseRow + x] & 255) * w0 + (stripV[baseRow2 + x] & 255) * w1
                            + (stripV[baseRow3 + x] & 255) * w2 + (stripV[baseRow4 + x] & 255) * w3) >> 10;
                    uRow[x] = pu > 255 ? 255 : (pu < 0 ? 0 : pu);
                    vRow[x] = pv > 255 ? 255 : (pv < 0 ? 0 : pv);
                }
                // one output row to ARGB
                for (int x = 0; x < W; x++) {
                    int Y = above[x];
                    int ci = x >> 1;
                    float U = uRow[ci] - 128f;
                    float V = vRow[ci] - 128f;
                    float r = Y + 1.402f * V;
                    float g = Y - 0.344136f * U - 0.714136f * V;
                    float b = Y + 1.772f * U;
                    argb[x] = 0xFF000000 | (clampInt(r) << 16) | (clampInt(g) << 8) | clampInt(b);
                }
                sink.row(yy, argb);
            }
        }
        st.notes = String.format(java.util.Locale.US, "wb u=%.2f v=%.2f scale=%.2f %dx%d",
                gu, gv, st.appliedScale, W, H);
        return st;
    }

    private static int clampRow(int rel, int rows) {
        return rel < 0 ? 0 : (rel >= rows ? rows - 1 : rel);
    }

    /** Vertical resample of one output row from the horizontal strip. */
    private static void sampleRow(byte[] strip, int W, int rows, int sy0,
                                  int[] idx, int[] wt, int outRow6, int[] out) {
        int a0 = idx[outRow6], a1 = idx[outRow6 + 1], a2 = idx[outRow6 + 2];
        int a3 = idx[outRow6 + 3], a4 = idx[outRow6 + 4], a5 = idx[outRow6 + 5];
        int w0 = wt[outRow6], w1 = wt[outRow6 + 1], w2 = wt[outRow6 + 2];
        int w3 = wt[outRow6 + 3], w4 = wt[outRow6 + 4], w5 = wt[outRow6 + 5];
        // The resample table is built against the whole source, so a tap can sit just outside the
        // strip that is currently in memory; clamping to the strip edge gives the same value the
        // source would and keeps the read inside the array.
        int r0 = clampRow(a0 - sy0, rows) * W, r1 = clampRow(a1 - sy0, rows) * W, r2 = clampRow(a2 - sy0, rows) * W;
        int r3 = clampRow(a3 - sy0, rows) * W, r4 = clampRow(a4 - sy0, rows) * W, r5 = clampRow(a5 - sy0, rows) * W;
        for (int x = 0; x < W; x++) {
            int acc = (strip[r0 + x] & 255) * w0 + (strip[r1 + x] & 255) * w1
                    + (strip[r2 + x] & 255) * w2 + (strip[r3 + x] & 255) * w3
                    + (strip[r4 + x] & 255) * w4 + (strip[r5 + x] & 255) * w5;
            int v = acc >> 10;
            out[x] = v > 255 ? 255 : (v < 0 ? 0 : v);
        }
    }

    /** Unsharp mask on one row, with a halo clamp against the 3x3 neighbourhood. */
    private static void sharpenRow(int[] above, int[] cur, int[] below, int w, float amount) {
        for (int x = 0; x < w; x++) {
            int c = cur[x];
            int xl = x > 0 ? x - 1 : 0, xr = x < w - 1 ? x + 1 : w - 1;
            int blur = (above[xl] + 2 * above[x] + above[xr]
                    + 2 * (cur[xl] + 2 * c + cur[xr])
                    + below[xl] + 2 * below[x] + below[xr]) >> 4;
            int d = c - blur;
            if (d == 0 || Math.abs(d) < 2) continue;
            int lo = Math.min(c, Math.min(Math.min(above[xl], above[x]), Math.min(above[xr], cur[xl])));
            lo = Math.min(lo, Math.min(cur[xr], Math.min(below[xl], Math.min(below[x], below[xr]))));
            int hi = Math.max(c, Math.max(Math.max(above[xl], above[x]), Math.max(above[xr], cur[xl])));
            hi = Math.max(hi, Math.max(cur[xr], Math.max(below[xl], Math.max(below[x], below[xr]))));
            int v = c + Math.round(d * amount);
            if (v > hi) v = hi; else if (v < lo) v = lo;
            cur[x] = v > 255 ? 255 : (v < 0 ? 0 : v);
        }
    }

    // ---------------------------------------------------------------- white balance

    static float[] wbGains(byte[] u, byte[] v, byte[] y, int w, int h) {
        int cw = (w + 1) / 2, ch = (h + 1) / 2;
        long su = 0, sv = 0, n = 0;
        for (int cy = 0; cy < ch; cy++) {
            for (int cx = 0; cx < cw; cx++) {
                int yy = (cy * 2) * w + cx * 2;
                if (yy >= y.length) continue;
                int l = y[yy] & 255;
                if (l < 32 || l > 224) continue;
                int cu = (u[cy * cw + cx] & 255) - 128;
                int cv = (v[cy * cw + cx] & 255) - 128;
                if (Math.abs(cu) > 16 || Math.abs(cv) > 16) continue;
                su += 128 + cu; sv += 128 + cv; n++;
            }
        }
        if (n < (long) cw * ch / 50) return new float[]{1f, 1f};
        float mu = (float) su / n, mv = (float) sv / n;
        float gu = mu > 1f ? clamp(128f / mu, 0.92f, 1.08f) : 1f;
        float gv = mv > 1f ? clamp(128f / mv, 0.92f, 1.08f) : 1f;
        return new float[]{gu, gv};
    }

    // ---------------------------------------------------------------- tone

    private static int[] downsample(byte[] y, int w, int h, int bw, int bh) {
        int[] out = new int[bw * bh];
        int sx = w / bw, sy = h / bh;
        for (int by = 0; by < bh; by++) {
            int y0 = by * sy, y1 = Math.min(h, y0 + sy);
            for (int bx = 0; bx < bw; bx++) {
                int x0 = bx * sx, x1 = Math.min(w, x0 + sx);
                long sum = 0; int n = 0;
                for (int yy = y0; yy < y1; yy++) {
                    int row = yy * w;
                    for (int xx = x0; xx < x1; xx++) { sum += y[row + xx] & 255; n++; }
                }
                out[by * bw + bx] = n > 0 ? (int) (sum / n) : 0;
            }
        }
        return out;
    }

    private static void toneMap(byte[] y, byte[] out, int[] base, int bw, int bh, int w, int h, Settings s) {
        float lift = s.shadowLift, roll = s.highlightRoll;
        int[] curve = new int[256];
        for (int i = 0; i < 256; i++) {
            float b = i / 255f;
            float lifted = (float) Math.pow(b, 1.0 - 0.42 * lift);
            if (lifted > 0.78f) {
                float t = (lifted - 0.78f) / 0.22f;
                float comp = (float) (1.0 - Math.pow(1.0 - t, 1.0 + 1.6 * roll));
                lifted = 0.78f + 0.22f * comp;
            }
            float c = 0.5f + (lifted - 0.5f) * (1f + s.contrast);
            curve[i] = Math.round(clamp(c, 0f, 1f) * 255f);
        }
        float det = 1f + s.localContrast;
        final float noiseFloor = 0.025f;
        float bx = (float) (bw - 1) / Math.max(1, w - 1);
        float by = (float) (bh - 1) / Math.max(1, h - 1);
        for (int yy = 0; yy < h; yy++) {
            float fy = yy * by;
            int y0 = (int) fy; int y1 = Math.min(bh - 1, y0 + 1); float ty = fy - y0;
            int row = yy * w;
            int b0 = y0 * bw, b1 = y1 * bw;
            for (int xx = 0; xx < w; xx++) {
                float fx = xx * bx;
                int x0 = (int) fx; int x1 = Math.min(bw - 1, x0 + 1); float tx = fx - x0;
                float b00 = base[b0 + x0], b10 = base[b0 + x1], b01 = base[b1 + x0], b11 = base[b1 + x1];
                float bl = (b00 + (b10 - b00) * tx) * (1 - ty) + (b01 + (b11 - b01) * tx) * ty;
                if (bl < 1f) bl = 1f;
                int yv = y[row + xx] & 255;
                int bTone = curve[Math.min(255, Math.round(bl))];
                float ratio = (yv + 0.5f) / (bl + 0.5f);
                float dd = ratio - 1f;
                float mag = dd < 0 ? -dd : dd;
                if (mag > noiseFloor) dd = (dd < 0 ? -1f : 1f) * (mag - noiseFloor);
                else dd = 0f;
                int v = Math.round(bTone * (1f + dd * det));
                out[row + xx] = (byte) (v > 255 ? 255 : (v < 0 ? 0 : v));
            }
        }
    }

    // ---------------------------------------------------------------- denoise / chroma

    /**
     * Conservative single-pixel cleanup, kept as a safety net rather than the main fix.
     *
     * A pixel is replaced only when it sits far below BOTH its horizontal and its vertical
     * neighbours, which no real detail does. Dead pixels come in pairs and clusters on this sensor,
     * so this pass cannot be the whole answer and a wider median turned dots into grey smudges -
     * those are handled by the per-camera defect map, which knows exactly where they are. This
     * stays deliberately narrow so it can never eat detail.
     */
    static void despeckle(byte[] y, int w, int h) {
        if (w < 3 || h < 3) return;
        byte[] src = y.clone();
        final int limit = 40;
        for (int r = 1; r < h - 1; r++) {
            int o = r * w;
            for (int x = 1; x < w - 1; x++) {
                int i = o + x;
                int c = src[i] & 255;
                int l = src[i - 1] & 255, rr = src[i + 1] & 255;
                int u = src[i - w] & 255, d = src[i + w] & 255;
                int horiz = Math.min(Math.abs(c - l), Math.abs(c - rr));
                int vert = Math.min(Math.abs(c - u), Math.abs(c - d));
                if (horiz > limit && vert > limit) {
                    int a = l < rr ? l : rr, b = l < rr ? rr : l;
                    int e = u < d ? u : d, f = u < d ? d : u;
                    int lo = a < e ? a : e, hi = b > f ? b : f;
                    y[i] = (byte) ((lo + hi + 1) >> 1);
                }
            }
        }
    }

    /** Rough grain estimate: mean neighbour difference on a sparse grid, so it is nearly free. */
    static float noiseLevel(byte[] y, int w, int h) {
        long sum = 0; int n = 0;
        for (int r = 2; r < h - 2; r += 7) {
            int o = r * w;
            for (int x = 2; x < w - 2; x += 7) {
                int c = y[o + x] & 255;
                sum += Math.abs(c - (y[o + x + 1] & 255)) + Math.abs(c - (y[o + w + x] & 255));
                n += 2;
            }
        }
        return n == 0 ? 0f : (float) sum / n;
    }

    static void denoiseY(byte[] y, int w, int h, float k) {
        byte[] src = y.clone();
        for (int yy = 0; yy < h; yy++) {
            int y0 = Math.max(0, yy - 1) * w, y1 = yy * w, y2 = Math.min(h - 1, yy + 1) * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - 1), x2 = Math.min(w - 1, x + 1);
                int c = src[y1 + x] & 255;
                float sum = 0, wsum = 0;
                for (int r = 0; r < 3; r++) {
                    int row = r == 0 ? y0 : (r == 1 ? y1 : y2);
                    for (int cc = 0; cc < 3; cc++) {
                        int xx = cc == 0 ? x0 : (cc == 1 ? x : x2);
                        int val = src[row + xx] & 255;
                        int d = Math.abs(val - c);
                        if (d > 18) continue;
                        float wt = 1f - d / 18f;
                        sum += val * wt; wsum += wt;
                    }
                }
                if (wsum <= 0f) continue;
                int v = Math.round(c + (sum / wsum - c) * k);
                y[y1 + x] = (byte) (v > 255 ? 255 : (v < 0 ? 0 : v));
            }
        }
    }

    /** Edge-aware 3x3 smoothing of the colour planes, weighted by luma similarity. */
    private static void chromaPass(byte[] uu, byte[] vv, byte[] y, int w, int h, int cw, int ch, float k) {
        byte[] su = uu.clone(), sv = vv.clone();
        for (int cy = 0; cy < ch; cy++) {
            for (int cx = 0; cx < cw; cx++) {
                int idx = cy * cw + cx;
                int lc = lumaAt(y, w, h, cx * 2, cy * 2);
                float sumU = 0f, sumV = 0f, wsum = 0f;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = cy + dy;
                    if (ny < 0 || ny >= ch) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = cx + dx;
                        if (nx < 0 || nx >= cw) continue;
                        int nl = lumaAt(y, w, h, nx * 2, ny * 2);
                        int d = Math.abs(nl - lc);
                        if (d > 20) continue;
                        float wt = (1f - d / 20f) * (dx == 0 && dy == 0 ? 2f : 1f);
                        int ni = ny * cw + nx;
                        sumU += (su[ni] & 255) * wt;
                        sumV += (sv[ni] & 255) * wt;
                        wsum += wt;
                    }
                }
                if (wsum <= 0f) continue;
                float fu = (su[idx] & 255) + (sumU / wsum - (su[idx] & 255)) * k;
                float fv = (sv[idx] & 255) + (sumV / wsum - (sv[idx] & 255)) * k;
                uu[idx] = (byte) clamp(fu, 0f, 255f);
                vv[idx] = (byte) clamp(fv, 0f, 255f);
            }
        }
    }

    private static void chroma(byte[] u, byte[] v, byte[] y, byte[] yt, byte[] ou, byte[] ov,
                               int w, int h, int cw, int ch, float gu, float gv, Settings s) {
        float k = clamp(s.chromaDenoise, 0f, 1f);
        // A cast that only shows up in the shadows - his photos come out blue down there - cannot be
        // fixed by a white balance taken from the midtones. The average colour of the dark pixels is
        // compared with the average of the whole frame and the difference is taken back out, in
        // proportion to how dark the pixel is.
        double shU = 0, shV = 0, glU = 0, glV = 0;
        long shN = 0, glN = 0;
        for (int cy = 0; cy < ch; cy += 2) {
            for (int cx = 0; cx < cw; cx += 2) {
                int idx = cy * cw + cx;
                int l = lumaAt(y, w, h, cx * 2, cy * 2);
                int uu = u[idx] & 255, vv = v[idx] & 255;
                glU += uu; glV += vv; glN++;
                if (l < 70) { shU += uu; shV += vv; shN++; }
            }
        }
        float castU = 0f, castV = 0f;
        if (shN > 64 && glN > 64) {
            // The whole frame carries the cast, so comparing the shadows with the frame average
            // finds nothing to correct. The shadows are pulled toward neutral instead, which is
            // what a white balance taken from the dark end of the picture would do.
            castU = (float) -((shU / shN) - 128.0) * clamp(s.shadowCast, 0f, 1.5f);
            castV = (float) -((shV / shN) - 128.0) * clamp(s.shadowCast, 0f, 1.5f);
        }
        for (int cy = 0; cy < ch; cy++) {
            for (int cx = 0; cx < cw; cx++) {
                int idx = cy * cw + cx;
                int uc = u[idx] & 255, vc = v[idx] & 255;
                int lc = lumaAt(y, w, h, cx * 2, cy * 2);
                float sumU = uc, sumV = vc, wsum = 1f;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = cy + dy; if (ny < 0 || ny >= ch) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = cx + dx; if (nx < 0 || nx >= cw) continue;
                        if (dx == 0 && dy == 0) continue;
                        int ni = ny * cw + nx;
                        int nl = lumaAt(y, w, h, nx * 2, ny * 2);
                        int d = Math.abs(nl - lc);
                        if (d > 24) continue;
                        float wt = 1f - d / 24f;
                        sumU += (u[ni] & 255) * wt; sumV += (v[ni] & 255) * wt; wsum += wt;
                    }
                }
                float fu = uc + (sumU / wsum - uc) * k;
                float fv = vc + (sumV / wsum - vc) * k;
                fu = 128f + (fu - 128f) * gu;
                fv = 128f + (fv - 128f) * gv;
                int ly = lumaAt(y, w, h, cx * 2, cy * 2);
                if (castU != 0f || castV != 0f) {
                    float wsh = ly >= 80 ? 0f : (80f - ly) / 80f;
                    fu += castU * wsh;
                    fv += castV * wsh;
                }
                int lt = lumaAt(yt, w, h, cx * 2, cy * 2);
                float f = (lt + 8f) / (ly + 8f);
                float satGain = (float) Math.pow(f, 0.45);
                satGain = satGain < 0.65f ? 0.65f : (satGain > 1.7f ? 1.7f : satGain);
                fu = 128f + (fu - 128f) * satGain;
                fv = 128f + (fv - 128f) * satGain;
                float cu = fu - 128f, cv = fv - 128f;
                float sat = (float) Math.sqrt(cu * cu + cv * cv);
                float boost = 1f + s.vibrance * (1f - Math.min(sat / 70f, 1f));
                if (cv > 6f && Math.abs(cu) < 26f) boost = 1f + (boost - 1f) * 0.45f;
                fu = 128f + cu * boost;
                fv = 128f + cv * boost;
                ou[idx] = (byte) clamp(fu, 0f, 255f);
                ov[idx] = (byte) clamp(fv, 0f, 255f);
            }
        }
    }

    private static int lumaAt(byte[] y, int w, int h, int x, int yy) {
        int xx = Math.min(w - 1, x), y2 = Math.min(h - 1, yy);
        return y[y2 * w + xx] & 255;
    }

    // ---------------------------------------------------------------- tables

    private static void buildTable(int s, int d, int[] idx, int[] wt) {
        float ratio = (float) s / d;
        for (int i = 0; i < d; i++) {
            float center = (i + 0.5f) * ratio - 0.5f;
            int first = (int) Math.floor(center) - 2;
            float sum = 0f;
            float[] wf = new float[6];
            for (int t = 0; t < 6; t++) {
                float x = center - (first + t);
                wf[t] = lanczos(x);
                sum += wf[t];
            }
            int o = i * 6;
            for (int t = 0; t < 6; t++) {
                int p = first + t;
                if (p < 0) p = 0; else if (p >= s) p = s - 1;
                idx[o + t] = p;
                wt[o + t] = Math.round(wf[t] / sum * 1024f);
            }
        }
    }

    private static void buildTable4(int s, int d, int[] idx, int[] wt) {
        float ratio = (float) s / d;
        for (int i = 0; i < d; i++) {
            float center = (i + 0.5f) * ratio - 0.5f;
            int first = (int) Math.floor(center) - 1;
            float[] wf = new float[4];
            float sum = 0f;
            for (int t = 0; t < 4; t++) {
                float x = center - (first + t);
                wf[t] = catmullRom(x);
                sum += wf[t];
            }
            int o = i * 4;
            for (int t = 0; t < 4; t++) {
                int p = first + t;
                if (p < 0) p = 0; else if (p >= s) p = s - 1;
                idx[o + t] = p;
                wt[o + t] = Math.round(wf[t] / sum * 1024f);
            }
        }
    }

    private static float lanczos(float x) {
        float a = 3f;
        x = Math.abs(x);
        if (x < 1e-6f) return 1f;
        if (x >= a) return 0f;
        double px = Math.PI * x;
        return (float) (a * Math.sin(px) * Math.sin(px / a) / (px * px));
    }

    private static float catmullRom(float x) {
        x = Math.abs(x);
        if (x < 1f) return 1.5f * x * x * x - 2.5f * x * x + 1f;
        if (x < 2f) return -0.5f * x * x * x + 2.5f * x * x - 4f * x + 2f;
        return 0f;
    }

    // ---------------------------------------------------------------- colour conversion

    /** ARGB ints to YUV 4:2:0 (BT.601 full range, the JPEG convention). */
    public static void fromArgb(int[] argb, int w, int h, byte[] y, byte[] u, byte[] v) {
        int cw = (w + 1) / 2, ch = (h + 1) / 2;
        for (int yy = 0; yy < h; yy++)
            for (int xx = 0; xx < w; xx++) {
                int c = argb[yy * w + xx];
                y[yy * w + xx] = (byte) clamp(0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255), 0, 255);
            }
        for (int cy = 0; cy < ch; cy++)
            for (int cx = 0; cx < cw; cx++) {
                float su = 0, sv = 0; int n = 0;
                for (int dy = 0; dy < 2; dy++) {
                    int yy = cy * 2 + dy; if (yy >= h) continue;
                    for (int dx = 0; dx < 2; dx++) {
                        int xx = cx * 2 + dx; if (xx >= w) continue;
                        int c = argb[yy * w + xx];
                        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                        su += -0.168736f * r - 0.331264f * g + 0.5f * b + 128f;
                        sv += 0.5f * r - 0.418688f * g - 0.081312f * b + 128f;
                        n++;
                    }
                }
                u[cy * cw + cx] = (byte) clamp(su / n, 0, 255);
                v[cy * cw + cx] = (byte) clamp(sv / n, 0, 255);
            }
    }

    /**
     * Row-pair variant used by the app: converts two source rows into luma and chroma without ever
     * holding the whole image as ARGB. Saves a full-resolution int array (64 MB on a 16 MP photo).
     */
    public static void fromArgbRows(int[] row0, int[] row1, int w, int yy, int h,
                                    byte[] y, byte[] u, byte[] v, int cw) {
        int cwRow = yy / 2 * cw;
        for (int x = 0; x < w; x++) {
            int c = row0[x];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            y[yy * w + x] = (byte) clamp(0.299f * r + 0.587f * g + 0.114f * b, 0, 255);
        }
        // The caller passes two rows and steps by two, so the second luma row has to be written
        // here as well. Leaving it out left every odd row at zero: half the photo came out black,
        // which is the horizontal banding seen in the processed JPEG.
        if (row1 != null && yy + 1 < h) {
            int off = (yy + 1) * w;
            for (int x = 0; x < w; x++) {
                int c = row1[x];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                y[off + x] = (byte) clamp(0.299f * r + 0.587f * g + 0.114f * b, 0, 255);
            }
        }
        for (int x = 0; x < w; x += 2) {
            float su = 0, sv = 0; int n = 0;
            for (int dx = 0; dx < 2; dx++) {
                int xx = x + dx; if (xx >= w) continue;
                int c = row0[xx];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                su += -0.168736f * r - 0.331264f * g + 0.5f * b + 128f;
                sv += 0.5f * r - 0.418688f * g - 0.081312f * b + 128f;
                n++;
            }
            if (row1 != null) {
                for (int dx = 0; dx < 2; dx++) {
                    int xx = x + dx; if (xx >= w) continue;
                    int c = row1[xx];
                    int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                    su += -0.168736f * r - 0.331264f * g + 0.5f * b + 128f;
                    sv += 0.5f * r - 0.418688f * g - 0.081312f * b + 128f;
                    n++;
                }
            }
            int ci = cwRow + x / 2;
            if (ci < u.length) {
                u[ci] = (byte) clamp(su / n, 0, 255);
                v[ci] = (byte) clamp(sv / n, 0, 255);
            }
        }
    }

    private static int clampInt(float v) { return (int) (v < 0 ? 0 : (v > 255 ? 255 : v)); }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private static byte clamp(float v, int lo, int hi) { return (byte) (v < lo ? lo : (v > hi ? hi : Math.round(v))); }
}
