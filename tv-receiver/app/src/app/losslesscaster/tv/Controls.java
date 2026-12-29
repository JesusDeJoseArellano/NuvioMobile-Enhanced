package app.losslesscaster.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.KeyEvent;
import android.view.View;
import java.util.ArrayList;
import java.util.List;

/** The bar over the video: title, times, seek bar and named buttons, all for a TV remote. */
final class Controls extends View {
    interface Host {
        long position();
        long duration(); // 0 when unknown
        long buffered();
        boolean playing();
        void seekBy(long ms);
        void togglePlay();
        void press(String button);
    }

    private static final long SHOWN_MS = 5000;
    private static final int ACCENT = 0xFFFFB454;

    private final Host host;
    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Runnable tick = this::tick;
    private String title = "";
    private List<String> buttons = new ArrayList<>();
    private int focus = -1; // -1 is the seek bar
    private long hideAt;
    private LinearGradient shade;

    Controls(Context c, Host host) {
        super(c);
        this.host = host;
        density = c.getResources().getDisplayMetrics().density;
        setVisibility(GONE);
    }

    void setTitle(String title) {
        this.title = title == null ? "" : title;
    }

    boolean shown() {
        return getVisibility() == VISIBLE;
    }

    /** The names of the buttons. The one in focus keeps it. */
    void setButtons(List<String> names) {
        if (names.equals(buttons)) return;
        String old = focus >= 0 && focus < buttons.size() ? buttons.get(focus) : null;
        buttons = names;
        if (old != null) focus = Math.max(names.indexOf(old), 0);
        invalidate();
    }

    void show(boolean onButtons) {
        if (!shown()) focus = onButtons ? 0 : -1;
        setVisibility(VISIBLE);
        hideAt = System.currentTimeMillis() + SHOWN_MS;
        removeCallbacks(tick);
        tick();
    }

    void hide() {
        removeCallbacks(tick);
        setVisibility(GONE);
    }

    private void tick() {
        if (!shown()) return;
        if (host.playing() && System.currentTimeMillis() > hideAt) {
            hide();
            return;
        }
        invalidate();
        postDelayed(tick, 250);
    }

    /** A key while the bar is shown. False for keys that mean nothing here. */
    boolean key(int code, int repeat) {
        long step = repeat > 5 ? 30_000 : 10_000;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (focus < 0) host.seekBy(-step);
                else focus = Math.max(0, focus - 1);
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (focus < 0) host.seekBy(step);
                else focus = Math.min(buttons.size() - 1, focus + 1);
                break;
            case KeyEvent.KEYCODE_DPAD_UP: focus = -1; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (focus < 0 && !buttons.isEmpty()) focus = 0; break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (repeat > 0) break;
                if (focus < 0 || focus >= buttons.size()) host.togglePlay();
                else host.press(buttons.get(focus));
                break;
            default: return false;
        }
        if (shown()) show(false);
        return true;
    }

    static String clock(long ms) {
        long s = Math.max(0, ms) / 1000;
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format("%d:%02d", s / 60, s % 60);
    }

    private float dp(float v) {
        return v * density;
    }

    private void text(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        paint.setTextSize(dp(size));
        paint.setColor(color);
        paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        c.drawText(s, x, y, paint);
    }

    private String fit(String s, float width) {
        if (paint.measureText(s) <= width) return s;
        int n = s.length();
        while (n > 0 && paint.measureText(s.substring(0, n) + "\u2026") > width) n--;
        return s.substring(0, n).trim() + "\u2026";
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        shade = new LinearGradient(0, h - dp(240), 0, h, Color.TRANSPARENT, 0xE6000000, Shader.TileMode.CLAMP);
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        float left = dp(48);
        float right = w - dp(48);
        paint.setShader(shade);
        c.drawRect(0, h - dp(240), w, h, paint);
        paint.setShader(null);

        long position = host.position();
        long duration = host.duration();
        paint.setTextSize(dp(24));
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        text(c, fit(title, right - left), left, h - dp(142), 24, Color.WHITE, true);

        // Seek bar
        float y = h - dp(112);
        boolean on = focus < 0;
        float half = dp(on ? 4 : 2.5f);
        paint.setColor(0x55FFFFFF);
        box.set(left, y - half, right, y + half);
        c.drawRoundRect(box, half, half, paint);
        if (duration > 0) {
            float width = right - left;
            paint.setColor(0x66FFFFFF);
            box.right = left + width * Math.min(1f, host.buffered() / (float) duration);
            c.drawRoundRect(box, half, half, paint);
            paint.setColor(on ? ACCENT : Color.WHITE);
            float at = left + width * Math.min(1f, position / (float) duration);
            box.right = at;
            c.drawRoundRect(box, half, half, paint);
            if (on) c.drawCircle(at, y, dp(9), paint);
        }
        text(c, clock(position), left, h - dp(86), 15, 0xFFD6D6DA, false);
        if (duration > 0) {
            java.text.DateFormat f = android.text.format.DateFormat.getTimeFormat(getContext());
            String end = "-" + clock(duration - position) + "   Ends at "
                    + f.format(new java.util.Date(System.currentTimeMillis() + duration - position));
            paint.setTextSize(dp(15));
            paint.setTypeface(Typeface.DEFAULT);
            text(c, end, right - paint.measureText(end), h - dp(86), 15, 0xFFD6D6DA, false);
        }

        // Buttons
        float x = left;
        for (int i = 0; i < buttons.size(); i++) {
            String name = buttons.get(i);
            paint.setTextSize(dp(15));
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            float width = paint.measureText(name) + dp(36);
            box.set(x, h - dp(66), x + width, h - dp(28));
            paint.setColor(i == focus ? Color.WHITE : 0x33FFFFFF);
            c.drawRoundRect(box, dp(19), dp(19), paint);
            text(c, name, x + dp(18), h - dp(41.5f), 15, i == focus ? 0xFF0E1116 : Color.WHITE, true);
            x += width + dp(12);
        }
    }
}
