package app.losslesscaster.tv;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.Build;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.exoplayer.audio.AudioCapabilities;

/** Finds out what the TV, soundbar or receiver on the HDMI cable accepts. */
final class SoundCheck {
    private SoundCheck() {}

    /** Most uncompressed channels that reach the speakers as they are; 0 when unknown. */
    static int pcmChannels(Context c) {
        int wired = 0;
        Intent i = c.registerReceiver(null, new IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG));
        if (i != null && i.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1) {
            wired = i.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 0);
        }
        if (Build.VERSION.SDK_INT < 29) return wired;
        // The cable may allow 7.1 while the streaming device itself mixes down to stereo.
        int device = direct(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND) ? 8
                : direct(AudioFormat.CHANNEL_OUT_5POINT1) ? 6 : 2;
        return wired > 0 ? Math.min(wired, device) : device;
    }

    private static boolean direct(int channels) {
        try {
            AudioFormat format = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48000).setChannelMask(channels).build();
            android.media.AudioAttributes use = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build();
            return (Boolean) android.media.AudioTrack.class.getMethod("isDirectPlaybackSupported",
                    AudioFormat.class, android.media.AudioAttributes.class).invoke(null, format, use);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** Compressed surround formats the equipment decodes by itself. */
    static String formats(Context c) {
        AudioCapabilities caps = AudioCapabilities.getCapabilities(c, AudioAttributes.DEFAULT, null);
        StringBuilder b = new StringBuilder();
        add(b, caps, C.ENCODING_AC3, "ac3");
        add(b, caps, C.ENCODING_E_AC3, "eac3");
        add(b, caps, C.ENCODING_E_AC3_JOC, "atmos");
        add(b, caps, C.ENCODING_DOLBY_TRUEHD, "truehd");
        add(b, caps, C.ENCODING_DTS, "dts");
        add(b, caps, C.ENCODING_DTS_HD, "dtshd");
        return b.toString();
    }

    private static void add(StringBuilder b, AudioCapabilities caps, int encoding, String name) {
        if (caps.supportsEncoding(encoding)) b.append(b.length() > 0 ? "," : "").append(name);
    }
}
