package app.losslesscaster.tv;

import android.net.Uri;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Reads from the paired device, or straight from the internet when it only sent an address. */
final class Sources implements DataSource.Factory {
    private final LinkServer link;
    private volatile Map<String, String> headers = Collections.emptyMap();
    private volatile String plain = "";

    Sources(LinkServer link) {
        this.link = link;
    }

    /** Headers go with every request for the stream, but not to the subtitle's address. */
    void use(Map<String, String> headers, String withoutHeaders) {
        this.headers = headers;
        this.plain = withoutHeaders;
    }

    @Override public DataSource createDataSource() {
        return new Routed();
    }

    private final class Routed implements DataSource {
        private final List<TransferListener> listeners = new ArrayList<>();
        private DataSource current;

        @Override public void addTransferListener(TransferListener l) {
            listeners.add(l);
        }

        @Override public long open(DataSpec spec) throws IOException {
            if (PipeDataSource.SCHEME.equals(spec.uri.getScheme())) {
                current = new PipeDataSource(link);
            } else {
                DefaultHttpDataSource.Factory f = new DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(true)
                        .setConnectTimeoutMs(15_000)
                        .setReadTimeoutMs(20_000);
                if (!spec.uri.toString().equals(plain)) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if ("user-agent".equalsIgnoreCase(e.getKey())) f.setUserAgent(e.getValue());
                    }
                    f.setDefaultRequestProperties(headers);
                }
                current = f.createDataSource();
            }
            for (TransferListener l : listeners) current.addTransferListener(l);
            return current.open(spec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            return current.read(buffer, offset, length);
        }

        @Override public Uri getUri() {
            return current == null ? null : current.getUri();
        }

        @Override public Map<String, List<String>> getResponseHeaders() {
            return current == null ? Collections.emptyMap() : current.getResponseHeaders();
        }

        @Override public void close() throws IOException {
            DataSource open = current;
            if (open != null) open.close();
        }
    }
}
