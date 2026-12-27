package app.procam;

/**
 * Maps a box found in a frame grabbed from the preview onto the window.
 *
 * The preview lives in a full-window box. Inside it the TextureView is laid out at the drawn
 * shape and turned with View.setRotation, centred. A bitmap from TextureView.getBitmap() is the
 * view's own content at the view's own size and is NOT turned, so a point in it maps to the
 * window by: scale to view pixels, rotate about the view's centre, offset to the box centre, and
 * mirror if the preview box carries the selfie flip.
 *
 * Pure Java and no Android classes, so harness/QrTest.java can check every rotation on a desktop.
 */
public final class QrMap {

    private QrMap() {}

    /**
     * @param box the code's box in fractions (0..1) of the analysed frame, which has the view's aspect
     * @return left, top, right, bottom in window pixels (axis-aligned; rotation is a multiple of 90)
     */
    public static float[] toWindow(float left, float top, float right, float bottom,
                                   int viewW, int viewH, int rotDeg, boolean mirror,
                                   int boxW, int boxH) {
        if (viewW <= 0 || viewH <= 0 || boxW <= 0 || boxH <= 0) return new float[] {0, 0, 0, 0};
        float[] xs = {left * viewW, right * viewW, right * viewW, left * viewW};
        float[] ys = {top * viewH, top * viewH, bottom * viewH, bottom * viewH};
        double a = Math.toRadians(rotDeg);
        double cos = Math.cos(a), sin = Math.sin(a);
        float cx = viewW / 2f, cy = viewH / 2f;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            float dx = xs[i] - cx;
            float dy = ys[i] - cy;
            float rx = (float) (dx * cos - dy * sin);
            float ry = (float) (dx * sin + dy * cos);
            float wx = boxW / 2f + rx;
            float wy = boxH / 2f + ry;
            if (mirror) wx = boxW - wx;
            minX = Math.min(minX, wx); maxX = Math.max(maxX, wx);
            minY = Math.min(minY, wy); maxY = Math.max(maxY, wy);
        }
        return new float[] {
                Math.max(0f, minX), Math.max(0f, minY),
                Math.min(boxW, maxX), Math.min(boxH, maxY)};
    }
}
