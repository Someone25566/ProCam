package app.procam;

/**
 * Frame-rate conversion core. Pure Java on YUV 4:2:0 planes, no Android classes, so the same
 * code that ships in the APK also runs in the desktop harness used to measure it.
 *
 * The old generator blended the two nearest source frames for every output frame. On anything
 * that moves that produces a double exposure: two positions of the same hand, ghost edges, and
 * a soft "wrong" look. It also had a bug that pinned the "previous" frame to the first frame of
 * the clip, so every blended frame carried a ghost of frame 0.
 *
 * This one is motion-adaptive per pixel:
 *   - where the two source frames agree (flat areas, static background) it cross-fades, which is
 *     what makes 60fps look smooth;
 *   - where they disagree (moving edges, hands, faces) it takes the temporally nearer frame, so
 *     nothing is ever drawn twice;
 *   - chroma follows the same decision, so colour does not trail behind a moving edge.
 */
public final class Interp {

    /** Threshold on |Y_a - Y_b| above which a pixel counts as moving. */
    public static final int MOTION_T = 18;
    /** After warping, a bigger difference than this is an occlusion, not motion. */
    public static final int OCCLUSION_T = 70;

    private Interp() {}

    /**
     * One interpolated frame.
     *
     * @param t position between frame a (0) and frame b (1)
     */
    public static void frame(byte[] aY, byte[] aU, byte[] aV,
                             byte[] bY, byte[] bU, byte[] bV,
                             int w, int h, float t,
                             byte[] oY, byte[] oU, byte[] oV) {
        int wt = Math.round(Math.max(0f, Math.min(1f, t)) * 256f);
        boolean nearestB = wt >= 128;
        int iw = 256 - wt;

        // pass 1: luma. One decision per pixel: moving -> nearest frame, still -> cross-fade.
        // No neighbour lookahead here on purpose: it cost 6x the time for a 1px rim that the
        // eye does not see at 60fps.
        for (int i = 0, n = w * h; i < n; i++) {
            int a = aY[i] & 255, b = bY[i] & 255;
            int d = a > b ? a - b : b - a;
            oY[i] = (byte) (d >= MOTION_T ? (nearestB ? b : a) : (((a * iw) + (b * wt)) >> 8));
        }
        // pass 2: chroma, same mask read at half resolution
        int cw = (w + 1) / 2, ch = (h + 1) / 2;
        for (int cy = 0; cy < ch; cy++) {
            int yBase = Math.min(h - 1, cy * 2) * w;
            for (int cx = 0; cx < cw; cx++) {
                int ci = cy * cw + cx;
                int x = Math.min(w - 1, cx * 2);
                int a = aY[yBase + x] & 255, b = bY[yBase + x] & 255;
                int d = a > b ? a - b : b - a;
                boolean moving = d >= MOTION_T;
                int au = aU[ci] & 255, bu = bU[ci] & 255;
                int av = aV[ci] & 255, bv = bV[ci] & 255;
                if (moving) {
                    oU[ci] = (byte) (nearestB ? bu : au);
                    oV[ci] = (byte) (nearestB ? bv : av);
                } else {
                    oU[ci] = (byte) (((au * iw) + (bu * wt)) >> 8);
                    oV[ci] = (byte) (((av * iw) + (bv * wt)) >> 8);
                }
            }
        }
    }

    /**
     * Same interpolation on a packed YUV 4:2:0 buffer (Y then U then V in one array), which is
     * what the MediaCodec path already has in hand.
     */
    /**
     * Builds the frame at time t between a and b.
     *
     * This used to snap each pixel to whichever frame was nearer wherever the two differed, which
     * meant a moving subject was only ever drawn at its position in a or in b - the output had twice
     * the frames but the same motion, so it looked no smoother and sometimes worse. What it does now
     * is estimate the motion between the two frames, then draw the subject where it actually was at
     * time t: a is pushed forward by t of the motion, b is pulled back by the rest, and the two are
     * blended. Pixels where the two disagree badly after warping (an occlusion) take the nearer
     * frame instead of a ghost.
     */
    public static void framePacked(byte[] a, byte[] b, int w, int h, float t, byte[] out) {
        framePacked(a, b, w, h, t, out, motion(a, b, w, h));
    }

    /** Same frame, with the motion vector already known - one search per source pair, not per frame. */
    public static void framePacked(byte[] a, byte[] b, int w, int h, float t, byte[] out, int[] mv) {
        int wt = Math.round(Math.max(0f, Math.min(1f, t)) * 256f);
        int fz = w * h;
        // The subject sat at x in a and x+mv in b, so at time t it is at x+t*mv. To draw it there,
        // a is read from behind by t of the motion and b from ahead by the rest.
        float tt = Math.max(0f, Math.min(1f, t));
        float ax = -mv[0] * tt, ay = -mv[1] * tt;
        float bx = mv[0] * (1f - tt), by = mv[1] * (1f - tt);
        boolean moving = mv[0] != 0 || mv[1] != 0;
        if (!moving) {
            int iw = 256 - wt;
            for (int i = 0; i < a.length; i++) {
                int av = a[i] & 255, bv = b[i] & 255;
                out[i] = (byte) (((av * iw) + (bv * wt)) >> 8);
            }
            return;
        }
        // luma: sample a forward along the motion and b backward, then blend
        for (int y = 0; y < h; y++) {
            int o = y * w;
            for (int x = 0; x < w; x++) {
                int av = sample(a, w, h, x + ax, y + ay);
                int bv = sample(b, w, h, x + bx, y + by);
                int d = av > bv ? av - bv : bv - av;
                int v;
                if (d >= OCCLUSION_T) v = wt >= 128 ? bv : av;
                else v = ((av * (256 - wt)) + (bv * wt)) >> 8;
                out[o + x] = (byte) v;
            }
        }
        // chroma: half resolution, warped the same way, no occlusion test
        int cw = (w + 1) / 2;
        int ch = (h + 1) / 2;
        int csize = cw * ch;
        for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
                int i = fz + y * cw + x;
                if (i >= out.length) break;
                int av = samplePlane(a, fz, cw, ch, x + ax / 2f, y + ay / 2f, a.length - fz);
                int bv = samplePlane(b, fz, cw, ch, x + bx / 2f, y + by / 2f, b.length - fz);
                out[i] = (byte) (((av * (256 - wt)) + (bv * wt)) >> 8);
            }
        }
        int cv = fz + csize;
        if (cv < out.length) {
            for (int i = cv; i < out.length; i++) {
                int av = a[i] & 255, bv = b[i] & 255;
                out[i] = (byte) (((av * (256 - wt)) + (bv * wt)) >> 8);
            }
        }
    }

    /** Bilinear sample of a full-resolution luma plane, clamped at the edges. */
    private static int sample(byte[] p, int w, int h, float x, float y) {
        if (x < 0) x = 0; else if (x > w - 1) x = w - 1;
        if (y < 0) y = 0; else if (y > h - 1) y = h - 1;
        int x0 = (int) x, y0 = (int) y;
        int x1 = Math.min(w - 1, x0 + 1), y1 = Math.min(h - 1, y0 + 1);
        float fx = x - x0, fy = y - y0;
        int a00 = p[y0 * w + x0] & 255, a10 = p[y0 * w + x1] & 255;
        int a01 = p[y1 * w + x0] & 255, a11 = p[y1 * w + x1] & 255;
        float top = a00 + (a10 - a00) * fx;
        float bot = a01 + (a11 - a01) * fx;
        return (int) (top + (bot - top) * fy);
    }

    /** Bilinear sample inside a half-resolution plane that starts at offset base. */
    private static int samplePlane(byte[] p, int base, int w, int h, float x, float y, int len) {
        if (x < 0) x = 0; else if (x > w - 1) x = w - 1;
        if (y < 0) y = 0; else if (y > h - 1) y = h - 1;
        int x0 = (int) x, y0 = (int) y;
        int x1 = Math.min(w - 1, x0 + 1), y1 = Math.min(h - 1, y0 + 1);
        float fx = x - x0, fy = y - y0;
        int a00 = p[base + y0 * w + x0] & 255, a10 = p[base + y0 * w + x1] & 255;
        int a01 = p[base + y1 * w + x0] & 255, a11 = p[base + y1 * w + x1] & 255;
        float top = a00 + (a10 - a00) * fx;
        float bot = a01 + (a11 - a01) * fx;
        return (int) (top + (bot - top) * fy);
    }

    /**
     * One motion vector for the whole frame, found by block matching on an eighth-resolution copy.
     *
     * Camera video is mostly the whole scene moving together - a pan, or the shake of a hand - so a
     * single vector carries most of the motion at a fraction of the cost of a per-block field.
     * Returns {vx, vy} in full-resolution pixels.
     */
    public static int[] motion(byte[] a, byte[] b, int w, int h) {
        int dw = Math.max(8, w / 8), dh = Math.max(8, h / 8);
        byte[] da = new byte[dw * dh], db = new byte[dw * dh];
        for (int y = 0; y < dh; y++) {
            int sy = y * h / dh;
            for (int x = 0; x < dw; x++) {
                int sx = x * w / dw;
                long sum = 0; int n = 0;
                for (int dy = 0; dy < 8 && sy + dy < h; dy += 2) {
                    int o = (sy + dy) * w + sx;
                    for (int dx = 0; dx < 8 && sx + dx < w; dx += 2) { sum += a[o + dx] & 255; n++; }
                }
                int v = n > 0 ? (int) (sum / n) : 0;
                da[y * dw + x] = (byte) v;
                db[y * dw + x] = (byte) v;
            }
        }
        // second copy: b at the same grid
        for (int y = 0; y < dh; y++) {
            int sy = y * h / dh;
            for (int x = 0; x < dw; x++) {
                int sx = x * w / dw;
                long sum = 0; int n = 0;
                for (int dy = 0; dy < 8 && sy + dy < h; dy += 2) {
                    int o = (sy + dy) * w + sx;
                    for (int dx = 0; dx < 8 && sx + dx < w; dx += 2) { sum += b[o + dx] & 255; n++; }
                }
                db[y * dw + x] = (byte) (n > 0 ? (int) (sum / n) : 0);
            }
        }
        int range = 8;   // cells at eighth resolution: up to 64 full-resolution pixels
        long best = Long.MAX_VALUE;
        int bvx = 0, bvy = 0;
        for (int vy = -range; vy <= range; vy++) {
            for (int vx = -range; vx <= range; vx++) {
                long sad = 0; int n = 0;
                long cut = best == Long.MAX_VALUE ? Long.MAX_VALUE : best * 40 + 100000;
                outer:
                for (int y = 2; y < dh - 2; y += 2) {
                    int sy = y + vy;
                    if (sy < 0 || sy >= dh) continue;
                    for (int x = 2; x < dw - 2; x += 2) {
                        int sx = x + vx;
                        if (sx < 0 || sx >= dw) continue;
                        int d = (da[y * dw + x] & 255) - (db[sy * dw + sx] & 255);
                        sad += d < 0 ? -d : d;
                        n++;
                        if (sad > cut) break outer;   // cannot win, stop counting
                    }
                }
                if (n < 8) continue;
                long norm = sad * 1000 / n;
                if (norm < best) { best = norm; bvx = vx; bvy = vy; }
            }
        }
        return new int[]{bvx * w / dw, bvy * h / dh};
    }

    /** Copy a frame (used for the first and last output frames). */    public static void copy(byte[] sY, byte[] sU, byte[] sV, byte[] dY, byte[] dU, byte[] dV) {
        System.arraycopy(sY, 0, dY, 0, sY.length);
        System.arraycopy(sU, 0, dU, 0, sU.length);
        System.arraycopy(sV, 0, dV, 0, sV.length);
    }

    /**
     * Uniform presentation timestamps for the output clip: frame n is at n * step, so the
     * container has exactly one frame per 1/fps and no jitter.
     */
    public static long[] timeline(int count, long stepUs) {
        long[] ts = new long[Math.max(0, count)];
        for (int i = 0; i < ts.length; i++) ts[i] = i * stepUs;
        return ts;
    }

    /** Largest absolute deviation from the ideal grid, in microseconds. 0 = perfectly smooth. */
    public static long maxJitter(long[] pts, long stepUs) {
        long worst = 0;
        for (int i = 0; i < pts.length; i++) {
            long ideal = i * stepUs;
            long d = Math.abs(pts[i] - ideal);
            if (d > worst) worst = d;
        }
        return worst;
    }
}
