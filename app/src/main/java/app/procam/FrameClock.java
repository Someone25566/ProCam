package app.procam;

/**
 * The timestamp grid for generated video.
 *
 * Lives on its own so it can be tested without a device, because this is the part that was wrong
 * twice: the output used to inherit the source's first timestamp, and the step used to be an
 * accumulated 1_000_000/fps which truncates and slowly runs fast against its own declared rate.
 * Frame n is at exactly n * 1_000_000 / fps, the first frame is at zero, and a frame is only
 * emitted once its time has actually been reached.
 */
public final class FrameClock {
    private final int fps;
    private long index;

    public FrameClock(int fps) {
        if (fps <= 0) throw new IllegalArgumentException("fps must be positive");
        this.fps = fps;
    }

    public int fps() { return fps; }

    /** Time of frame i, in microseconds, from the start of the clip. */
    public long gridTime(long i) { return i * 1_000_000L / fps; }

    public void reset() { index = 0; }

    public long emitted() { return index; }

    /**
     * The next grid time that falls strictly before the given source time, or -1 when the source has
     * not reached it yet. Every call that returns a time advances the grid by one frame.
     */
    public long nextBefore(long limitUs) {
        long t = gridTime(index);
        if (t >= limitUs) return -1;
        index++;
        return t;
    }

    /** The next grid time regardless of the source, for the first and the closing frames. */
    public long next() {
        long t = gridTime(index);
        index++;
        return t;
    }

    /** How many frames a clip of this length holds. */
    public long framesFor(long durationUs) {
        if (durationUs <= 0) return 0;
        return durationUs * fps / 1_000_000L + 1;
    }
}
