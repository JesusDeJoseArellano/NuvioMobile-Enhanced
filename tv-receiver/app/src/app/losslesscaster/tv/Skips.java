package app.losslesscaster.tv;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The parts of one video that can be passed over, such as the intro. By itself each goes only once. */
final class Skips {
    static final class Part {
        final long start;
        final long end;
        final long target;
        final String kind;
        final boolean auto;

        Part(long start, long end, long target, String kind, boolean auto) {
            this.start = start;
            this.end = end;
            this.target = target;
            this.kind = kind;
            this.auto = auto;
        }

        boolean holds(long position) {
            return position >= start && position < end;
        }

        String label() {
            switch (kind) {
                case "intro": return "Skip intro";
                case "recap": return "Skip recap";
                default: return "Skip credits";
            }
        }
    }

    private List<Part> sent = new ArrayList<>();
    private List<Part> chapters = new ArrayList<>();
    private List<Part> parts = new ArrayList<>();
    private final Set<String> done = new HashSet<>();

    /** For a new video. */
    void reset(String text) {
        done.clear();
        chapters = new ArrayList<>();
        update(text);
    }

    /** Rows of start_end_target_kind_auto, in milliseconds. What was passed over already stays so. */
    void update(String text) {
        List<Part> found = new ArrayList<>();
        if (text != null && !text.isEmpty()) {
            for (String row : text.split("\\*")) {
                String[] p = row.split("_");
                try {
                    Part part = new Part(Long.parseLong(p[0]), Long.parseLong(p[1]), Long.parseLong(p[2]), p[3],
                            p.length < 5 || "1".equals(p[4]));
                    if (part.end > part.start && part.target >= part.end) found.add(part);
                } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
                    // the others may be fine
                }
            }
        }
        sent = found;
        merge();
    }

    /** What the file itself says is exact for this very cut, so it goes first. */
    void useChapters(List<Part> found) {
        chapters = found;
        merge();
    }

    private void merge() {
        List<Part> all = new ArrayList<>(chapters);
        for (Part s : sent) {
            boolean known = false;
            for (Part c : chapters) known |= c.kind.equals(s.kind);
            if (!known) all.add(s);
        }
        parts = all;
    }

    /** What to pass over by itself at this position, or null. */
    Part at(long position) {
        for (Part p : parts) {
            if (p.auto && p.holds(position) && done.add(p.kind + p.start)) return p;
        }
        return null;
    }

    /** The part that a button could skip at this position, or null. */
    Part offer(long position) {
        for (Part p : parts) {
            if (p.holds(position) && p.end - position > 1500) return p;
        }
        return null;
    }

    /** Someone went there on purpose, so it is to be seen. */
    void visited(long position) {
        for (Part p : parts) {
            if (p.holds(position)) done.add(p.kind + p.start);
        }
    }
}
