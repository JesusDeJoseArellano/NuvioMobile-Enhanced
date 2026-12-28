package app.losslesscaster.tv;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The parts of one video that are passed over by themselves, such as the intro. Each only once. */
final class Skips {
    static final class Part {
        final long start;
        final long end;
        final long target;
        final String kind;

        Part(long start, long end, long target, String kind) {
            this.start = start;
            this.end = end;
            this.target = target;
            this.kind = kind;
        }
    }

    private List<Part> parts = new ArrayList<>();
    private final Set<String> done = new HashSet<>();

    /** For a new video. */
    void reset(String text) {
        done.clear();
        update(text);
    }

    /** Rows of start_end_target_kind, in milliseconds. What was passed over already stays so. */
    void update(String text) {
        List<Part> found = new ArrayList<>();
        if (text != null && !text.isEmpty()) {
            for (String row : text.split("\\*")) {
                String[] p = row.split("_");
                try {
                    Part part = new Part(Long.parseLong(p[0]), Long.parseLong(p[1]), Long.parseLong(p[2]), p[3]);
                    if (part.end > part.start && part.target >= part.end) found.add(part);
                } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
                    // the others may be fine
                }
            }
        }
        parts = found;
    }

    /** What to pass over at this position, or null. */
    Part at(long position) {
        for (Part p : parts) {
            if (position >= p.start && position < p.end && done.add(p.kind)) return p;
        }
        return null;
    }

    /** Someone went there on purpose, so it is to be seen. */
    void visited(long position) {
        for (Part p : parts) {
            if (position >= p.start && position < p.end) done.add(p.kind);
        }
    }
}
