package app.losslesscaster.tv;

/** Works out the frame rate from the times of the frames shown, because many files don't state it. */
final class RateMeter {
    private static final float[] KNOWN = {23.976f, 24, 25, 29.97f, 30, 47.952f, 48, 50, 59.94f, 60, 100, 119.88f, 120};
    private static final int FRAMES = 72; // enough to tell 23.976 from 24 when times are whole milliseconds

    private final long[] times = new long[FRAMES];
    private int count;
    private boolean done;

    void reset() {
        count = 0;
        done = false;
    }

    /** The frame rate once it is certain, otherwise 0. Reports it once. */
    float add(long timeUs) {
        if (done) return 0;
        if (count > 0 && (timeUs <= times[count - 1] || timeUs - times[count - 1] > 500_000)) count = 0; // a jump
        times[count++] = timeUs;
        if (count < FRAMES) return 0;
        float rate = measure();
        count = 0;
        done = rate > 0;
        return rate;
    }

    private float measure() {
        long shortest = Long.MAX_VALUE;
        for (int i = 1; i < FRAMES; i++) shortest = Math.min(shortest, times[i] - times[i - 1]);
        if (shortest < 5_000) return 0;
        // A missed frame leaves a gap that counts as two.
        long steps = 0;
        for (int i = 1; i < FRAMES; i++) steps += Math.round((times[i] - times[i - 1]) / (double) shortest);
        double step = (double) (times[FRAMES - 1] - times[0]) / steps;
        double rate = 1e6 / step;
        float best = 0;
        for (float known : KNOWN) {
            if (Math.abs(known - rate) < Math.abs(best - rate)) best = known;
        }
        return Math.abs(best - rate) / best < 0.004 ? best : 0;
    }
}
