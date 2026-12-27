package me.hyunseob.droidpod;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Preview;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;

/** One read-only accessibility window. The main thread owns the card and its frames.
 * Only the guard worker queries accessibility roots. */
final class BrowserPipOverlay {
    static final String WINDOW_TITLE = "DroidPodBrowserPip";
    private static final int BLUE = 0xff1f6feb, LIVE = 0xff3888ff;
    private static final int GUARD_MS = 250, RECHECK_MS = 5000;
    private static final ExecutorService guardWorker = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "DroidPod-preview-guard"));
    private final PhoneAccessibilityService service;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::refresh;
    private final Runnable audit = () -> windowsChanged(null);
    private final Runnable timeout = this::hide;
    private final Rect safe = new Rect();
    private final LayoutParams params = new LayoutParams(0, 0, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL | LayoutParams.FLAG_SECURE
                    | LayoutParams.FLAG_LAYOUT_IN_SCREEN | LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
    private volatile boolean showing;
    private Card card;
    private ValueAnimator snap;
    private float horizontal = 1, vertical = .28f;
    private boolean checking, checkAgain, expand;
    private int retryMs = GUARD_MS;

    BrowserPipOverlay(PhoneAccessibilityService service) {
        this.service = service;
        wm = service.getSystemService(WindowManager.class);
        params.gravity = Gravity.TOP | Gravity.START;
        params.setTitle(WINDOW_TITLE);
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.setFitInsetsTypes(0);
        }
    }

    boolean showing() { return showing; }

    private String eligible() {
        String id = service.browserPip == this && wm != null ? BrowserDisplay.eligibleTask(service) : "";
        if (id.isEmpty() || (card != null && !card.task.equals(id))) {
            if (!hide()) return "";
        }
        return id;
    }

    void guardChanged() {
        hide();
        windowsChanged(null);
    }

    void windowsChanged(String pkg) {
        String id = eligible();
        if (id.isEmpty()) return;
        if (Prefs.sensitiveGuardEnabled(service) && Prefs.sensitiveApps(service).covers(pkg)) hide();
        checkWindows(id);
    }

    // Only one Binder walk at a time. A window event during a walk requires one new pass,
    // never a queue of obsolete snapshots. A slow walk cannot keep the card on screen.
    private void checkWindows(String id) {
        main.removeCallbacks(audit);
        if (!Prefs.sensitiveGuardEnabled(service)) {
            main.removeCallbacks(timeout);
            safe(id);
            return;
        }
        if (checking) {
            checkAgain = true;
            return;
        }
        checking = true;
        long deadline = SystemClock.uptimeMillis() + GUARD_MS;
        main.postAtTime(timeout, deadline);
        guardWorker.execute(() -> {
            boolean allowed;
            try {
                allowed = service.safeForBrowserPip(deadline);
            } catch (RuntimeException unavailable) {
                allowed = false;
            }
            boolean result = allowed;
            main.post(() -> checked(result, deadline));
        });
    }

    private void checked(boolean allowed, long deadline) {
        main.removeCallbacks(timeout);
        checking = false;
        boolean stale = checkAgain;
        checkAgain = false;
        String id = eligible();
        if (id.isEmpty() || !Prefs.sensitiveGuardEnabled(service)) return;
        boolean timely = SystemClock.uptimeMillis() < deadline;
        if (!allowed || !timely) hide();
        if (stale && timely) {
            checkWindows(id);
        } else if (!allowed || !timely) {
            main.postDelayed(audit, retryMs);
            retryMs = Math.min(RECHECK_MS, retryMs * 2);
        } else {
            safe(id);
        }
    }

    private void safe(String id) {
        retryMs = GUARD_MS;
        if (card == null) render(id);
        if (card == null) return;
        // The safety check never requests a Chromium frame on a visible, idle card.
        main.postDelayed(audit, RECHECK_MS);
        if (expand) {
            expand = false;
            if (!card.task.equals(id) || card.rpc.preview(id, null) == null) return;
            try {
                service.startActivity(BrowserDisplay.intent(service));
            } catch (RuntimeException unavailable) {
                // The owner can still open the viewer from Home.
            }
        }
    }

    void refresh() {
        main.removeCallbacks(poll);
        String id = eligible();
        if (id.isEmpty()) return;
        if (card != null) render(id);
        else if (!main.hasCallbacks(audit) && (!checking || !Prefs.sensitiveGuardEnabled(service))) checkWindows(id);
    }

    private void render(String id) {
        BrowserRpc rpc = BrowserRpc.get(service);
        Preview next = rpc.preview(id, card != null && card.isAttachedToWindow() ? card : null);
        if (next == null) {
            hide();
            return;
        }
        try {
            if (card == null) {
                // Publish before the last phoneCalls check. A racing phone call either waits for
                // removal or prevents this add, even when it arrives during the guard scan.
                showing = true;
                if (!id.equals(BrowserDisplay.eligibleTask(service))) {
                    showing = false;
                    return;
                }
                card = new Card(rpc, id);
                measure(next.mode());
                card.bind(next);
                wm.addView(card, params);
                return;
            }
            if (!card.isAttachedToWindow()) return;
            if (card.preview.mode() != next.mode()) {
                measure(next.mode());
                wm.updateViewLayout(card, params);
            }
            card.bind(next);
            if (BrowserDisplay.acting() && !next.sleeping()) main.postDelayed(poll, 300);
        } catch (RuntimeException unavailable) {
            // Loss of the accessibility token must never fail the browser call.
            hide();
        }
    }

    boolean hide() {
        main.removeCallbacks(poll);
        main.removeCallbacks(audit);
        expand = false;
        if (checking) checkAgain = true;
        settleEdge();
        Card old = card;
        if (old != null) {
            old.rpc.detach(old);
            old.setVisibility(View.GONE);
            // onDetachedFromWindow can run inside removeViewImmediate. Publish removal
            // only when the whole call has finished, even if another RPC starts meanwhile.
            card = null;
            try {
                wm.removeViewImmediate(old);
            } catch (RuntimeException gone) {
                if (old.isAttachedToWindow()) {
                    card = old;
                    return false;
                }
            }
            BrowserDisplay.removed();
        }
        showing = false;
        return true;
    }

    void pointer(String page, long document, int x, int y, int scroll) {
        if (card == null) return;
        refresh();
        if (card != null && card.preview.page().equals(page) && card.preview.document() == document) {
            card.point(x, y, scroll);
        }
    }

    private int dp(float value) {
        return Math.round(value * service.getResources().getDisplayMetrics().density);
    }

    private void settleEdge() {
        if (snap != null) snap.cancel();
        snap = null;
        horizontal = horizontal < .5f ? 0 : 1;
    }

    @SuppressWarnings("deprecation")
    private void measure(Mode mode) {
        settleEdge();
        if (Build.VERSION.SDK_INT >= 30) {
            var metrics = wm.getCurrentWindowMetrics();
            safe.set(metrics.getBounds());
            Insets bars = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            // The four-argument Rect.inset is only available from API 31.
            safe.set(safe.left + bars.left, safe.top + bars.top, safe.right - bars.right, safe.bottom - bars.bottom);
        } else {
            Point size = new Point();
            wm.getDefaultDisplay().getRealSize(size);
            WindowInsets bars = card.getRootWindowInsets();
            if (bars == null) safe.set(0, dp(32), size.x, size.y - dp(48));
            else safe.set(bars.getStableInsetLeft(), bars.getStableInsetTop(),
                    size.x - bars.getStableInsetRight(), size.y - bars.getStableInsetBottom());
        }
        safe.inset(dp(8), dp(8));
        boolean mobile = mode == Mode.MOBILE;
        int width = dp(mobile ? 148 : 224), height = dp(mobile ? 270 : 154);
        float scale = Math.min(1f, Math.min((float) safe.width() / width, (float) safe.height() / height));
        params.width = Math.max(1, Math.round(width * scale));
        params.height = Math.max(1, Math.round(height * scale));
        params.x = safe.left + Math.round(horizontal * (safe.width() - params.width));
        params.y = safe.top + Math.round(vertical * (safe.height() - params.height));
    }

    void resize() {
        if (card == null || card.preview == null) return;
        try {
            int x = params.x, y = params.y, w = params.width, h = params.height;
            measure(card.preview.mode());
            if (x != params.x || y != params.y || w != params.width || h != params.height) {
                wm.updateViewLayout(card, params);
            }
        } catch (RuntimeException unavailable) {
            hide();
        }
    }

    private void move(int x, int y) {
        int dx = safe.width() - params.width, dy = safe.height() - params.height;
        params.x = Math.max(safe.left, Math.min(x, safe.left + dx));
        params.y = Math.max(safe.top, Math.min(y, safe.top + dy));
        if (dx > 0) horizontal = (float) (params.x - safe.left) / dx;
        if (dy > 0) vertical = (float) (params.y - safe.top) / dy;
        try {
            wm.updateViewLayout(card, params);
        } catch (RuntimeException unavailable) {
            hide();
        }
    }

    private void snap() {
        int edge = horizontal < .5f ? safe.left : safe.right - params.width;
        snap = ValueAnimator.ofInt(params.x, edge);
        snap.setDuration(210);
        snap.setInterpolator(new DecelerateInterpolator());
        snap.addUpdateListener(frame -> move((Integer) frame.getAnimatedValue(), params.y));
        snap.start();
    }

    private final class Card extends FrameLayout implements LocalFrameListener {
        private final String task;
        private final BrowserRpc rpc;
        private final View close;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF frame = new RectF();
        private final Path arrow = new Path();
        private final int slop = ViewConfiguration.get(service).getScaledTouchSlop();
        private float downX, downY, fromX, fromY, toX, toY;
        private int startX, startY;
        private long pointed;
        private boolean dragging, click, requested;
        private String host = "";
        private Bitmap image;
        private Preview preview;

        Card(BrowserRpc rpc, String id) {
            super(service);
            this.rpc = rpc;
            task = id;
            setId(R.id.browser_private);
            setWillNotDraw(false);
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xff0b1220);
            background.setCornerRadius(dp(16));
            setBackground(background);
            setClipToOutline(true);
            setElevation(dp(8));
            setContentDescription(service.getString(R.string.browser_pip_expand));
            setOnClickListener(v -> {
                if (card != this || !task.equals(eligible())) return;
                expand = true;
                checkWindows(task);
            });
            close = new View(service);
            close.setContentDescription(service.getString(R.string.browser_pip_hide));
            close.setOnClickListener(v -> {
                if (card == this) BrowserDisplay.dismiss(task);
            });
            addView(close, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP | Gravity.RIGHT));
            label.setColor(0xffdbe8ff);
            label.setTextSize(dp(11));
            arrow.moveTo(0, 0);
            arrow.lineTo(dp(4), dp(15));
            arrow.lineTo(dp(7), dp(10));
            arrow.lineTo(dp(13), dp(9));
            arrow.close();
            if (Build.VERSION.SDK_INT == 29) setOnApplyWindowInsetsListener((v, insets) -> {
                resize();
                return insets;
            });
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (card == this) main.post(poll);
        }

        @Override protected void onDetachedFromWindow() {
            image = null;
            if (card == this) {
                main.removeCallbacks(poll);
                main.removeCallbacks(audit);
                expand = false;
                settleEdge();
                rpc.detach(this);
                card = null;
                BrowserDisplay.removed();
                showing = false;
            }
            super.onDetachedFromWindow();
        }

        void bind(Preview next) {
            if (!next.equals(preview)) {
                image = null;
                pointed = 0;
                String origin = next.origin();
                host = origin.isEmpty() ? "" : origin.substring(origin.indexOf("://") + 3);
                preview = next;
            }
            requested = !next.sleeping();
            invalidate();
        }

        @Override public void pixels(int w, int h, ByteBuffer pixels) {
            // Cefrium lends raw BGRA for this callback only. Copy once per requested repaint,
            // with no encoded images, decoder, queue or background worker to outlive the window.
            if (card != this || !requested || !isShown() || !task.equals(BrowserDisplay.eligibleTask(service))
                    || Math.abs(w - preview.mode().width) > 1 || Math.abs(h - preview.mode().height) > 1
                    || pixels.remaining() < w * h * 4) return;
            requested = false;
            if (image == null || image.getWidth() != w || image.getHeight() != h) {
                image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            }
            image.copyPixelsFromBuffer(pixels);
            invalidate();
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            // Filter before dispatch to children so a synthetic tap cannot reach × either.
            var device = event.getDevice();
            if (event.getDeviceId() < 0 || (device != null && device.isVirtual())) return true;
            return super.dispatchTouchEvent(event);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (snap != null && snap.isStarted()) {
                        settleEdge();
                        move(horizontal == 0 ? safe.left : safe.right - params.width, params.y);
                    }
                    dragging = false;
                    startX = params.x;
                    startY = params.y;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (drag(event)) return true;
                    break;
            }
            return false;
        }

        private boolean drag(MotionEvent event) {
            float x = event.getRawX() - downX, y = event.getRawY() - downY;
            if (!dragging && Math.hypot(x, y) > slop) {
                dragging = true;
                setPressed(false);
                cancelLongPress();
            }
            if (dragging) move(startX + Math.round(x), startY + Math.round(y));
            return dragging;
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_MOVE && drag(event)) return true;
            if (dragging) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) snap();
                return true;
            }
            return super.onTouchEvent(event);
        }

        void point(int x, int y, int scroll) {
            Mode m = preview.mode();
            if (x < 0 || y < 0 || x >= m.width || y >= m.height || preview.sleeping()) return;
            long now = SystemClock.uptimeMillis();
            fromX = pointed == 0 ? .5f : toX;
            fromY = pointed == 0 ? .5f : toY;
            toX = (float) x / m.width;
            toY = (float) y / m.height;
            pointed = now;
            click = scroll == 0;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (preview == null || card != this) return;
            long now = SystemClock.uptimeMillis();
            float w = getWidth(), h = getHeight(), bar = dp(26), edge = dp(2);
            boolean active = BrowserDisplay.acting();
            float pulse = active ? (float) (.5 + .5 * Math.sin(now * Math.PI / 900)) : 0;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x383888ff);
            canvas.drawCircle(dp(13), bar / 2, dp(5) + dp(2) * pulse, paint);
            paint.setColor(0xff60a5ff);
            canvas.drawCircle(dp(13), bar / 2, dp(3), paint);
            String text = TextUtils.ellipsize(host, label, Math.max(0, w - dp(54)), TextUtils.TruncateAt.START).toString();
            canvas.drawText(text, dp(23), (bar - label.ascent() - label.descent()) / 2, label);
            float cx = w - dp(16), cy = bar / 2, d = dp(4);
            paint.setColor(0xffe7efff);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(dp(1.6f));
            canvas.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
            canvas.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
            if (image == null) {
                paint.setColor(0xff577598);
                for (int i = -1; i <= 1; i++) canvas.drawCircle(w / 2 + i * dp(8), (h + bar) / 2, dp(2), paint);
            } else {
                float scale = Math.min((w - 2 * edge) / image.getWidth(), (h - bar - edge) / image.getHeight());
                float left = (w - image.getWidth() * scale) / 2, top = (h + bar - edge - image.getHeight() * scale) / 2;
                frame.set(left, top, w - left, h + bar - edge - top);
                canvas.drawBitmap(image, null, frame, paint);
                if (pointed != 0) drawPointer(canvas, now - pointed);
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(active ? 6 : 4));
            paint.setColor(active ? 0x663888ff : 0x331f6feb);
            canvas.drawRoundRect(edge, edge, w - edge, h - edge, dp(14), dp(14), paint);
            paint.setStrokeWidth(edge);
            paint.setColor(active ? LIVE : BLUE);
            canvas.drawRoundRect(edge / 2, edge / 2, w - edge / 2, h - edge / 2, dp(15), dp(15), paint);
            if (pointed != 0 && now - pointed < 560) postInvalidateOnAnimation();
            else if (active) postInvalidateDelayed(80);
        }

        private void drawPointer(Canvas canvas, long elapsed) {
            float t = Math.min(1, elapsed / 160f);
            t = 1 - (1 - t) * (1 - t);
            canvas.save();
            canvas.clipRect(frame);
            canvas.translate(frame.left + (fromX + (toX - fromX) * t) * frame.width(),
                    frame.top + (fromY + (toY - fromY) * t) * frame.height());
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            if (click && elapsed >= 160 && elapsed < 560) {
                float burst = (elapsed - 160) / 400f;
                paint.setColor(LIVE);
                paint.setAlpha(Math.round(255 * (1 - burst)));
                canvas.drawCircle(0, 0, dp(3) + burst * dp(13), paint);
            }
            paint.setColor(Color.WHITE);
            canvas.drawPath(arrow, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(BLUE);
            canvas.drawPath(arrow, paint);
            canvas.restore();
        }
    }
}
