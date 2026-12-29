package app.losslesscaster.tv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ForwardingRenderer;
import androidx.media3.exoplayer.NoSampleRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import io.github.peerless2012.ass.media.AssHandler;
import java.util.ArrayList;
import java.util.Arrays;

/** The standard renderers, except that subtitles can run earlier or later than the picture. */
final class SubtitleClock extends DefaultRenderersFactory {
    /** Positive means later. Written on the main thread, read on the playback thread. */
    volatile long delayUs;

    /** For a subtitle file that was made for another cut of the video, or null. */
    volatile Timing timing;

    /** Where the player's clock starts for the first video, which is always the only one here. */
    private static final long CLOCK_START_US = 1_000_000_000_000L;
    private final AssHandler styled;

    /** styled draws subtitles with their own fonts and positions; null leaves that out. */
    SubtitleClock(Context context, AssHandler styled) {
        super(context);
        this.styled = styled;
    }

    private long fileUs(long videoUs) {
        long at = videoUs - delayUs;
        Timing t = timing;
        return t == null ? at : t.fileUs(at);
    }

    @Override public Renderer[] createRenderers(Handler handler, VideoRendererEventListener video,
            AudioRendererEventListener audio, TextOutput text, MetadataOutput metadata) {
        Renderer[] all = super.createRenderers(handler, video, audio, text, metadata);
        if (styled == null) return all;
        all = Arrays.copyOf(all, all.length + 1);
        all[all.length - 1] = new NoSampleRenderer() {
            @Override public String getName() {
                return "StyledSubtitles";
            }

            @Override public void render(long positionUs, long realtimeUs) {
                styled.setVideoTime(Math.max(0, fileUs(positionUs - CLOCK_START_US)));
            }
        };
        return all;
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
                    super.render(fileUs(positionUs - offsetUs) + offsetUs, realtimeUs);
                }
            });
        }
    }
}
