package me.hyunseob.droidpod;

import me.hyunseob.droidpod.browser.HostNames;

final class SafeUrlsTest {
    static void run() {
        String[] good = {
            "https://login.tailscale.com/a/1a2B3c4D5e",
            "https://login.tailscale.com/admin/dns",
            "https://tailscale.com/kb/1223/funnel",
            "HTTPS://Login.Tailscale.com/a/abc",
        };
        for (String u : good) Check.that(SafeUrls.isTailscale(u), "must be accepted: " + u);

        String[] bad = {
            null, "", "login.tailscale.com/a/abc",
            "http://login.tailscale.com/a/abc",
            "https://login.tailscale.com.evil.example/a/abc",
            "https://evil.example/login.tailscale.com/a/abc",
            "https://eviltailscale.com/a/abc",
            "https://login.tailscale.com@evil.example/a/abc",
            "https://user:pw@login.tailscale.com/a/abc",
            "https://login.tailscale.com:8443/a/abc",
            "https://login.tailscale.com/a/abc\nhttps://evil.example/",
            "https://login.tailscale.com\\@evil.example/",
            "https://login.tailscale.com /a/abc",
            "intent://login.tailscale.com/#Intent;scheme=https;end",
            "javascript:alert(1)//.tailscale.com",
            "file:///data/data/me.hyunseob.droidpod/shared_prefs/droidpod.xml",
            "content://me.hyunseob.droidpod/x",
        };
        for (String u : bad) Check.that(!SafeUrls.isTailscale(u), "must be refused: " + u);
        Check.eq("TS_LOGIN_URL=[url]", SafeUrls.forLog("TS_LOGIN_URL=https://login.tailscale.com/a/1"),
                "a sign-in event must not put the link in logcat");
        Check.eq("[tsnet] go to: [url] or [url]", SafeUrls.forLog(
                "[tsnet] go to: https://login.tailscale.com/a/1 or HTTP://example.org/?secret=1"),
                "tsnet can repeat addresses in untagged output");
        Check.eq("MODE=tailnet", SafeUrls.forLog("MODE=tailnet"), "keep ordinary diagnostics");
        Check.eq("", SafeUrls.tailscaleOrEmpty("https://evil.example/"), "tailscaleOrEmpty drops other links");

        String own = "https://droidpod.tail1234.ts.net/mcp";
        String[] ownPages = {
            "https://droidpod.tail1234.ts.net/manage",
            "https://DroidPod.Tail1234.TS.net./approve?id=x",
            "http://droidpod.tail1234.ts.net:443/oauth/authorize",
            "https://user@droidpod.tail1234.ts.net/",
            "https://evil.example@droidpod.tail1234.ts.net/manage",
            "https:\\\\droidpod.tail1234.ts.net\\manage",
            "https://droid\tpod.tail1234.ts.net/manage",
            "https://droidpod%2Etail1234.ts.net/manage",
            "//droidpod.tail1234.ts.net/manage",
            "droidpod.tail1234.ts.net/manage",
            "  https://droidpod.tail1234.ts.net/  ",
            "https:droidpod.tail1234.ts.net/manage",
            "https:droidpod.tail1234.ts.net/manage?u=https://example.com",
            "//droidpod.tail1234.ts.net/manage?u=https://example.com",
            // Every one of these is the same host to a browser.
            "https://droidpod\u3002tail1234\u3002ts\u3002net/manage",
            "https://droidpod\uff0etail1234.ts.net/manage",
            "https://droidpod\uff61tail1234.ts.net/manage",
            "https://droidpod%E3%80%82tail1234.ts.net/manage",
            "https://droidpod%EF%BC%8Etail1234.ts.net/manage",
            "https://droid\u00adpod.tail1234.ts.net/manage",
            "https://droid%C2%ADpod.tail1234.ts.net/manage",
            "https://droid\u2064pod.tail1234.ts.net/manage",
            "https://droid\u200bpod.tail1234.ts.net/manage",
            "https://droid\ufe0fpod.tail1234.ts.net/manage",
            "https://\uff44roidpod.tail1234.ts.net/manage",
            "https://%EF%BD%84roidpod.tail1234.ts.net/manage",
            // Escaped and plain characters side by side.
            "https://\uff44roid%70od\u3002tail1234.ts.net/manage",
            // Bold, circled and squared letters, and an upper-case one that only folding makes plain.
            "https://\ud835\udc1droidpod.tail1234.ts.net/manage",
            "https://\u24d3roidpod.tail1234.ts.net/manage",
            "https://\ud83c\udd33roidpod.tail1234.ts.net/manage",
            "https://droidpod.tail1234.t\u017f.net/manage",
            "https://droidpod.tail1234.ts.net\u3002/manage",
            "https://x@\uff44roidpod.tail1234.ts.net:443/manage",
        };
        for (String u : ownPages) Check.that(SafeUrls.isOwnHost(u, own), "own page must be refused: " + u);
        String[] others = {
            "https://example.com/droidpod.tail1234.ts.net",
            "https://droidpod.tail1234.ts.net.evil.example/",
            "https://other.tail1234.ts.net/manage",
            "https://example.com/?u=https://droidpod.tail1234.ts.net",
            "mailto:me@droidpod.tail1234.ts.net",
            "https://droidpod\u3002tail1234.ts.net.evil.example/",
            // A Cyrillic letter is another host.
            "https://dr\u043eidpod.tail1234.ts.net/",
            "https://[::1]/",
            "https://%zz/",
            "",
            null,
        };
        for (String u : others) Check.that(!SafeUrls.isOwnHost(u, own), "not an own page: " + u);
        Check.that(!SafeUrls.isOwnHost("https://example.com/", ""), "no own URL yet: nothing is own");
        // The managed browser and the phone's own one go by the same rule.
        for (String u : ownPages) {
            String host = SafeUrls.hostOf(u);
            Check.eq("droidpod.tail1234.ts.net", host, "the plain form of " + u);
            Check.eq(host, HostNames.canonical(host), "and it stays that");
        }
    }
}
