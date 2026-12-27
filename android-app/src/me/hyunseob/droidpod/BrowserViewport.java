package me.hyunseob.droidpod;

/** One transform for watch frames, inspection gestures and the agent's screen coordinates. */
final class BrowserViewport {
    private int width, height, pageWidth, pageHeight;
    private float fit, zoom = 1;
    private boolean mobile;
    float left, top, right, bottom;

    void size(int w, int h, int pw, int ph) {
        size(w, h, pw, ph, false);
    }

    void size(int w, int h, int pw, int ph, boolean interactive) {
        if (w <= 0 || h <= 0 || pw <= 0 || ph <= 0) return;
        float x = right == left ? .5f : (width / 2f - left) / (right - left);
        float y = bottom == top ? .5f : (height / 2f - top) / (bottom - top);
        width = w;
        height = h;
        pageWidth = pw;
        pageHeight = ph;
        mobile = !interactive && ph > pw;
        fit = mobile ? (float) w / pw : Math.min((float) w / pw, (float) h / ph);
        place(w / 2f - x * pw * scale(), mobile && zoom == 1 ? 0 : h / 2f - y * ph * scale());
    }

    private static float bound(float start, float content, float box) {
        return content <= box ? (box - content) / 2 : Math.max(box - content, Math.min(0, start));
    }

    private void place(float x, float y) {
        float w = pageWidth * scale(), h = pageHeight * scale();
        left = bound(x, w, width);
        top = mobile && h < height ? 0 : bound(y, h, height);
        right = left + w;
        bottom = top + h;
    }

    float scale() { return fit * zoom; }

    void transform(float fromX, float fromY, float toX, float toY, float factor) {
        float before = zoom;
        zoom = Math.max(1, Math.min(8, zoom * factor));
        place(toX - (fromX - left) * zoom / before, toY - (fromY - top) * zoom / before);
    }

    void reset() {
        zoom = 1;
        place(0, 0);
    }

    /** Reject the margins for a new touch. A drag may finish outside the page. */
    boolean page(float vx, float vy, boolean clamp, float[] point) {
        if (scale() <= 0 || !Float.isFinite(vx) || !Float.isFinite(vy)) return false;
        if (!clamp && (vx < left || vx >= right || vy < top || vy >= bottom)) return false;
        point[0] = Math.max(0, Math.min(pageWidth - 1, (vx - left) / scale()));
        point[1] = Math.max(0, Math.min(pageHeight - 1, (vy - top) / scale()));
        return true;
    }

    boolean screen(int x, int y, int[] origin) {
        if (x < 0 || y < 0 || x >= pageWidth || y >= pageHeight) return false;
        int sx = Math.round(left + x * scale()), sy = Math.round(top + y * scale());
        if (sx < 0 || sy < 0 || sx >= width || sy >= height) return false;
        origin[0] += sx;
        origin[1] += sy;
        return true;
    }
}
