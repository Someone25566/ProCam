package app.procam;

/**
 * Preview fit maths, pure Java so it can be tested on a desktop and the same numbers used on the
 * phone. Produces an Android-style 3x3 affine matrix (values in the order Matrix.setValues takes)
 * that maps the camera buffer, which arrives in sensor orientation, onto the preview view:
 *
 *   1. move the buffer centre to the origin,
 *   2. rotate by the sensor-to-display angle, so the image is upright for how the phone is held,
 *   3. mirror for the front camera (preview only - the saved file is not mirrored),
 *   4. scale by ONE factor, the larger of (view/rotated), so the image covers the view,
 *   5. move the result to the view centre.
 *
 * Step 4 is the point: a single factor means the aspect ratio is preserved and the result is a
 * centre crop. Scaling x and y by different factors is what smears the image.
 */
public final class PreviewFit {

    /**
     * @param bufW buffer width (sensor orientation, usually landscape)
     * @param bufH buffer height
     * @param viewW preview view width in pixels
     * @param viewH preview view height in pixels
     * @param rot  degrees to rotate the buffer so it is upright (sensor - display for the back
     *             camera, sensor + display for the front)
     * @param mirror true for the front camera preview
     * @return 9 values in Android Matrix.setValues order
     */
    public static float[] matrix(int bufW, int bufH, int viewW, int viewH, int rot, boolean mirror) {
        float bw = bufW, bh = bufH, vw = viewW, vh = viewH;
        boolean quarter = (rot % 180) != 0;
        float rw = quarter ? bh : bw;
        float rh = quarter ? bw : bh;
        float scale = Math.max(vw / rw, vh / rh);

        // compose T(-c) then R then M then S then T(+viewCentre) on 3x3 affine matrices
        float[] m = identity();
        m = multiply(translate(-bw / 2f, -bh / 2f), m);
        m = multiply(rotate(rot), m);
        if (mirror) m = multiply(scale(-1f, 1f), m);
        m = multiply(scale(scale, scale), m);
        m = multiply(translate(vw / 2f, vh / 2f), m);
        return m;
    }

    /**
     * Whether the drawn image is already portrait, and what angle, if any, this app still has to
     * add.
     *
     * Measured on his device: the buffer is 1920x1440 but the picture is upright with no rotation
     * applied by the app (rot 0, applied 0). That means the surface texture transform TextureView
     * applies has already turned the buffer, so the shape that reaches the screen is the buffer's
     * dimensions swapped, not the buffer's own shape. The angle the app adds must therefore be
     * worked out from the DRAWN shape against the window, never from the sensor orientation.
     *
     * surfaceQuarter: whether the surface transform includes a quarter turn (read from the
     * transform matrix). Returns the extra rotation this app must apply: 0 when the drawn shape
     * already has the window's orientation, otherwise a quarter turn.
     */
    public static int requiredViewRotation(boolean surfaceQuarter, int bufW, int bufH, int viewW, int viewH) {
        int dw = surfaceQuarter ? bufH : bufW;
        int dh = surfaceQuarter ? bufW : bufH;
        boolean drawnPortrait = dh > dw;
        boolean windowPortrait = viewH > viewW;
        if (drawnPortrait == windowPortrait) return 0;
        return 90;
    }

    /** The drawn size of the preview: the buffer's shape after the surface transform. */
    public static int[] drawnSize(boolean surfaceQuarter, int bufW, int bufH) {
        return surfaceQuarter ? new int[]{bufH, bufW} : new int[]{bufW, bufH};
    }

    /**
     * The rectangle the preview is shown in, inside the window.
     *
     * mode: 0 = fit the whole image (letterboxed - the default, never crops), 1 = 4:3,
     * 2 = 16:9, 3 = 1:1, 4 = fill the window (centre crop). Fixed shapes are the largest rectangle
     * of that shape that fits, centred, and follow the window's orientation. The preview is laid
     * out to cover the frame, so a fixed shape that does not match the source crops; nothing is
     * ever scaled unevenly.
     */
    public static float[] frameSize(int viewW, int viewH, int mode, int drawnW, int drawnH) {
        if (mode == 4) return new float[]{viewW, viewH};
        boolean portrait = viewH > viewW;
        float ar;
        if (mode == 1) ar = portrait ? 3f / 4f : 4f / 3f;
        else if (mode == 2) ar = portrait ? 9f / 16f : 16f / 9f;
        else if (mode == 3) ar = 1f;
        else ar = (float) drawnW / Math.max(1, drawnH);
        float w = viewW, h = viewW / ar;
        if (h > viewH) { h = viewH; w = viewH * ar; }
        return new float[]{w, h};
    }

    /**
     * Layout size and rotation for the preview view.
     *
     * Instead of a texture transform (whose coordinate space cost us three builds), the preview
     * view is laid out at the buffer's own aspect ratio and then rotated as a view. View rotation
     * is unambiguous: View.setRotation(d) turns the view d degrees clockwise about its centre, and
     * the view's bounds are in plain pixels. Because the view's size is the buffer's aspect, the
     * buffer is never stretched, and because the rotation happens about the centre of a centred
     * view, the result stays centred.
     *
     * @return {widthPx, heightPx, scale} for the unrotated view
     */
    public static float[] layoutSize(int bufW, int bufH, int viewW, int viewH, int rot) {
        boolean quarter = (rot % 180) != 0;
        // after rotation the view's footprint is (h,w); it has to cover the window
        float scale = quarter
                ? Math.max((float) viewW / bufH, (float) viewH / bufW)
                : Math.max((float) viewW / bufW, (float) viewH / bufH);
        return new float[]{bufW * scale, bufH * scale, scale};
    }

    /**
     * Matrix for TextureView.setTransform. Kept for reference and for the tests; the app no longer
     * uses it (see layoutSize for why).
     *
     * TextureView sizes its layer to the view (TextureView.prepare(getWidth(), getHeight())) and
     * then applies this matrix to that layer, so the matrix lives in VIEW coordinates: the buffer
     * has already been stretched to the view rect before it is applied. Passing a buffer-space
     * matrix here (the previous version) rotates and scales the already-stretched content, which
     * is why the image looked landscape and smeared while the numbers looked right.
     *
     * Construction, the same shape as the Camera2 sample but generalised to any rotation:
     *   1. setRectToRect(viewRect, bufferRect, FILL): show the buffer at 1:1 pixels instead of
     *      stretched, anchored at the origin,
     *   2. scale by ONE factor about the view centre so it covers,
     *   3. rotate about the view centre so it is upright.
     */
    public static float[] layerMatrix(int bufW, int bufH, int viewW, int viewH, int rot, boolean mirror) {
        float bw = bufW, bh = bufH, vw = viewW, vh = viewH;
        boolean quarter = (rot % 180) != 0;
        float rw = quarter ? bh : bw;
        float rh = quarter ? bw : bh;
        float scale = Math.max(vw / rw, vh / rh);
        float cx = vw / 2f, cy = vh / 2f;

        float[] m = scale(bw / vw, bh / vh);                       // view rect -> buffer rect (1:1 pixels)
        if (mirror) m = multiply(about(cx, cy, scale(-1f, 1f)), m);
        m = multiply(about(cx, cy, scale(scale, scale)), m);        // uniform cover
        m = multiply(about(cx, cy, rotate(rot)), m);                // upright
        return m;
    }

    /** Conjugates t by a translation to (cx, cy), i.e. apply t about that point. */
    private static float[] about(float cx, float cy, float[] t) {
        return multiply(multiply(translate(cx, cy), t), translate(-cx, -cy));
    }

    /** Inverse of a 3x3 affine, for reasoning about what a view pixel samples. */
    public static float[] invert(float[] m) {
        float a = m[0], b = m[1], tx = m[2], c = m[3], d = m[4], ty = m[5];
        float det = a * d - b * c;
        if (Math.abs(det) < 1e-9f) return identity();
        float id = 1f / det;
        float ia = d * id, ib = -b * id, ic = -c * id, idd = a * id;
        return new float[]{ia, ib, -(ia * tx + ib * ty), ic, idd, -(ic * tx + idd * ty), 0, 0, 1};
    }

    /** Where the four buffer corners land in the view. Useful for checking coverage. */
    public static float[] corners(float[] m, int bufW, int bufH) {
        float[][] pts = {{0, 0}, {bufW, 0}, {0, bufH}, {bufW, bufH}};
        float[] out = new float[8];
        for (int i = 0; i < 4; i++) {
            float x = pts[i][0], y = pts[i][1];
            out[i * 2] = m[0] * x + m[1] * y + m[2];
            out[i * 2 + 1] = m[3] * x + m[4] * y + m[5];
        }
        return out;
    }

    /** Uniform scale factor actually applied (|a| and |d| must be equal for no stretch). */
    public static float scaleX(float[] m) { return (float) Math.hypot(m[0], m[3]); }
    public static float scaleY(float[] m) { return (float) Math.hypot(m[1], m[4]); }

    // ---- 3x3 helpers, row-major [a b tx; c d ty; 0 0 1] flattened as Android expects

    private static float[] identity() { return new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}; }

    private static float[] translate(float dx, float dy) { return new float[]{1, 0, dx, 0, 1, dy, 0, 0, 1}; }

    private static float[] scale(float sx, float sy) { return new float[]{sx, 0, 0, 0, sy, 0, 0, 0, 1}; }

    private static float[] rotate(float deg) {
        double r = Math.toRadians(deg);
        float c = (float) Math.cos(r), s = (float) Math.sin(r);
        return new float[]{c, -s, 0, s, c, 0, 0, 0, 1};
    }

    /** a * b (a applied after b). */
    private static float[] multiply(float[] a, float[] b) {
        float[] o = new float[9];
        for (int r = 0; r < 3; r++)
            for (int c = 0; c < 3; c++)
                o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
        return o;
    }
}
