package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.Check.eq;
import static me.hyunseob.droidpod.Check.that;

final class BrowserViewportTest {
    static void run() {
        BrowserViewport v = new BrowserViewport();
        v.size(1080, 1990, 390, 844);
        eq(0f, v.left, "mobile fills the width");
        eq(0f, v.top, "starts at top");
        eq(1080f, v.right, "no pillarbox");
        int[] xy = {12, 164};
        that(v.screen(195, 390, xy), "CSS point in view");
        eq(552, xy[0], "includes view offset");
        eq(1244, xy[1], "includes toolbar and status inset");
        that(!v.screen(195, 810, xy), "offscreen pointer is hidden");
        v.transform(0, 300, 0, -300, 1);
        that(v.screen(195, 810, new int[2]), "can pan to the bottom of a tall page");
        v.size(720, 1200, 1440, 900);
        v.reset();
        eq(375f, v.top, "desktop fits");
        xy = new int[2];
        v.transform(360, 600, 300, 500, 4);
        that(v.screen(720, 450, xy), "pinch preserves focal point");
        eq(300, xy[0], "pinch x");
        eq(500, xy[1], "pinch y");
        v.transform(300, 500, -5000, -5000, 1);
        eq(720f, v.right, "pan clamps right");
        eq(1200f, v.bottom, "pan clamps bottom");
        v.size(780, 844, 390, 844, true);
        v.reset();
        eq(195f, v.left, "interactive mobile fits the whole viewport");
        float[] point = new float[2];
        that(!v.page(194, 10, false, point) && !v.page(585, 10, false, point), "no touches in margins");
        that(v.page(201.5f, 842.5f, false, point), "bottom is reachable");
        eq(6.5f, point[0], "fractional x");
        eq(842.5f, point[1], "fractional y");
        that(v.page(-100, 900, true, point), "drag ends outside");
        eq(0f, point[0], "left edge");
        eq(843f, point[1], "bottom edge");
        v.size(780, 422, 390, 844, true);
        eq(.5f, v.scale(), "fit above keyboard");
        v.transform(390, 211, 370, 200, 6);
        that(v.page(370, 200, false, point), "zoomed inverse");
        eq(195f, point[0], "page x");
        eq(422f, point[1], "page y");
        String search = "https://www.google.com/search?q=";
        eq(search + "naver", BrowserAddress.normalize("naver"), "single word");
        eq(search + "seoul+weather", BrowserAddress.normalize("seoul weather"), "query");
        eq(search + "%EC%84%9C%EC%9A%B8+%EB%82%A0%EC%94%A8", BrowserAddress.normalize("서울 날씨"), "Korean");
        eq("https://192.168.1.5:8080", BrowserAddress.normalize("192.168.1.5:8080"), "LAN");
        eq("https://localhost", BrowserAddress.normalize("localhost"), "send local addresses to policy");
        eq("file:///x", BrowserAddress.normalize("file:///x"), "keep blocked scheme");
        eq("https://example.org", BrowserAddress.normalize(" example.org "), "bare domain");
        eq("https://intranet:8443?q=1", BrowserAddress.normalize("intranet:8443?q=1"), "single-label host");
        eq("https://[2001:db8::1]:443/a", BrowserAddress.normalize("[2001:db8::1]:443/a"), "IPv6");
        eq("javascript:123", BrowserAddress.normalize("javascript:123"), "never turn a script into a host");
        eq("javascript:alert(1)", BrowserAddress.normalize("javascript:alert(1)"), "blocked scheme stays explicit");
        eq("example.org:9443", BrowserAddress.display("https://other.org@example.org:9443/path?q"), "show actual host");
    }
}
