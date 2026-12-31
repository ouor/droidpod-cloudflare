package me.hyunseob.droidpod.browser;

import java.nio.ByteBuffer;
import java.util.function.Supplier;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Frame;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.FrameListener;

/**
 * Turns what a tab draws into the owner's pictures: one at a time, not more
 * often than anyone can look, the last one always, and never one that is of
 * something else than it says.
 *
 * <p>Encoding takes longer than a page needs to go elsewhere. So a picture is
 * bound to the page's document and size at the moment its pixels are copied and
 * is thrown away unless both are still the same when it is ready.
 *
 * <p>Everything but {@link #listen} runs on the engine's thread.
 *
 * @param <P> pixels that were copied and wait to be encoded
 */
final class FramePump<P> {
    static final long FRAME_MS = 66;
    /** A new page that shows nothing by then is shown as it is. */
    static final long HOLD_MS = 1_500;

    /** The engine's thread, a thread for encoding, and what to do on them. */
    interface Machine<P> {
        long now();

        /** Runs work on the engine's thread, after {@code delayMs}. */
        void later(long delayMs, Runnable work);

        void inBackground(Runnable work);

        /** Has the page drawn once more, unless it is gone. */
        void repaint();

        /** In the background. Null when it does not work. */
        Frame encode(P pixels);

        void recycle(P pixels);
    }

    private final Machine<P> machine;
    private volatile FrameListener listener;
    private volatile LocalFrameListener local;
    private volatile boolean interactive;
    private long lastLocal = -FRAME_MS;
    private boolean localWaiting;
    private int width;
    private int height;
    /** Grows with every document and size. */
    private long version;
    private boolean encoding;
    private boolean missed;
    private boolean waiting;
    private boolean held;
    /** Bumped whenever listeners attach or detach, invalidating stale fallback timeouts. */
    private final java.util.concurrent.atomic.AtomicLong attachGen = new java.util.concurrent.atomic.AtomicLong();
    private long holdArmed;
    private long holdGen;
    private long last = -FRAME_MS;

    FramePump(Machine<P> machine, int width, int height) {
        this.machine = machine;
        this.width = width;
        this.height = height;
    }

    /** Whom to send pictures to from now on, or null. Any thread. */
    void listen(FrameListener next) {
        synchronized (attachGen) {
            boolean was = listening();
            listener = next;
            // Only bump when transitioning between detached and listening so detaching
            // one viewer while another remains active never cancels the live hold wait.
            if (was != listening()) attachGen.incrementAndGet();
        }
    }

    boolean listening() {
        return listener != null || local != null;
    }

    void display(LocalFrameListener next) {
        display(next, false);
    }

    void display(LocalFrameListener next, boolean interactive) {
        this.interactive = interactive;
        synchronized (attachGen) {
            boolean was = listening();
            local = next;
            if (was != listening()) attachGen.incrementAndGet();
        }
        if (next != null) machine.later(0, () -> {
            if (local == next && !held) machine.repaint();
        });
    }

    private long localInterval() { return interactive ? 16 : FRAME_MS; }

    void keyboard(ManagedBrowserEngine.TextInput mode, long focus, boolean show) {
        LocalFrameListener to = local;
        if (to != null && interactive) to.keyboard(mode, focus, show);
    }

    /** The phone consumes the borrowed buffer synchronously. A slow JPEG never stalls it. */
    void displayDrawn(int w, int h, ByteBuffer pixels) {
        LocalFrameListener to = local;
        if (to == null || held || Math.abs(w - width) > 1 || Math.abs(h - height) > 1) return;
        long wait = lastLocal + localInterval() - machine.now();
        if (wait > 0) {
            if (!localWaiting) {
                localWaiting = true;
                machine.later(wait, this::catchUpLocal);
            }
            return;
        }
        lastLocal = machine.now();
        ByteBuffer copy = pixels.asReadOnlyBuffer();
        copy.rewind();
        to.pixels(w, h, copy);
    }

    private void catchUpLocal() {
        long remaining = lastLocal + localInterval() - machine.now();
        if (local != null && remaining > 0) {
            machine.later(remaining, this::catchUpLocal);
            return;
        }
        localWaiting = false;
        if (local != null) machine.repaint();
    }

    /** The page has another size now. What was drawn before is of no use, and neither is what still comes in the old size. */
    void resized(int width, int height) {
        this.width = width;
        this.height = height;
        held = false;
        version++;
    }

    /** Binds a hold wait (both timeout and async SHOWN callback) to one document and listener generation. */
    record Hold(long version, long gen) {
    }

    /**
     * The tab shows another document. An engine goes on drawing the old one
     * until the new one has something to show; those pictures would pass for
     * the new page. So nothing is taken until {@link #shown}, or for {@link #HOLD_MS}.
     *
     * @param hold false when the page only changed its own address
     * @return what to give to {@link #shown}
     */
    long changed(boolean hold) {
        long now = ++version;
        // Hold even while detached so re-attaching after any background navigation
        // cannot serve pixels from the previous document under the new origin.
        // Only start the fallback timer once a listener is attached.
        held = hold;
        if (held && listening()) armHold();
        return now;
    }

    /**
     * If a document change is still waiting for its first paint, arms the fallback
     * timeout once for this version and listener generation and returns the token
     * to pass to {@link #shown(Hold)}, or null otherwise. Engine thread.
     */
    Hold armHold() {
        if (!held || !listening()) return null;
        long now = version;
        long gen = attachGen.get();
        if (holdArmed != now || holdGen != gen) {
            holdArmed = now;
            holdGen = gen;
            Hold token = new Hold(now, gen);
            machine.later(HOLD_MS, () -> shown(token));
            return token;
        }
        return new Hold(now, gen);
    }

    /** Releases the hold only if the same document and listener generation are still active. */
    void shown(Hold hold) {
        if (hold == null || !held || hold.version != version || hold.gen != attachGen.get() || !listening()) return;
        shown(hold.version);
    }

    /** The document that {@link #changed} told of is on display. */
    void shown(long document) {
        if (!held || document != version) return;
        held = false;
        if (listening()) machine.repaint();
    }

    /** The page was drawn. {@code pixels} copies what is there, and is only asked during this call. */
    void drawn(int drawnWidth, int drawnHeight, Supplier<P> pixels) {
        FrameListener to = listener;
        if (to == null || held || Math.abs(drawnWidth - width) > 1 || Math.abs(drawnHeight - height) > 1) return;
        long wait = last + FRAME_MS - machine.now();
        if (encoding || wait > 0) {
            // Only the newest counts, and the last one always has to arrive.
            missed = true;
            if (!encoding) catchUp();
            return;
        }
        Object capture = to.onCapture();
        if (capture == null) return;
        long of = version;
        P copy = pixels.get();
        encoding = true;
        last = machine.now();
        machine.inBackground(() -> {
            Frame image = null;
            try {
                image = machine.encode(copy);
            } finally {
                machine.recycle(copy);
                Frame ready = image;
                machine.later(0, () -> encoded(to, capture, of, ready));
            }
        });
    }

    private void encoded(FrameListener to, Object capture, long of, Frame image) {
        encoding = false;
        if (image != null && to == listener && of == version) to.onFrame(capture, image);
        else missed = true;
        catchUp();
    }

    /** Asks for the picture that was left out, once its time has come. */
    private void catchUp() {
        if (!missed || encoding || waiting) return;
        long wait = last + FRAME_MS - machine.now();
        if (wait > 0) {
            waiting = true;
            machine.later(wait, () -> {
                waiting = false;
                catchUp();
            });
            return;
        }
        missed = false;
        if (listener != null) machine.repaint();
    }
}
