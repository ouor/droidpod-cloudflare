package me.hyunseob.droidpod;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Kind;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;

/** One stream across activity recreation. Never hold its lock while Chromium waits for the UI. */
final class OsrInputQueue {
    static final Executor WORKER = Executors.newSingleThreadExecutor(r -> new Thread(r, "browser-input"));
    private static final int LIMIT = 256;
    private final BrowserRpc rpc;
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private boolean running;
    private long turn, sequence;

    OsrInputQueue(BrowserRpc rpc) { this.rpc = rpc; }

    boolean current(Presentation token) { return rpc.accepts(token, false); }
    void reset(Presentation token) { rpc.resetInput(token); }

    interface Binding extends BooleanSupplier {
        void failed();
    }

    private record Pending(LocalView view, OwnerInput input, Binding active) {
        boolean replaces(Pending last) {
            return last != null && active == last.active && view.document() == last.view.document()
                    && view.page().equals(last.view.page()) && input.kind() == last.input.kind()
                    && (input.kind() == Kind.COMPOSE || input.kind() == Kind.TOUCH
                    && input.phase() == Phase.MOVE && last.input.phase() == Phase.MOVE
                    && input.pointer() == last.input.pointer());
        }
    }

    synchronized boolean offer(LocalView view, OwnerInput input, Binding active) {
        if (input.text() != null && input.text().length() > BrowserSessionManager.MAX_TEXT) return false;
        Pending next = new Pending(view, input, active);
        boolean replace = next.replaces(queue.peekLast());
        // Refuse new work at saturation, reserving room to end both a gesture and a composition.
        boolean terminal = input.phase() == Phase.UP || input.phase() == Phase.CANCEL
                || input.kind() == Kind.FINISH_COMPOSING || input.kind() == Kind.CANCEL_COMPOSING;
        if (replace) queue.removeLast();
        else if (queue.size() >= (terminal ? LIMIT : LIMIT - 2)) {
            if (terminal) active.failed();
            return false;
        }
        queue.addLast(next);
        if (!running) {
            running = true;
            WORKER.execute(this::drain);
        }
        return true;
    }

    private void drain() {
        while (true) {
            Pending next;
            synchronized (this) {
                next = queue.pollFirst();
                if (next == null) {
                    running = false;
                    return;
                }
            }
            if (!next.active.getAsBoolean()) continue;
            long current = next.view.status().takeover();
            if (turn != current) {
                turn = current;
                sequence = 0;
            }
            try {
                rpc.localInput(next.view, ++sequence, next.input, next.active);
            } catch (BrowserException | BridgeException | RuntimeException ignored) {
                // Never replay input, or deliver the rest of a broken gesture/composition.
                if (next.active.getAsBoolean()) next.active.failed();
            }
        }
    }
}
