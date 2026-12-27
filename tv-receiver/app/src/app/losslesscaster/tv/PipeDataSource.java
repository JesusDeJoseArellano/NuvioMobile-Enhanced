package app.losslesscaster.tv;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import java.io.EOFException;
import java.io.IOException;

/** Lets the player read a file on the PC through the connections the PC opened. */
final class PipeDataSource extends BaseDataSource {
    static final String SCHEME = "pcfile";
    private final LinkServer link;
    private LinkServer.Pipe pipe;
    private Uri uri;
    private long left;
    private boolean opened;

    PipeDataSource(LinkServer link) {
        super(/* isNetwork= */ true);
        this.link = link;
    }

    @Override public long open(DataSpec spec) throws IOException {
        uri = spec.uri;
        transferInitializing(spec);
        try {
            pipe = link.open(spec.uri.getPath(), spec.position);
        } catch (IOException e) {
            throw new DataSourceException(e,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED);
        }
        if (pipe.size >= 0) {
            left = pipe.size - spec.position;
            if (left < 0) {
                throw new DataSourceException(
                        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
            }
            if (spec.length != C.LENGTH_UNSET) left = Math.min(left, spec.length);
        } else {
            if (spec.position != 0) {
                throw new DataSourceException(
                        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
            }
            left = spec.length;
        }
        opened = true;
        transferStarted(spec);
        return left;
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (left == 0) return C.RESULT_END_OF_INPUT;
        if (left != C.LENGTH_UNSET) length = (int) Math.min(length, left);
        int n;
        try {
            n = pipe.in.read(buffer, offset, length);
        } catch (IOException e) {
            throw new DataSourceException(e,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED);
        }
        if (n < 0) {
            if (left != C.LENGTH_UNSET) {
                throw new DataSourceException(new EOFException(),
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED);
            }
            return C.RESULT_END_OF_INPUT;
        }
        if (left != C.LENGTH_UNSET) left -= n;
        bytesTransferred(n);
        return n;
    }

    @Override public Uri getUri() {
        return uri;
    }

    @Override public void close() {
        uri = null;
        if (pipe != null) {
            pipe.close();
            pipe = null;
        }
        if (opened) {
            opened = false;
            transferEnded();
        }
    }
}
