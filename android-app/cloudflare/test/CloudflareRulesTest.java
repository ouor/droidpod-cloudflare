package me.hyunseob.droidpod;

public final class CloudflareRulesTest {
    private static final String TOKEN = "eyJhIjoiYWNjb3VudCIsInQiOiJ0dW5uZWwiLCJzIjoic2VjcmV0c2VjcmV0c2VjcmV0In0=";

    public static void main(String[] args) {
        eq("the token alone", TOKEN, CloudflareRules.token("  " + TOKEN + "\n"));
        eq("the install command", TOKEN, CloudflareRules.token("sudo cloudflared service install " + TOKEN));
        eq("the run command", TOKEN, CloudflareRules.token("cloudflared tunnel run --token " + TOKEN + " # x"));
        eq("something else", "", CloudflareRules.token("tskey-auth-abc"));
        eq("cut short", "", CloudflareRules.token("eyJhIjoi"));
        eq("inside another word", "", CloudflareRules.token("abc" + TOKEN));
        eq("nothing", "", CloudflareRules.token(null));

        eq("a name", "phone.example.com", CloudflareRules.hostname(" Phone.Example.com. "));
        eq("a URL", "phone.example.com", CloudflareRules.hostname("https://phone.example.com/mcp"));
        for (String bad : new String[] {null, "", "phone", "1.2.3.4", "a..com", "-a.com", "a_b.com", "a.com:8443",
                "http://a.com", "*.example.com"}) {
            eq("refuses " + bad, "", CloudflareRules.hostname(bad));
        }

        eq("another event", null, CloudflareRules.errorCode("TS_ONLINE"));
        eq("the event", "token_rejected", CloudflareRules.errorCode("TUNNEL_ERROR=token_rejected"));

        // The events as tsfunnel/cloudflare.go sends them.
        BridgeState up = run(null, "MCP_URL=https://phone.example.com/mcp", "FUNNEL_LISTENING",
                "READY Funnel listening on https://phone.example.com/mcp");
        check("up", up.funnelReady && up.tsOnline && up.mcpUrl.equals("https://phone.example.com/mcp"));
        BridgeState lost = run(up, "TS_OFFLINE=tunnel", "TUNNEL_ERROR=edge_unreachable");
        check("a lost network is reconnecting", lost.funnelReady && !lost.tsOnline);
        BridgeState back = run(lost, "TS_ONLINE");
        check("back", back.funnelReady && back.tsOnline && back.tsStartError.isEmpty());
        BridgeState refused = run(up, "TS_OFFLINE=tunnel", "TUNNEL_ERROR=hostname_not_routed");
        check("the owner has to act", !refused.funnelReady && !refused.tsOnline
                && refused.tsStartError.equals("hostname_not_routed"));
        BridgeState fixed = run(refused, "TS_ONLINE");
        check("fixed in the dashboard", fixed.funnelReady && fixed.tsOnline && fixed.tsStartError.isEmpty());
        System.out.println("Cloudflare rules: ok");
    }

    private static BridgeState run(BridgeState from, String... events) {
        if (from == null) BridgeState.update(bs -> {
            bs.funnelReady = false;
            bs.mcpUrl = "";
        });
        BridgeState state = from;
        for (String event : events) {
            state = BridgeState.update(bs -> {
                String code = CloudflareRules.errorCode(event);
                if (code != null) CloudflareRules.apply(bs, code);
                else TsEvents.apply(bs, event, false, 1L);
            });
        }
        // Later runs that start from an earlier state continue from here.
        return state;
    }

    private static void eq(String what, String want, String got) {
        check(what + ": got " + got, want == null ? got == null : want.equals(got));
    }

    private static void check(String what, boolean ok) {
        if (!ok) throw new AssertionError(what);
    }
}
