package app.losslesscaster.tv;

/**
 * Lines a subtitle file up with the picture. Each row says which moment of the file belongs to a
 * moment of the video, and how fast the file runs from there.
 */
final class Timing {
    private final long[] video;
    private final long[] file;
    private final double[] rate;

    private Timing(int rows) {
        video = new long[rows];
        file = new long[rows];
        rate = new double[rows];
    }

    /** Rows of video_file_rate, the times in milliseconds and the rate in millionths. Null for none. */
    static Timing parse(String text) {
        if (text == null || text.isEmpty()) return null;
        String[] rows = text.split("\\*");
        Timing t = new Timing(rows.length);
        try {
            for (int i = 0; i < rows.length; i++) {
                String[] parts = rows[i].split("_");
                t.video[i] = Long.parseLong(parts[0]) * 1000;
                t.file[i] = Long.parseLong(parts[1]) * 1000;
                t.rate[i] = Long.parseLong(parts[2]) / 1e6;
            }
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            return null; // the original timing is better than a wrong one
        }
        return t;
    }

    /** The moment of the file, in microseconds, that belongs to a moment of the video. */
    long fileUs(long videoUs) {
        int low = 0;
        int high = video.length - 1;
        while (low < high) {
            int middle = (low + high + 1) >>> 1;
            if (video[middle] <= videoUs) low = middle;
            else high = middle - 1;
        }
        long at = file[low] + Math.round((videoUs - video[low]) * rate[low]);
        // The next line waits for its own moment.
        if (low + 1 < video.length) at = Math.min(at, Math.max(file[low], file[low + 1] - 1));
        return at;
    }
}
