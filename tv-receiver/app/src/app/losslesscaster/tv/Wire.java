package app.losslesscaster.tv;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;

/** One message is one line of URL-encoded key=value pairs. */
final class Wire {
    static final int MAX_LINE = 16384;

    private Wire() {}

    static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static byte[] encode(Map<String, String> m) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                    .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return b.append('\n').toString().getBytes("UTF-8");
    }

    static Map<String, String> decode(String line) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            for (String part : line.split("&")) {
                int i = part.indexOf('=');
                if (i > 0) {
                    m.put(URLDecoder.decode(part.substring(0, i), "UTF-8"),
                            URLDecoder.decode(part.substring(i + 1), "UTF-8"));
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed message", e);
        }
        return m;
    }

    /** Reads byte by byte so that nothing after the newline is swallowed. */
    static String readLine(InputStream in) throws IOException {
        return readLine(in, MAX_LINE);
    }

    static String readLine(InputStream in, int max) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new IOException("Connection closed");
            if (b.length() >= max) throw new IOException("Message too long");
            b.append((char) c);
        }
        return b.toString();
    }
}
