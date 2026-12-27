package app.procam;

/**
 * What to answer the app that asked for a photo.
 *
 * The two shapes are not interchangeable: a caller that passed an output URI wants RESULT_OK and
 * its file, a caller that passed nothing wants a small bitmap in the result, and a capture that
 * failed must not leave the caller waiting. Kept here, free of Android types, so the decision table
 * can be tested.
 */
public final class CaptureAnswer {
    public enum Kind { URI, THUMBNAIL, CANCEL }

    private CaptureAnswer() {}

    public static Kind decide(boolean hasOutputUri, boolean saved, boolean thumbnailOk) {
        if (!saved) return Kind.CANCEL;
        if (hasOutputUri) return Kind.URI;
        return thumbnailOk ? Kind.THUMBNAIL : Kind.CANCEL;
    }

    /** A caller that named its own destination gets the camera's own bytes, not a retouch. */
    public static boolean shouldProcess(boolean hasOutputUri) {
        return !hasOutputUri;
    }
}
