package app.losslesscaster.tv;

import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.Player;

/**
 * What the on-screen controls see. A file being repackaged or converted arrives as a stream with
 * no length that starts partway in, so this shows its true times and hands seeking to the PC.
 */
final class PcPlayer extends ForwardingPlayer {
    interface Remote {
        void seek(long ms);
        void skip(boolean forward);
    }

    private static final long SETTLE_MS = 600; // several quick presses become one jump
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Remote remote;
    private final Runnable flush = this::flush;
    private boolean live;
    private long offset;
    private long duration;
    private long target = C.TIME_UNSET;
    private boolean asked;
    private boolean hasNext;
    private boolean hasPrevious;

    PcPlayer(Player player, Remote remote) {
        super(player);
        this.remote = remote;
    }

    void configure(boolean live, long offset, long duration, boolean hasPrevious, boolean hasNext) {
        handler.removeCallbacks(flush);
        target = C.TIME_UNSET;
        asked = false;
        this.live = live;
        this.offset = offset;
        this.duration = duration;
        this.hasPrevious = hasPrevious;
        this.hasNext = hasNext;
    }

    /** Shows or hides the Next button without touching the rest. */
    void setNext(boolean available) {
        hasNext = available;
    }

    void cancel() {
        handler.removeCallbacks(flush);
    }

    private void flush() {
        if (target != C.TIME_UNSET && !asked) {
            asked = true;
            remote.seek(target);
        }
    }

    private void go(long ms) {
        ms = Math.max(0, ms);
        long d = getDuration();
        if (d != C.TIME_UNSET && d > 0) ms = Math.min(ms, Math.max(0, d - 1000));
        if (!live) {
            super.seekTo(ms);
            return;
        }
        target = ms;
        asked = false;
        handler.removeCallbacks(flush);
        handler.postDelayed(flush, SETTLE_MS);
    }

    @Override public void seekTo(long ms) {
        go(ms);
    }

    @Override public void seekTo(int index, long ms) {
        go(ms == C.TIME_UNSET ? 0 : ms);
    }

    @Override public void seekToDefaultPosition() {
        go(0);
    }

    @Override public void seekBack() {
        go(getCurrentPosition() - getSeekBackIncrement());
    }

    @Override public void seekForward() {
        go(getCurrentPosition() + getSeekForwardIncrement());
    }

    @Override public void seekToNext() {
        remote.skip(true);
    }

    @Override public void seekToNextMediaItem() {
        remote.skip(true);
    }

    @Override public void seekToPrevious() {
        if (getCurrentPosition() > 5000 || !hasPrevious) go(0);
        else remote.skip(false);
    }

    @Override public void seekToPreviousMediaItem() {
        remote.skip(false);
    }

    @Override public long getDuration() {
        return live ? (duration > 0 ? duration : C.TIME_UNSET) : super.getDuration();
    }

    @Override public long getContentDuration() {
        return live ? getDuration() : super.getContentDuration();
    }

    @Override public long getCurrentPosition() {
        if (target != C.TIME_UNSET) return target;
        return live ? offset + super.getCurrentPosition() : super.getCurrentPosition();
    }

    @Override public long getContentPosition() {
        return live ? getCurrentPosition() : super.getContentPosition();
    }

    @Override public long getBufferedPosition() {
        return live ? offset + super.getBufferedPosition() : super.getBufferedPosition();
    }

    @Override public long getContentBufferedPosition() {
        return live ? getBufferedPosition() : super.getContentBufferedPosition();
    }

    @Override public boolean isCurrentMediaItemSeekable() {
        return live || super.isCurrentMediaItemSeekable();
    }

    @Override public boolean isCurrentMediaItemLive() {
        return !live && super.isCurrentMediaItemLive();
    }

    @Override public boolean isCurrentMediaItemDynamic() {
        return !live && super.isCurrentMediaItemDynamic();
    }

    @Override public Player.Commands getAvailableCommands() {
        Player.Commands.Builder b = super.getAvailableCommands().buildUpon()
                .add(COMMAND_SEEK_TO_PREVIOUS)
                .addIf(COMMAND_SEEK_TO_NEXT, hasNext)
                .removeIf(COMMAND_SEEK_TO_NEXT, !hasNext);
        if (live) {
            // Without a timeline the controls fall back to getContentDuration(), which we supply.
            b.remove(COMMAND_GET_TIMELINE)
                    .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_DEFAULT_POSITION)
                    .add(COMMAND_SEEK_BACK)
                    .add(COMMAND_SEEK_FORWARD);
        }
        return b.build();
    }

    @Override public boolean isCommandAvailable(int command) {
        return getAvailableCommands().contains(command);
    }
}
