package app.losslesscaster.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads the chapters of a Matroska file, which the player leaves out, and finds the intro and the
 * credits among them. Follows MatroskaChapterParser and ChapterSkipIntervals of Nuvio.
 */
final class Chapters {
    /** Up to a number of bytes from a position; fewer at the end of the file. */
    interface Reader {
        byte[] read(long position, int length) throws IOException;
    }

    static final class Chapter {
        final long start;
        final String title;

        Chapter(long start, String title) {
            this.start = start;
            this.title = title;
        }
    }

    private static final long SEGMENT = 0x18538067L;
    private static final long SEEK_HEAD = 0x114D9B74L;
    private static final long CHAPTERS = 0x1043A770L;
    private static final long CLUSTER = 0x1F43B675L;
    private static final int HEAD_BYTES = 256 * 1024;
    private static final int MAX_BYTES = 1024 * 1024;

    private static final String SONG = "(\\s*[-:|(\"\\u2013\\u2014]\\s*.*)?";
    private static final Pattern POST = match("(post|mid|after)[\\s-]credits");
    private static final Pattern OPENING = match("^\\s*(op(ening)?)(\\s*(credits|theme))?\\s*\\d*" + SONG + "\\s*$");
    private static final Pattern ENDING = match("^\\s*(ed|ending)(\\s*(credits|theme))?\\s*\\d*" + SONG + "\\s*$");
    private static final Pattern CREDITS = match("^\\s*(end|closing)?\\s*credits\\s*$");
    private static final Pattern RECAP = match("^\\s*(recap|previously(\\s+on.*)?)\\s*$");
    private static final Pattern INTRO = match("^\\s*intro\\s*$");

    private Chapters() {}

    private static Pattern match(String s) {
        return Pattern.compile(s, Pattern.CASE_INSENSITIVE);
    }

    private static final class Element {
        long id;
        long data;
        long size; // -1 when unknown

        long end() {
            return data + size;
        }
    }

    static List<Chapter> read(Reader in) throws IOException {
        List<Chapter> none = new ArrayList<>();
        byte[] head = in.read(0, HEAD_BYTES);
        Element e = element(head, 0);
        for (int i = 0; e != null && e.id != SEGMENT; i++) {
            if (i > 8 || e.size < 0) return none;
            e = element(head, e.end());
        }
        if (e == null) return none;
        long base = e.data;
        long seekHead = -1;
        long chapters = -1;
        for (long at = base; at < head.length; ) {
            Element c = element(head, at);
            if (c == null || c.id == CLUSTER) break;
            if (c.id == SEEK_HEAD && seekHead < 0) seekHead = at;
            if (c.id == CHAPTERS) chapters = at;
            if (chapters >= 0 || c.size < 0) break;
            at = c.end();
        }
        if (chapters < 0) {
            if (seekHead < 0) return none;
            byte[] index = whole(in, head, seekHead);
            if (index == null) return none;
            for (Element seek : children(index, element(index, 0))) {
                if (seek.id != 0x4DBB) continue;
                long id = -1;
                long position = -1;
                for (Element c : children(index, seek)) {
                    if (c.id == 0x53AB) id = number(index, c);
                    if (c.id == 0x53AC) position = number(index, c);
                }
                if (id == CHAPTERS && position >= 0 && chapters < 0) chapters = base + position;
            }
            if (chapters < 0) return none;
        }
        byte[] bytes = whole(in, head, chapters);
        return bytes == null ? none : parse(bytes);
    }

    private static byte[] whole(Reader in, byte[] head, long at) throws IOException {
        Element e = element(head, at);
        long offset = at;
        if (e == null) {
            byte[] probe = in.read(at, 64);
            e = element(probe, 0);
            offset = 0;
        }
        if (e == null || e.size < 0) return null;
        long total = e.end() - offset;
        if (total <= 0 || total > MAX_BYTES) return null;
        if (at + total <= head.length) return java.util.Arrays.copyOfRange(head, (int) at, (int) (at + total));
        byte[] bytes = in.read(at, (int) total);
        return bytes.length == total ? bytes : null;
    }

    static List<Chapter> parse(byte[] b) {
        List<Chapter> found = new ArrayList<>();
        Element root = element(b, 0);
        if (root == null || root.id != CHAPTERS) return found;
        Element edition = null;
        boolean preferred = false;
        for (Element e : children(b, root)) {
            if (e.id != 0x45B9 || flag(b, e, 0x45BD, false)) continue;
            boolean isDefault = flag(b, e, 0x45DB, false);
            if (edition == null || isDefault && !preferred) {
                edition = e;
                preferred = isDefault;
            }
        }
        if (edition == null) return found;
        for (Element atom : children(b, edition)) {
            if (atom.id != 0xB6 || flag(b, atom, 0x98, false) || !flag(b, atom, 0x4598, true)) continue;
            long start = -1;
            String title = "";
            for (Element c : children(b, atom)) {
                if (c.id == 0x91) start = number(b, c) / 1_000_000;
                if (c.id != 0x80 || !title.isEmpty()) continue;
                for (Element d : children(b, c)) {
                    if (d.id == 0x85) {
                        title = new String(b, (int) d.data, (int) d.size, java.nio.charset.StandardCharsets.UTF_8)
                                .replace("\0", "").trim();
                    }
                }
            }
            if (start >= 0) found.add(new Chapter(start, title));
        }
        found.sort((x, y) -> Long.compare(x.start, y.start));
        return found;
    }

    /** The intro, recap and credits, as {@link Skips} reads them. Those in autoKinds are skipped unasked. */
    static List<Skips.Part> parts(List<Chapter> chapters, long duration, java.util.Set<String> autoKinds) {
        List<Skips.Part> parts = new ArrayList<>();
        if (chapters.size() < 2 || duration <= 0) return parts;
        boolean opening = false;
        for (Chapter c : chapters) opening |= OPENING.matcher(c.title).matches() && !POST.matcher(c.title).find();
        for (int i = 0; i < chapters.size(); i++) {
            Chapter c = chapters.get(i);
            long end = i + 1 < chapters.size() ? chapters.get(i + 1).start : duration;
            long most = 240_000;
            String kind;
            if (c.title.isEmpty() || POST.matcher(c.title).find()) {
                continue;
            } else if (OPENING.matcher(c.title).matches() || !opening && INTRO.matcher(c.title).matches()) {
                kind = "intro";
            } else if (ENDING.matcher(c.title).matches()) {
                kind = "outro";
            } else if (CREDITS.matcher(c.title).matches()) {
                kind = "outro";
                most = 900_000;
            } else if (RECAP.matcher(c.title).matches()) {
                kind = "recap";
            } else {
                continue;
            }
            if (end - c.start < 5_000 || end - c.start > most) continue;
            parts.add(new Skips.Part(c.start, end, end, kind, autoKinds.contains(kind)));
        }
        return parts;
    }

    private static Element element(byte[] b, long offset) {
        if (offset < 0 || offset >= b.length) return null;
        int at = (int) offset;
        int idLength = Integer.numberOfLeadingZeros(b[at] & 0xFF) - 23;
        if (idLength > 4 || at + idLength >= b.length) return null;
        Element e = new Element();
        for (int i = 0; i < idLength; i++) e.id = e.id << 8 | b[at + i] & 0xFF;
        at += idLength;
        int sizeLength = Integer.numberOfLeadingZeros(b[at] & 0xFF) - 23;
        if (sizeLength > 8 || at + sizeLength > b.length) return null;
        long size = b[at] & 0xFF >>> sizeLength;
        for (int i = 1; i < sizeLength; i++) size = size << 8 | b[at + i] & 0xFF;
        e.size = size == (1L << 7 * sizeLength) - 1 ? -1 : size;
        e.data = offset + idLength + sizeLength;
        return e;
    }

    private static List<Element> children(byte[] b, Element parent) {
        List<Element> list = new ArrayList<>();
        if (parent == null || parent.size < 0) return list;
        long end = Math.min(parent.end(), b.length);
        for (long at = parent.data; at < end; ) {
            Element c = element(b, at);
            if (c == null || c.size < 0 || c.end() > end || c.end() <= at) break;
            list.add(c);
            at = c.end();
        }
        return list;
    }

    private static long number(byte[] b, Element e) {
        long v = 0;
        for (int i = 0; i < e.size && i < 8; i++) v = v << 8 | b[(int) e.data + i] & 0xFF;
        return v;
    }

    private static boolean flag(byte[] b, Element parent, long id, boolean fallback) {
        for (Element c : children(b, parent)) {
            if (c.id == id) return number(b, c) != 0;
        }
        return fallback;
    }
}
