package app.losslesscaster.tv;

import android.content.Context;
import android.os.Looper;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ForwardingRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.text.TextOutput;
import java.util.ArrayList;

/** The standard renderers, except that subtitles can run earlier or later than the picture. */
final class SubtitleClock extends DefaultRenderersFactory {
    /** Positive means later. Written on the main thread, read on the playback thread. */
    volatile long delayUs;

    SubtitleClock(Context context) {
        super(context);
    }

    @Override protected void buildTextRenderers(Context context, TextOutput output, Looper looper,
            int extensionMode, ArrayList<Renderer> out) {
        int first = out.size();
        super.buildTextRenderers(context, output, looper, extensionMode, out);
        for (int i = first; i < out.size(); i++) {
            out.set(i, new ForwardingRenderer(out.get(i)) {
                @Override public void render(long positionUs, long realtimeUs)
                        throws ExoPlaybackException {
                    super.render(positionUs - delayUs, realtimeUs);
                }
            });
        }
    }
}
