package me.hyunseob.droidpod.browser;

import static me.hyunseob.droidpod.Check.eq;
import static me.hyunseob.droidpod.Check.that;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.PriorityQueue;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Frame;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.FrameListener;

/** The owner's pictures between the engine that draws and the viewer, with a clock and threads that wait to be told. */
public final class FramePumpTest {
    private record Work(long at, long order, Runnable run) {
    }

    private static final class Machine implements FramePump.Machine<String> {
        long now = 1_000;
        long order;
        int repaints;
        int copies;
        final PriorityQueue<Work> main = new PriorityQueue<>(
                java.util.Comparator.comparingLong(Work::at).thenComparingLong(Work::order));
        final Deque<Runnable> background = new ArrayDeque<>();
        final List<String> recycled = new ArrayList<>();
        boolean fails;

        @Override public long now() {
            return now;
        }

        @Override public void later(long delayMs, Runnable work) {
            main.add(new Work(now + delayMs, order++, work));
        }

        @Override public void inBackground(Runnable work) {
            background.add(work);
        }

        @Override public void repaint() {
            repaints++;
        }

        @Override public Frame encode(String pixels) {
            return fails ? null : new Frame(pixels.getBytes(StandardCharsets.UTF_8), "image/jpeg", 1, 1);
        }

        @Override public void recycle(String pixels) {
            recycled.add(pixels);
        }

        /** The engine's thread works off what is due by then. */
        void pass(long ms) {
            long until = now + ms;
            while (!main.isEmpty() && main.peek().at() <= until) {
                Work next = main.poll();
                now = Math.max(now, next.at());
                next.run().run();
            }
            now = until;
        }

        void encodeAll() {
            while (!background.isEmpty()) background.poll().run();
            pass(0);
        }
    }

    private static final class Viewer implements FrameListener {
        final List<String> seen = new ArrayList<>();
        Object capture = "as captured";

        @Override public Object onCapture() {
            return capture;
        }

        @Override public void onFrame(Object capture, Frame frame) {
            eq(this.capture, capture, "a picture comes with what was noted when it was taken");
            seen.add(new String(frame.bytes(), StandardCharsets.UTF_8));
        }
    }

    private final Machine machine = new Machine();
    private final Viewer viewer = new Viewer();
    private final FramePump<String> pump = new FramePump<>(machine, 1440, 900);

    private void draw(int width, int height, String content) {
        pump.drawn(width, height, () -> {
            machine.copies++;
            return content;
        });
    }

    private void draw(String content) {
        draw(1440, 900, content);
    }

    public static void run() {
        new FramePumpTest().localAndRemote();
        new FramePumpTest().interactive();
        new FramePumpTest().switchToWatch();
        new FramePumpTest().pace();
        new FramePumpTest().resizeWhileEncoding();
        new FramePumpTest().navigationWhileEncoding();
        new FramePumpTest().oldPageStillDrawn();
        new FramePumpTest().backgroundNavigationHoldsUntilShown();
        new FramePumpTest().viewers();
        new FramePumpTest().failures();
    }

    private void localAndRemote() {
        List<Integer> frames = new ArrayList<>();
        java.nio.ByteBuffer raw = java.nio.ByteBuffer.wrap(new byte[]{1, 2, 3});
        pump.display((w,h,pixels) -> {
            that(pixels.isReadOnly(), "pixels are borrowed");
            frames.add((int) pixels.get());
        });
        machine.pass(0);
        eq(1, machine.repaints, "a static page is drawn on attach");
        pump.displayDrawn(1440, 900, raw);
        draw("local only");
        eq(0, machine.copies, "no encoded copy while watching");
        pump.listen(viewer);
        draw("one");
        pump.displayDrawn(1440, 900, raw);
        eq(List.of(1), frames, "the phone is paced");
        machine.pass(FramePump.FRAME_MS);
        pump.displayDrawn(1440, 900, raw);
        eq(List.of(1, 1), frames, "the phone does not wait for a JPEG");
        eq(0, raw.position(), "the remote encoder gets the complete buffer");
        pump.display(null);
        machine.encodeAll();
        eq(List.of("one"), viewer.seen, "detach leaves the in-flight remote picture alone");
        pump.displayDrawn(1440, 900, raw);
        draw("two");
        machine.encodeAll();
        eq(2, frames.size(), "no frames after detach");
        eq(List.of("one", "two"), viewer.seen, "the remote stream continues");
        pump.listen(null);
        pump.display((w,h,pixels) -> frames.add(3));
        long token = pump.changed(true);
        pump.displayDrawn(1440, 900, raw);
        eq(2, frames.size(), "a previous document never passes for a new one");
        pump.shown(token);
        pump.displayDrawn(390, 844, raw);
        eq(2, frames.size(), "another viewport is rejected");
    }

    private void interactive() {
        var raw = java.nio.ByteBuffer.allocate(4);
        List<Integer> frames = new ArrayList<>();
        pump.display((w, h, pixels) -> frames.add(1), true);
        pump.displayDrawn(1440, 900, raw);
        machine.pass(15);
        pump.displayDrawn(1440, 900, raw);
        eq(1, frames.size(), "interactive pacing");
        machine.pass(1);
        pump.displayDrawn(1440, 900, raw);
        eq(2, frames.size(), "local control can paint after 16 ms");
        pump.display((w, h, pixels) -> frames.add(2), false);
        machine.pass(65);
        pump.displayDrawn(1440, 900, raw);
        eq(2, frames.size(), "watch stays slower");
        machine.pass(1);
        pump.displayDrawn(1440, 900, raw);
        eq(List.of(1, 1, 2), frames, "watch can paint after 66 ms");
    }

    private void switchToWatch() {
        var raw = java.nio.ByteBuffer.allocate(4);
        pump.display((w, h, pixels) -> {}, true);
        machine.pass(0);
        pump.displayDrawn(1440, 900, raw);
        machine.pass(1);
        pump.displayDrawn(1440, 900, raw);
        pump.display((w, h, pixels) -> {}, false);
        machine.pass(0);
        pump.displayDrawn(1440, 900, raw);
        int before = machine.repaints;
        machine.pass(FramePump.FRAME_MS - 2);
        eq(before, machine.repaints, "the 16 ms timer respects watch pacing");
        machine.pass(1);
        eq(before + 1, machine.repaints, "a static page still gets its final repaint");
    }

    private void pace() {
        draw("nobody looks");
        eq(0, machine.copies, "nothing is copied without a viewer");
        pump.listen(viewer);
        draw("one");
        draw("two");
        draw("three");
        eq(1, machine.copies, "one at a time");
        machine.encodeAll();
        eq(List.of("one"), viewer.seen, "the first");
        eq(0, machine.repaints, "not before its time");
        machine.pass(FramePump.FRAME_MS);
        eq(1, machine.repaints, "then what was left out is drawn once more");
        draw("three");
        machine.encodeAll();
        eq(List.of("one", "three"), viewer.seen, "so the last one always arrives");
        machine.pass(5_000);
        eq(1, machine.repaints, "and a page at rest is left at rest");
        eq(List.of("one", "three"), machine.recycled, "no pixels are kept");
        draw("four");
        machine.encodeAll();
        draw("five");
        draw("six");
        machine.pass(FramePump.FRAME_MS);
        eq(2, machine.repaints, "too early is asked for again, once");
    }

    /** 1440 to 390 while the picture of the wide page is still being encoded. */
    private void resizeWhileEncoding() {
        pump.listen(viewer);
        draw("wide");
        pump.resized(390, 844);
        machine.encodeAll();
        eq(List.of(), viewer.seen, "the wide picture is not passed off as the narrow page");
        eq(List.of("wide"), machine.recycled, "but given back");
        machine.pass(FramePump.FRAME_MS);
        eq(1, machine.repaints, "and a new one is asked for");
        draw("still wide");
        eq(1, machine.copies, "one that comes late in the old size is not even copied");
        draw(390, 844, "narrow");
        machine.encodeAll();
        eq(List.of("narrow"), viewer.seen, "the narrow page");

        // And back, with the narrow one under way.
        machine.pass(FramePump.FRAME_MS);
        draw(390, 844, "narrow again");
        pump.resized(1440, 900);
        pump.resized(390, 844);
        machine.encodeAll();
        eq(List.of("narrow"), viewer.seen, "the same size after a change is another page layout");
    }

    private void navigationWhileEncoding() {
        pump.listen(viewer);
        draw("sign in");
        pump.changed(false);
        machine.encodeAll();
        eq(List.of(), viewer.seen, "the address has changed, so this is not the page any more");
        machine.pass(FramePump.FRAME_MS);
        draw("inbox");
        machine.encodeAll();
        eq(List.of("inbox"), viewer.seen, "the page after it");
    }

    /** An engine shows the page before until the next one has drawn something. */
    private void oldPageStillDrawn() {
        pump.listen(viewer);
        long first = pump.changed(true);
        long second = pump.changed(true);
        draw("the page before");
        eq(0, machine.copies, "is not shown as the new one");
        pump.shown(first);
        draw("the page before");
        eq(0, machine.copies, "nor when only the one in between has come up");
        pump.shown(second);
        eq(1, machine.repaints, "the new page is drawn at once");
        draw("the new page");
        machine.encodeAll();
        eq(List.of("the new page"), viewer.seen, "and shown");
        pump.shown(second);
        eq(1, machine.repaints, "once");

        machine.pass(5_000);
        int before = machine.repaints;
        pump.changed(true);
        machine.pass(FramePump.HOLD_MS - 1);
        draw("nothing yet");
        eq(1, machine.copies, "a page that says nothing is waited for");
        machine.pass(1);
        eq(before + 1, machine.repaints, "but not for ever");
        draw("an empty page");
        machine.encodeAll();
        eq(List.of("the new page", "an empty page"), viewer.seen, "it is shown as it is");
    }

    /** A background tab that navigated while detached stays held until re-attached and shown. */
    private void backgroundNavigationHoldsUntilShown() {
        long token = pump.changed(true);
        // Even long after HOLD_MS while detached, no timer expires or repaints an unattended tab.
        machine.pass(FramePump.HOLD_MS * 10);
        eq(0, machine.repaints, "no repaint while detached");
        // Re-attaching after a long background navigation still holds stale pixels until shown.
        pump.listen(viewer);
        FramePump.Hold hold = pump.armHold();
        that(hold != null && hold.version() == token, "hold remains active and arms timeout on attach");
        draw("stale opener");
        eq(0, machine.copies, "stale pixels dropped while held");
        pump.shown(hold);
        eq(null, pump.armHold(), "shown clears hold");
        eq(1, machine.repaints, "repaint requested once shown");
        draw("new opener");
        machine.encodeAll();
        eq(List.of("new opener"), viewer.seen, "only the new document paints");

        // Detaching before first paint invalidates both the armed timeout and any stale SHOWN callback.
        pump.listen(null);
        long second = pump.changed(true);
        eq(null, pump.armHold(), "detached pump does not arm timeout");
        pump.listen(viewer);
        FramePump.Hold firstAttach = pump.armHold();
        that(firstAttach != null && firstAttach.version() == second, "armed on first attach");
        pump.listen(null);
        machine.pass(FramePump.HOLD_MS * 10);
        pump.listen(viewer);
        FramePump.Hold secondAttach = pump.armHold();
        that(secondAttach != null && secondAttach.version() == second, "hold survived detach and re-arms on re-attach");
        // A late SHOWN callback from the earlier attach generation must not release the new hold.
        pump.shown(firstAttach);
        that(pump.armHold() != null, "stale SHOWN callback from earlier generation ignored");
        int copiesBefore = machine.copies;
        draw("stale after detach");
        eq(copiesBefore, machine.copies, "stale pixels still dropped after detach/re-attach");
        int before = machine.repaints;
        machine.pass(FramePump.HOLD_MS - 1);
        that(pump.armHold() != null, "fallback timer respects full HOLD_MS from re-attach");
        machine.pass(1);
        eq(null, pump.armHold(), "fallback timeout releases hold");
        eq(before + 1, machine.repaints, "repaint requested on fallback timeout");

        // Detaching a local watcher while a remote viewer stays attached must not invalidate the live hold wait.
        pump.display((w, h, pixels) -> {}, false);
        long third = pump.changed(true);
        FramePump.Hold shared = pump.armHold();
        that(shared != null && shared.version() == third, "hold armed with both remote and local listeners");
        pump.display(null);
        int beforeShared = machine.repaints;
        machine.pass(FramePump.HOLD_MS);
        eq(null, pump.armHold(), "fallback timeout still releases hold for the remaining remote listener");
        eq(beforeShared + 1, machine.repaints, "remaining remote listener still gets repaint");
    }

    private void viewers() {
        pump.listen(viewer);
        draw("the last turn's");
        Viewer next = new Viewer();
        pump.listen(next);
        machine.encodeAll();
        that(viewer.seen.isEmpty() && next.seen.isEmpty(), "a picture is for the viewer it was taken for");
        pump.listen(null);
        machine.pass(1_000);
        int repaints = machine.repaints;
        draw("nobody looks");
        machine.pass(1_000);
        eq(repaints, machine.repaints, "nothing is drawn for nobody");
        next.capture = null;
        pump.listen(next);
        int copies = machine.copies;
        draw("not wanted");
        eq(copies, machine.copies, "nor copied for a viewer who may not look");
    }

    private void failures() {
        pump.listen(viewer);
        machine.fails = true;
        draw("one");
        machine.encodeAll();
        eq(List.of(), viewer.seen, "nothing to show");
        eq(List.of("one"), machine.recycled, "the pixels are given back");
        machine.fails = false;
        machine.pass(FramePump.FRAME_MS);
        eq(1, machine.repaints, "and it is tried again");
        draw("two");
        machine.encodeAll();
        eq(List.of("two"), viewer.seen, "with success");
    }
}
