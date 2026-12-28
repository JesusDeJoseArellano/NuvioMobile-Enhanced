package app.losslesscaster.tv;

import android.content.Context;
import android.os.Looper;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ForwardingRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.text.TextOutput;
import java.util.ArrayList;

/** The standard renderers, except that subtitles can run earlier or later than the picture. */
final class SubtitleClock extends DefaultRenderersFactory {
    /** Positive means later. Written on the main thread, read on the playback thread. */
    volatile long delayUs;

    /** For a subtitle file that was made for another cut of the video, or null. */
    volatile Timing timing;

    SubtitleClock(Context context) {
        super(context);
    }

    @Override protected void buildTextRenderers(Context context, TextOutput output, Looper looper,
            int extensionMode, ArrayList<Renderer> out) {
        int first = out.size();
        super.buildTextRenderers(context, output, looper, extensionMode, out);
        for (int i = first; i < out.size(); i++) {
            out.set(i, new ForwardingRenderer(out.get(i)) {
                private long offsetUs; // the player's clock doesn't start at zero

                @Override public void enable(RendererConfiguration configuration, Format[] formats,
                        SampleStream stream, long positionUs, boolean joining, boolean mayRenderStart,
                        long startPositionUs, long offsetUs, MediaSource.MediaPeriodId id)
                        throws ExoPlaybackException {
                    this.offsetUs = offsetUs;
                    super.enable(configuration, formats, stream, positionUs, joining, mayRenderStart,
                            startPositionUs, offsetUs, id);
                }

                @Override public void replaceStream(Format[] formats, SampleStream stream,
                        long startPositionUs, long offsetUs, MediaSource.MediaPeriodId id)
                        throws ExoPlaybackException {
                    this.offsetUs = offsetUs;
                    super.replaceStream(formats, stream, startPositionUs, offsetUs, id);
                }

                @Override public void render(long positionUs, long realtimeUs)
                        throws ExoPlaybackException {
                    long at = positionUs - delayUs;
                    Timing t = timing;
                    if (t != null) at = t.fileUs(at - offsetUs) + offsetUs;
                    super.render(at, realtimeUs);
                }
            });
        }
    }
}
