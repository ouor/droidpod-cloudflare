package me.hyunseob.droidpod.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.List;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/**
 * What the driver's own scripts find in real pages, above all which fields they
 * take for a password, a code or a card. Needs a Chrome or Chromium on this
 * machine; without one it is skipped, but never on CI.
 */
@RunWith(RobolectricTestRunner.class)
public class PageDriverChromiumTest {
    private static HeadlessChromium page;

    private final PageDriver driver;
    private final Op op = new Op() {
        @Override
        public long deadline() {
            return Long.MAX_VALUE;
        }

        @Override
        public void check() {
        }

        @Override
        public void commit() {
        }
    };

    public PageDriverChromiumTest() throws Exception {
        if (page == null) {
            File browser = HeadlessChromium.installed();
            if (browser == null && System.getenv("CI") == null) assumeTrue("No Chrome or Chromium found", false);
            assertNotNull("CI needs a Chrome or Chromium: set CHROME_BIN", browser);
            page = new HeadlessChromium(browser);
        }
        driver = new PageDriver(page, page);
    }

    @AfterClass
    public static void closeBrowser() {
        if (page != null) page.close();
        page = null;
    }

    @Before
    public void nothingLeft() throws Exception {
        page.show("<p>Nothing here</p>");
    }

    private List<Node> css(String css) throws BrowserException {
        return driver.find(new Locator(null, null, css), 50, op);
    }

    private Node one(String css) throws BrowserException {
        List<Node> found = css(css);
        assertEquals(css, 1, found.size());
        return found.get(0);
    }

    /** What reading the element gives, or the code it was refused with. */
    private String read(String css) throws BrowserException {
        try {
            return driver.readField(one(css), op);
        } catch (BrowserException e) {
            return e.code;
        }
    }

    private String seen() throws BrowserException {
        StringBuilder out = new StringBuilder();
        for (Node node : driver.snapshot(Mode.DESKTOP, 400, op).nodes()) {
            out.append(node.handle() != null ? "*" : "").append(node.role()).append(' ').append(node.name()).append('\n');
        }
        return out.toString();
    }

    private String name(String css) throws BrowserException {
        return one(css).name();
    }

    private static final String KEPT = "Kept-7316";

    private static String typed(String field) {
        return field.replace(">", " value='" + KEPT + "'>");
    }

    /** Fields as sites write them, by the ways they say what they are for. */
    @Test
    public void secretFieldsAreKnownByWhateverNamesThem() throws Exception {
        String[] secret = {
            "<input type=password>", "<input autocomplete=one-time-code>", "<input autocomplete='billing cc-csc'>",
            "<input autocomplete='section-a current-password webauthn' type=text>",
            "<input id=otp1>", "<input id=otp_2>", "<input name=otpInput>", "<input name=smsOtp>", "<input name=userotp>",
            "<input name=totp>", "<input id=ccnum>", "<input name=cc-number>", "<input name=ccNo>", "<input id=cardNumber>",
            "<input id=card_num>", "<input name=cardExpiry>", "<input name=card-exp>", "<input name=expMonth>",
            "<input name=expirationYear>", "<input id=cvv2>", "<input name=securityCode>", "<input name=cvcField>",
            "<input id=pinCode>", "<input id=userPin>", "<input name=PINCode>", "<input id=ssn>", "<input name=ssnLast4>",
            "<input name=verificationCode>", "<input id=authCode>", "<input name=loginPw>", "<input name=user_pass>",
            "<input name=passwd>", "<input name=recovery-code>", "<input name=twoFactor aria-label='2FA token'>",
            "<input placeholder='MM / YY'>", "<input placeholder='One-time code'>", "<input title='Card number'>",
            "<input aria-label='Enter your PIN'>", "<input aria-label='비밀번호'>", "<input placeholder='인증 번호 6자리'>",
            "<input placeholder='카드번호'>", "<input aria-label='请输入验证码'>", "<input aria-label='Contraseña'>",
            "<input aria-label='Código de verificación'>", "<input style='-webkit-text-security:disc'>",
            "<input aria-label='ＰＩＮ'>",
        };
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < secret.length; i++) html.append("<p class=s").append(i).append(">").append(typed(secret[i]));
        page.show(html.toString());
        for (int i = 0; i < secret.length; i++) {
            assertEquals(secret[i], "sensitive_field", read(".s" + i + " > input"));
        }
        assertFalse(seen(), seen().contains("7316"));
    }

    @Test
    public void snapshotStateOmitsCredentials() throws Exception {
        page.show("<input aria-label=Search value=weather><input type=password value=hidden>"
                + "<input autocomplete=one-time-code value=123456><input type=checkbox checked disabled>"
                + "<a href='https://example.org/path'>Go</a>");
        var nodes = driver.snapshot(Mode.DESKTOP, 100, op).nodes();
        assertTrue(nodes.toString(), nodes.stream().anyMatch(n -> "weather".equals(n.value())));
        assertTrue(nodes.stream().noneMatch(n -> n.value() != null && !"weather".equals(n.value())));
        assertTrue(nodes.stream().anyMatch(n -> Boolean.TRUE.equals(n.checked()) && Boolean.TRUE.equals(n.disabled())));
        assertTrue(nodes.stream().anyMatch(n -> "https://example.org/path".equals(n.href())));
        page.eval("document.querySelector('input[type=password]').focus()");
        try {
            driver.checkKey(op);
            throw new AssertionError("typing in password field");
        } catch (BrowserException e) {
            assertEquals("sensitive_field", e.code);
        }
    }

    @Test
    public void ordinaryFieldsAreRead() throws Exception {
        String[] open = {
            "<input type=text name=q>", "<input type=email name=email>", "<input name=shippingAddress>",
            "<input name=spinner>", "<input name=opinion>", "<input name=zipCode>", "<input name=promo-code>",
            "<input name=areaCode>", "<input name=expectedDate>", "<input name=passenger>", "<input name=compass>",
            "<input name=cc aria-label=Cc>", "<input name=occasion>", "<input name=discardNote>", "<input name=orderNumber>",
            "<input name=accessory>", "<input name=experience>", "<input name=postcard>", "<input name=keypad>",
            "<input name=description placeholder='Author name'>", "<input aria-label='배송 번호'>",
            "<input aria-label='密集'>", "<input placeholder='MM/DD/YYYY'>", "<input placeholder='YYYY-MM'>",
        };
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < open.length; i++) html.append("<p class=s").append(i).append(">").append(typed(open[i]));
        page.show(html + "<p>Password rules<p><label>Show password <input id=c type=checkbox checked></label>"
                + "<label><input id=r type=radio name=pay>Credit card</label>");
        for (int i = 0; i < open.length; i++) assertEquals(open[i], KEPT, read(".s" + i + " > input"));
        assertEquals("a switch beside a password holds none", "true", read("#c"));
        assertEquals("nor does a choice", "false", read("#r"));
        assertFalse("what is typed is not in a snapshot all the same", seen().contains("7316"));
        assertFalse("and nobody is asked for a secret", driver.asksForSecret(op));
    }

    @Test
    public void labelsCountWhereverTheyAre() throws Exception {
        page.show("<span id=l1>Verification</span><span id=l2>code</span><input id=a aria-labelledby='l1 l2' value=481516>"
                + "<label for=b>Security code</label><input id=b value=481516>"
                + "<label>Card number <span><input id=c value=481516></span></label>"
                + "<div id=l3 aria-label='One-time password'></div><input id=d aria-labelledby=l3 value=481516>"
                + "<div>Enter the PIN</div><div><input id=e value=481516></div>"
                + "<label>Country <select><option>Passcode Island</select></label>"
                + "<label for=g>City</label><input id=g value=481516>"
                + "<div>Password</div><div><input id=h aria-label=Nickname value=481516></div>");
        for (String field : new String[] {"#a", "#b", "#c", "#d", "#e"}) assertEquals(field, "sensitive_field", read(field));
        assertEquals("Passcode Island", read("select"));
        assertEquals("481516", read("#g"));
        assertEquals("its own name counts, not the text before it", "481516", read("#h"));
    }

    @Test
    public void boxesForOneCharacterEachAreACode() throws Exception {
        String box = "<input maxlength=1 value=7>";
        page.show("<div id=code>" + box.repeat(6) + "</div><form><div><p><input id=initial maxlength=1 value=K></div></form>");
        assertEquals("sensitive_field", driverRead(css("#code input").get(3)));
        assertEquals("K", read("#initial"));
        assertTrue(driver.asksForSecret(op));
    }

    private String driverRead(Node node) {
        try {
            return driver.readField(node, op);
        } catch (BrowserException e) {
            return e.code;
        }
    }

    @Test
    public void editableTextIsAField() throws Exception {
        page.show("<div id=otp contenteditable role=textbox aria-label='Enter OTP'><b id=in>481516</b></div>"
                + "<p id=by>Verification code</p><div id=t contenteditable aria-labelledby=by>481516</div>"
                + "<section id=around>Hello <span contenteditable aria-label=PIN>481516</span></section>"
                + "<h1 id=h contenteditable>Draft 2342</h1>"
                + "<div id=note contenteditable aria-label=Note><a href='#x' id=link>Draft 2342</a></div>");
        for (String field : new String[] {"#otp", "#in", "#t", "#around"}) {
            assertEquals(field, "sensitive_field", read(field));
        }
        assertEquals("Draft 2342", read("#note"));
        String seen = seen();
        assertFalse(seen, seen.contains("4815"));
        assertFalse("a heading somebody types into is a field as well: " + seen, seen.contains("2342"));
        assertTrue(seen, seen.contains("*textbox Enter OTP\n"));
        assertEquals("", name("#h"));
        assertEquals("", name("#link"));
        assertTrue(driver.asksForSecret(op));
    }

    /** The same rule for everything around a field: a snapshot, a search by name and one by selector. */
    @Test
    public void nothingAroundAFieldTellsWhatItHolds() throws Exception {
        page.show("<button id=b><span>Send</span> <input aria-label=Amount value=481516></button>"
                + "<a id=a href='#x'>Reply <span contenteditable aria-label=Text>481516</span></a>"
                + "<div id=o role=option><label>Pick <textarea aria-label=Why>481516</textarea></label></div>"
                + "<h2 id=h>Pay <input aria-label=Sum value=481516></h2>"
                + "<input id=code autocomplete=one-time-code value=481516>"
                + "<button id=ref aria-labelledby='code'>Resend</button>"
                + "<button id=desc aria-label='Your code is 481 516'>Copy</button>"
                + "<button id=ok>Continue</button><h3 id=plain>Plain</h3>");
        String seen = seen();
        assertFalse(seen, seen.replace(" ", "").contains("481516"));
        for (Node node : css("button,a,[role=option],h2,h3,input,textarea,span,label,div")) {
            assertFalse(node.role() + " " + node.name(), node.name().replace(" ", "").contains("4815"));
        }
        assertEquals("Send", name("#b"));
        assertEquals("Reply", name("#a"));
        assertEquals("", name("#ref"));
        assertEquals("", name("#desc"));
        assertEquals("Continue", name("#ok"));
        assertEquals("Pay", name("#h"));
        assertEquals("Plain", name("#plain"));
        assertTrue(seen, seen.contains("*button Send\n") && seen.contains("*button Continue\n"));
        assertEquals("by name as well", 1, driver.find(new Locator("button", "Send", null), 5, op).size());
        assertEquals(0, driver.find(new Locator("button", "481516", null), 5, op).size());
    }

    /** Code fields that are drawn by the page: an invisible input on top of a box for each character. */
    @Test
    public void textThatRepeatsASecretIsOne() throws Exception {
        String slot = "<div class=slot style='width:40px;height:40px;float:left'>";
        page.show("<div id=group style='position:relative;width:240px;height:40px'>"
                + slot + "4</div>" + slot + "8</div>" + slot + "1</div>" + slot + "5</div>" + slot + "1</div>" + slot + "6</div>"
                + "<input id=code autocomplete=one-time-code value=481516 style='position:absolute;inset:0;width:240px;"
                + "height:40px;opacity:0;padding:0;border:0'></div>"
                + "<p id=copy>We got 481 516.</p><p id=other>Order 8 of 1</p>"
                + "<div style='position:relative;width:300px;height:40px'><input type=password id=pw value=hunter22 "
                + "style='width:300px;height:40px'><label for=pw id=float style='position:absolute;left:8px;top:8px'>Password</label></div>");
        assertEquals("sensitive_field", read("#group"));
        for (Node slotNode : css(".slot")) assertEquals("sensitive_field", driverRead(slotNode));
        assertEquals("sensitive_field", read("#copy"));
        assertEquals("other digits are just digits", "Order 8 of 1", read("#other"));
        assertEquals("a label on top of its field is a label", "Password", read("#float"));
        String seen = seen();
        assertFalse(seen, seen.contains("481") || seen.contains("text 4") || seen.contains("text 8 1"));
        assertTrue(seen, seen.contains("text Order 8 of 1\n"));
        assertFalse(seen, seen.contains("hunter"));
    }

    @Test
    public void shadowTreesHideNothing() throws Exception {
        page.show("<x-login id=host></x-login><p id=after>After</p>");
        page.eval("(() => { const root = document.getElementById('host').attachShadow({mode: 'open'});"
                + "root.innerHTML = '<p>Sign in</p><input id=otp1 value=481516><p>481516</p>'; })()");
        String seen = seen();
        assertFalse(seen, seen.contains("481516"));
        assertTrue(seen, seen.contains("text Sign in\n"));
        assertTrue(driver.asksForSecret(op));
    }

    @Test
    public void pagesThatAskForASecretAreNotPictured() throws Exception {
        String[] asks = {
            "<form><input type=email><input type=password></form>",
            "<div style='height:5000px'></div><input name=otp1>",
            "<input id=ccnum>", "<input name=cardExpiry>",
            "<p id=x>Enter the verification code</p><div contenteditable aria-labelledby=x>&nbsp;</div>",
            "<input autocomplete=one-time-code style='opacity:0'>",
            "<iframe srcdoc='<input type=password>' width=300 height=200></iframe>",
            "<iframe src='data:text/html,<input>' title='Secure card number input frame' width=300 height=40></iframe>",
            "<iframe src='data:text/html,<input>' name=checkout-frame width=300 height=40></iframe>",
        };
        for (String html : asks) {
            page.show(html);
            assertTrue(html, driver.asksForSecret(op));
        }
        String[] fine = {
            "<form><input name=q><select><option>Password</option></select><button>Sign in</button></form>",
            "<div style='display:none'><input type=password></div>",
            "<input type=password style='visibility:hidden'><p>Forgot your password?</p>",
            "<iframe srcdoc='<p>Password reset</p>' width=300 height=200></iframe>",
            "<iframe src='data:text/html,<p>Ad' title='Advertisement' width=300 height=200></iframe>",
            "<iframe src='data:text/html,x' title='Secure payment controller' width=0 height=0 style='border:0'></iframe>",
        };
        for (String html : fine) {
            page.show(html);
            assertFalse(html, driver.asksForSecret(op));
        }
    }

    @Test
    public void pointerCuesUseViewportCoordinates() throws Exception {
        page.show("<input id=q style='position:absolute;left:20px;top:30px;width:120px;height:40px;box-sizing:border-box'>"
                + "<div style='height:3000px'></div>");
        java.util.ArrayList<String> events = new java.util.ArrayList<>();
        PageDriver visual = new PageDriver(page, new PageDriver.Hand() {
            @Override public void click(int x, int y, Op op) throws BrowserException {
                events.add(x + "," + y + ",0");
                page.click(x, y, op);
            }
            @Override public void write(String text, Op op) throws BrowserException { page.write(text, op); }
            @Override public void point(int x, int y, int scroll) { events.add(x + "," + y + "," + scroll); }
        });
        visual.click(Mode.DESKTOP, one("#q"), op);
        visual.type(one("#q"), "test", false, op);
        assertTrue(visual.scroll(true, null, op));
        Object center = page.eval("Math.floor((visualViewport ? visualViewport.width * visualViewport.scale : innerWidth) / 2)"
                + " + ',' + Math.floor((visualViewport ? visualViewport.height * visualViewport.scale : innerHeight) / 2) + ',1'");
        assertEquals(List.of("80,50,0", "80,50,0", center), events);
    }

    @Test
    public void pasteInsertsAtSelectionAndFiresNativeInputEvenInPasswordFields() throws Exception {
        page.show("<input id=a value=abc><input type=password id=b><textarea id=c></textarea>"
                + "<script>window.events=[]; document.addEventListener('input', e => {"
                + "if (e.isTrusted) events.push(e.target.id)})</script>");
        page.eval("a.focus(); a.setSelectionRange(1,2)");
        driver.paste(null, () -> "한", true, op);
        assertEquals(true, page.eval("a.value === 'a한c'"));
        driver.paste(one("#b"), () -> KEPT, false, op);
        driver.paste(null, () -> "!", false, op);
        assertEquals(true, page.eval("b.value === '" + KEPT + "!'"));
        assertEquals("sensitive_field", read("#b"));
        driver.paste(one("#c"), () -> "hello", true, op);
        assertEquals(true, page.eval("c.value === 'hello' && events.join(',') === 'a,b,b,c'"));
    }

    @Test
    public void pasteDoesNotFollowFocusOrARepurposedNodeDuringClipboardAccess() throws Exception {
        page.show("<input id=a aria-label=Original><input id=b>");
        page.eval("a.focus()");
        for (boolean explicit : List.of(false, true)) {
            Node node = explicit ? one("#a") : null;
            BrowserException failure = org.junit.Assert.assertThrows(BrowserException.class,
                    () -> driver.paste(node, () -> {
                        driver.evaluate(explicit ? "a.setAttribute('aria-label','Changed')" : "b.focus()",
                                null, 1024, 5000, op);
                        return KEPT;
                    }, true, op));
            assertEquals(explicit ? "stale_ref" : "not_editable", failure.code);
        }
        assertEquals(true, page.eval("!a.value && !b.value"));
    }

    @Test
    public void pasteChecksTheActualEditorBeforeAndAfterFocus() throws Exception {
        page.show("<input type=password id=p><input autocomplete=one-time-code id=o>"
                + "<input autocomplete=cc-number id=c><input id=r readonly><button id=b>Go</button>"
                + "<input id=f onfocus='p.focus()'><input id=t onfocus='this.type=&quot;password&quot;'>");
        for (String id : List.of("p", "o", "c", "r", "b")) {
            page.eval("document.getElementById('" + id + "').focus()");
            for (boolean explicit : List.of(false, true)) {
                Node node = explicit ? one("#" + id) : null;
                BrowserException e = org.junit.Assert.assertThrows(BrowserException.class,
                        () -> driver.paste(node, () -> { throw new AssertionError("read clipboard"); }, true, op));
                assertEquals(id, "rb".contains(id) ? "not_editable" : "sensitive_field", e.code);
            }
        }
        for (String id : List.of("f", "t")) {
            Node node = one("#" + id);
            BrowserException e = org.junit.Assert.assertThrows(BrowserException.class,
                    () -> driver.paste(node, () -> KEPT, true, op));
            assertEquals(id.equals("f") ? "not_editable" : "sensitive_field", e.code);
            assertFalse(e.getMessage().contains(KEPT));
        }
        assertEquals(true, page.eval("[...document.querySelectorAll('input')].every(e=>!e.value)"));
    }

    @Test
    public void actingStillWorks() throws Exception {
        page.show("<input id=pw type=password aria-label=Password><button id=b onclick='this.textContent=pw.value'>Go</button>"
                + "<input id=q aria-label=Search>");
        driver.type(driver.find(new Locator("textbox", "Search", null), 2, op).get(0), "한글 a", false, op);
        assertEquals("한글 a", read("#q"));
        BrowserException blocked = org.junit.Assert.assertThrows(BrowserException.class,
                () -> driver.type(one("#pw"), "never written", true, op));
        assertEquals("sensitive_field", blocked.code);
        assertEquals(BrowserException.Outcome.NOT_SENT, blocked.outcome);
        assertEquals("", page.eval("pw.value"));
        driver.type(one("#pw"), "hunter22", false, op);
        assertEquals("hunter22", page.eval("pw.value"));
        driver.click(Mode.DESKTOP, one("#b"), op);
        driver.settle(op);
        assertEquals("the click has arrived", "hunter22", page.eval("b.textContent"));
        assertEquals("sensitive_field", read("#b"));
        assertEquals("", name("#b"));
        assertFalse(seen(), seen().contains("hunter22"));
    }

    @Test
    public void clicksPassThroughPointerEventsNoneOwnPseudoElementsAndWrapperLabels() throws Exception {
        page.show("""
                <style>
                  .spin { position: relative; width: 220px; }
                  .spin::after { content: ''; position: absolute; inset: 0; pointer-events: none; z-index: 2; }
                  #own { position: relative; width: 160px; height: 40px; }
                  #own::after { content: ''; position: absolute; inset: 0; }
                  #buyCard { position: relative; cursor: pointer; width: 160px; height: 40px; }
                  #buyCard::after { content: ''; position: absolute; inset: 0; }
                  #peWrap { cursor: pointer; width: 160px; height: 40px; }
                  #peSpan { pointer-events: none; }
                  #blockedWrap { position: relative; width: 160px; height: 40px; }
                  #cover { position: absolute; inset: 0; z-index: 5; }
                </style>
                <div class=spin>
                  <button id=email onclick="window.hit.push('email')"><span>Continue with email</span></button>
                </div>
                <button id=own onclick="window.hit.push('own')">Own pseudo</button>
                <button id=ceFalse aria-label="Save item" onclick="window.hit.push('ceFalse')">
                  <span contenteditable=false>Save</span>
                </button>
                <div id=buyCard onclick="window.hit.push('buyCard')"><div id=cancelChild onclick="window.hit.push('cancelChild')">Cancel</div></div>
                <div id=peWrap onclick="window.hit.push('peWrap')"><span id=peSpan>Pass through label</span></div>
                <div id=blockedWrap>
                  <button id=blocked onclick="window.hit.push('blocked')">Covered</button>
                  <div id=cover></div>
                </div>
                <div id=clipBox style="position:relative;overflow:clip;cursor:pointer;height:20px;width:160px">
                  <div style="height:120px"></div>
                  <div id=clipped style="cursor:pointer" onclick="window.hit.push('clipped')"><span>Clipped</span></div>
                </div>
                <style>#clipBox::after { content: ''; position: absolute; inset: 0; }</style>
                <div id=ariaCard style="position:relative;cursor:pointer;width:160px;height:40px" onclick="window.hit.push('ariaCard')">
                  <div id=ariaCheck role=checkbox onclick="window.hit.push('ariaCheck')">Check me</div>
                </div>
                <div id=ariaCard2 style="position:relative;cursor:pointer;width:160px;height:40px" onclick="window.hit.push('ariaCard')">
                  <div id=ariaFallback role="switch checkbox" onclick="window.hit.push('ariaFallback')">Toggle</div>
                </div>
                <div id=ariaCard3 style="position:relative;cursor:pointer;width:160px;height:40px" onclick="window.hit.push('ariaCard')">
                  <div id=ariaUpper role=" CHECKBOX " onclick="window.hit.push('ariaUpper')">Upper</div>
                </div>
                <style>#ariaCard::after,#ariaCard2::after,#ariaCard3::after { content: ''; position: absolute; inset: 0; }</style>
                <div style="position:relative;width:160px;height:40px">
                  <button id=underForm style="width:160px;height:40px" onclick="window.hit.push('underForm')">Under</button>
                  <form style="position:absolute;inset:0;margin:0"><output name=element style="display:block;width:160px;height:40px"></output></form>
                </div>
                <div id=ceHost contenteditable=true style="width:160px;height:40px" onclick="window.hit.push('ceHost')">
                  <span>Editable child</span>
                </div>
                <button id=ceInner style="padding:0;border:0;width:160px;height:40px" onclick="window.hit.push('ceInner')">
                  <span contenteditable=true style="display:block;width:160px;height:40px">Inner edit</span>
                </button>
                <script>window.hit = [];</script>""");
        driver.click(Mode.DESKTOP, one("#email"), op);
        driver.click(Mode.DESKTOP, one("#own"), op);
        assertEquals("Save item", name("#ceFalse"));
        driver.click(Mode.DESKTOP, one("#ceFalse"), op);
        driver.click(Mode.DESKTOP, one("#ceHost"), op);
        Node peNode = driver.snapshot(Mode.DESKTOP, 100, op).nodes().stream()
                .filter(n -> "Pass through label".equals(n.name())).findFirst().orElseThrow();
        driver.click(Mode.DESKTOP, peNode, op);
        driver.settle(op);
        assertEquals("email,own,ceFalse,ceHost,peWrap", page.eval("window.hit.join(',')"));
        for (String blockedId : List.of("#blocked", "#clipped", "#buyCard > #cancelChild", "#ariaCheck", "#ariaFallback", "#ariaUpper", "#underForm", "#ceInner")) {
            BrowserException ex = org.junit.Assert.assertThrows(blockedId, BrowserException.class,
                    () -> driver.click(Mode.DESKTOP, one(blockedId), op));
            assertEquals(blockedId, "obscured", ex.code);
        }
        assertEquals("refused targets never fired parent handlers",
                "email,own,ceFalse,ceHost,peWrap", page.eval("window.hit.join(',')"));
    }

    @Test
    public void pannedMobileVisualViewportRemainsClickable() throws Exception {
        page.need("Emulation.setDeviceMetricsOverride",
                "{\"width\":390,\"height\":844,\"deviceScaleFactor\":1,\"mobile\":true}");
        try {
            page.show("""
                    <meta name=viewport content="width=1000,initial-scale=1">
                    <div style="width:1000px;height:3000px;position:relative">
                      <button id=far style="position:absolute;left:650px;top:1693px;width:100px;height:100px"
                              onclick="window.farHit=true">Far</button>
                    </div>""");
            driver.click(Mode.MOBILE, one("#far"), op);
            driver.settle(op);
            assertEquals(true, page.eval("window.farHit === true"));
            // Verify visual viewport was actually panned away from (0,0).
            assertTrue((Boolean) page.eval("visualViewport.offsetLeft > 0 && visualViewport.offsetTop > 0"));
        } finally {
            page.need("Emulation.setDeviceMetricsOverride",
                    "{\"width\":1440,\"height\":900,\"deviceScaleFactor\":1,\"mobile\":false}");
        }
    }

    @Test
    public void contenteditableElementsWithValuePropertyTakeText() throws Exception {
        page.show("<ul><li id=li contenteditable=true>old</li></ul>"
                + "<button id=btn contenteditable=true>old2</button>");
        driver.type(one("#li"), "updated", false, op);
        assertEquals("updated", page.eval("li.textContent"));
        driver.type(one("#btn"), "renamed", false, op);
        assertEquals("renamed", page.eval("btn.textContent"));
    }

    private static JSONObject historyAt(int index) throws Exception {
        return historyAt(index, false);
    }

    private static JSONObject historyAt(int index, boolean reload) throws Exception {
        long until = System.nanoTime() + 5_000_000_000L;
        do {
            // Chromium can reject a history query while changing renderers.
            JSONObject history = page.navigationHistory();
            if (history != null && history.getInt("currentIndex") == index) {
                // currentIndex includes a pending traversal. Reloading before the
                // renderer commits it can cancel the traversal and reload the old URL.
                String url = history.getJSONArray("entries").getJSONObject(index).getString("url");
                if (page.documentReady(url, reload)) return history;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < until);
        throw new AssertionError("Chromium did not reach the expected history entry");
    }

    private static CefriumBrowserEngine.BootstrapHistory bootstrapHistory() throws Exception {
        page.need("Page.navigate", "{\"url\":\"about:blank\"}");
        page.need("Runtime.evaluate", PageDriver.SHOWN);
        // Isolate the fixture from this test class's shared tab.
        page.need("Page.resetNavigationHistory", "{}");
        var history = new CefriumBrowserEngine.BootstrapHistory();
        history.installed();
        return history;
    }

    @Test
    public void reloadOfRestoredHistoryEntryPreservesBackAndForward() throws Exception {
        // Desktop Chromium exposes navigation entries over CDP. The opaque
        // Cefrium byte[] API itself is Android-only.
        bootstrapHistory();
        page.show("<p id=original>First</p>");
        page.eval("history.pushState({}, '', '#second'); history.pushState({}, '', '#third')");
        var entries = historyAt(3).getJSONArray("entries");
        int saved = entries.getJSONObject(2).getInt("id");
        page.need("Page.navigateToHistoryEntry", new JSONObject().put("entryId", saved).toString());
        historyAt(2);
        page.need("Page.reload", "{}");
        historyAt(2, true);
        assertEquals("#second", page.eval("location.hash"));
        page.eval("history.back()");
        historyAt(1);
        assertEquals("", page.eval("location.hash"));
        page.eval("history.forward()");
        historyAt(2);
        assertEquals("#second", page.eval("location.hash"));
        page.eval("history.forward()");
        historyAt(3);
        assertEquals("#third", page.eval("location.hash"));
    }

    @Test
    public void scriptBackFromFirstPageRecoversWithoutErasingForwardHistory() throws Exception {
        var history = bootstrapHistory();
        page.show("<p id=first>First</p>");
        assertEquals(2, page.eval("history.length"));
        page.eval("history.pushState({}, '', '#later'); history.back()");
        historyAt(1);
        // Let evaluate answer before navigating away destroys its execution context.
        page.eval("void setTimeout(() => history.back(), 30)");
        JSONObject blank = historyAt(0);
        var entries = blank.getJSONArray("entries");
        assertEquals(3, entries.length());
        String first = entries.getJSONObject(0).getString("url");
        JSONObject next = entries.getJSONObject(1);
        String url = next.getString("url");
        assertFalse(history.restore(0, first, url, (u, doc) -> "protected_ui"));
        // The headless fixture uses a data URL in place of an allowed HTTPS page.
        ManagedBrowserEngine.UrlPolicy policy = (u, doc) -> u.equals(url) && doc ? null : "blocked_scheme";
        assertTrue(history.restore(blank.getInt("currentIndex"), first, url, policy));
        assertFalse(history.restore(0, first, url, policy));
        page.need("Page.navigateToHistoryEntry", new JSONObject().put("entryId", next.getInt("id")).toString());
        historyAt(1);
        page.need("Runtime.evaluate", PageDriver.SHOWN);
        assertEquals(true, page.eval("location.href !== 'about:blank' && !!document.querySelector('#first')"));
        assertFalse(history.restore(1, first, url, policy));
        history.stop();
        assertFalse(history.restore(0, first, url, policy));
        page.eval("history.forward()");
        historyAt(2);
        assertEquals("#later", page.eval("location.hash"));
    }

    @Test
    public void backOnEveryPageShowGetsOnlyOneRecovery() throws Exception {
        var history = bootstrapHistory();
        // Let the test observe each commit before the page's timer fires, even on a slow CI host.
        page.show("""
                <p>Back</p><script>
                  onpageshow = () => {
                    const back = () => {
                      if (!window.observed) return setTimeout(back, 10);
                      delete window.observed;
                      history.back();
                    };
                    setTimeout(back, 50);
                  };
                </script>""");
        page.eval("window.observed = true");
        JSONObject blank = historyAt(0);
        JSONObject target = blank.getJSONArray("entries").getJSONObject(1);
        String next = target.getString("url");
        ManagedBrowserEngine.UrlPolicy policy = (u, doc) -> u.equals(next) && doc ? null : "blocked_scheme";
        String first = blank.getJSONArray("entries").getJSONObject(0).getString("url");
        assertTrue(history.restore(0, first, next, policy));
        page.need("Page.navigateToHistoryEntry", new JSONObject().put("entryId", target.getInt("id")).toString());
        // The commit at index 1 is the recovery itself, even when a viewer also polls it.
        assertFalse(history.restore(historyAt(1).getInt("currentIndex"), first, next, policy));
        page.need("Runtime.evaluate", PageDriver.SHOWN);
        page.eval("window.observed = true");
        assertFalse(history.restore(historyAt(0).getInt("currentIndex"), first, next, policy));
        assertFalse(history.restore(0, first, next, policy));
    }

    @Test
    public void aBusyPageIsWaitedFor() throws Exception {
        page.show("<p id=p>0</p>");
        page.eval("void setTimeout(() => { const until = Date.now() + 400; while (Date.now() < until); p.textContent = 'done'; })");
        driver.settle(op);
        assertEquals("done", page.eval("p.textContent"));
    }

    private static final int KB = 1024;

    private Reply evaluate(String script, String arg) throws BrowserException {
        return driver.evaluate(script, arg, 64 * KB, 5_000, op);
    }

    private void gives(String json, String script, String arg) throws BrowserException {
        Reply reply = evaluate(script, arg);
        assertEquals(script + ": " + reply.message(), "", reply.error());
        assertEquals(script, json, reply.json());
    }

    private void fails(String message, String script, String arg) throws BrowserException {
        Reply reply = evaluate(script, arg);
        assertEquals(script, "evaluate_failed", reply.error());
        assertTrue(script + ": " + reply.message(), reply.message().contains(message));
        assertFalse(reply.message(), reply.message().contains(" at "));
    }

    @Test
    public void scriptsRunInThePage() throws Exception {
        page.show("<h1 class=t>Total</h1><script>var total = {sum: 3, of: ['a']}; let f = 5, s = 6;</script>");
        gives("\"Test\"", "document.title", null);
        gives("\"Test\"", " document.title ;\n", null);
        gives("\"Test\"", "document.title // the title", null);
        gives("{\"sum\":3,\"of\":[\"a\"]}", "total", null);
        gives("11", "f + s", null);
        gives("\"Total\"", "(sel) => document.querySelector(sel)?.textContent", "\"h1.t\"");
        gives("3", "function(x) { return x + 1 }", "2");
        gives("2", "x => x; // trailing await", "2");
        gives("3", "function f(x){return x}; /* comment */", "3");
        gives(JSONObject.quote("https://test/await"), "'https://test/await'; /* trailing */", null);
        gives("[1,{\"b\":null}]", "x => x", "[1,{\"b\":null}]");
        gives("\"undefined\"", "x => typeof x", null);
        gives("\"object\"", "x => typeof x", "null");
        String odd = "\u2028</script>'\"`${1}\\n\n";
        assertEquals(odd, new JSONObject("{\"was\":" + evaluate("x => x", JSONObject.quote(odd)).json() + "}").getString("was"));
        gives("[\"__proto__\"]", "x => Object.keys(x)", "{\"__proto__\":1}");
        gives("null", "document.querySelector('table')", null);
        gives(null, "undefined", null);
        gives(null, "() => {}", null);
        gives("null", "0 / 0", null);
        gives("{\"a\":1}", "{a: 1}", null);
        // What a script sets stays for the next one, and for the page.
        gives("7", "() => { window.kept = 7; return kept }", null);
        gives("7", "kept", null);
        assertEquals(7, page.eval("kept"));
    }

    @Test
    public void regularExpressionsAndTemplateSubstitutionsStayIntact() throws Exception {
        page.show("<script>let url='https://test', path='a/b', s=\"it'\", f=async()=>3;</script>");
        gives("\"test\"", "url.replace(/^https?:\\/\\//, '')", null);
        gives("[\"a\",\"b\"]", "path.split(/\\//)", null);
        gives("\"v=3\"", "`v=${await f()}`", null);
        gives("\"it3\"", "s.replace(/'/g,'') + (await f())", null);
        gives("2", "x => x; // trailing", "2");
        gives("3", "function f(x){return x}; /* comment */", "3");
        gives("2", "12 / (await f()) / 2", null);
        gives("[3]", "[...await Promise.resolve([3])]", null);
        gives("\"v=3\"", "`v=${({a:`${await f()}`}).a}`", null);
    }

    @Test
    public void promisesAreWaitedFor() throws Exception {
        gives("4", "new Promise(done => setTimeout(() => done(4), 30))", null);
        gives("5", "async (x) => { await new Promise(done => setTimeout(done, 30)); return x + 1 }", "4");
        gives("6", "await Promise.resolve(6)", null);
        gives("7", "(await Promise.resolve({a: 7})).a", null);
        gives("8", "await Promise.resolve(x => x + 1)", "7");
        gives("\"await\"", "'await'", null);
        gives("[1,2]", "Promise.all([1, Promise.resolve(2)])", null);
        fails("late", "new Promise((done, fail) => setTimeout(() => fail(new Error('late')), 30))", null);
        fails("plain", "async () => { throw 'plain' }", null);
    }

    @Test
    public void whatAScriptThrowsIsToldAndLeavesThePageAlone() throws Exception {
        fails("Error: no such order", "() => { throw new Error('no such order') }", null);
        fails("ReferenceError: nothing is not defined", "nothing.here", null);
        fails("TypeError", "document.querySelector('table').rows", null);
        fails("SyntaxError", "const a = 1; a", null);
        fails("SyntaxError", "", null);
        fails("takes no arg", "document.title", "1");
        fails("BigInt", "10n", null);
        Reply symbol = evaluate("Symbol('x')", null);
        assertTrue(symbol.toString(), symbol.json() == null);
        gives("1", "1", null);
    }

    @Test
    public void aStrictPageRunsThemToo() throws Exception {
        page.show("<meta http-equiv=Content-Security-Policy content=\"default-src 'none'; require-trusted-types-for 'script'\">");
        gives("2", "x => x + 1", "1");
    }

    @Test
    public void resultsAreBounded() throws Exception {
        assertEquals(64 * KB, evaluate("'x'.repeat(" + (64 * KB - 2) + ")", null).json().length());
        assertEquals("output_too_large", evaluate("'x'.repeat(" + (64 * KB - 1) + ")", null).error());
        assertEquals("output_too_large", evaluate("'한'.repeat(22000)", null).error());
        assertEquals("output_too_large", evaluate("'x'.repeat(50000000)", null).error());
        gives("1", "1", null);
    }

    @Test
    public void aScriptThatNeverEndsIsGivenUp() throws Exception {
        for (String endless : new String[] {"(() => { while (true); })()", "() => { while (true); }"}) {
            Reply ended = driver.evaluate(endless, null, KB, 300, op);
            assertEquals(endless, "evaluate_failed", ended.error());
            assertTrue(ended.message(), ended.message().contains("too long"));
            gives("1", "1", null);
        }
        long until = System.nanoTime() + 300_000_000L;
        Op short_ = new Op() {
            @Override
            public long deadline() {
                return Long.MAX_VALUE;
            }

            @Override
            public void check() throws BrowserException {
                if (System.nanoTime() > until) throw BrowserException.failed("deadline_exceeded", "late");
            }

            @Override
            public void commit() {
            }
        };
        try {
            driver.evaluate("new Promise(() => {})", null, KB, 300, short_);
            throw new AssertionError("it answered");
        } catch (BrowserException e) {
            assertEquals("deadline_exceeded", e.code);
        }
        driver.settle(op);
        gives("1", "1", null);
    }

    @Test
    public void pageNavigateWakesASleeperOnAFreshChromiumTarget() throws Exception {
        var engine = new FakeBrowserEngine();
        var manager = new BrowserSessionManager(engine, new BrowserSessionManager.Host() {
            public long now() { return System.nanoTime() / 1_000_000; }
            public boolean paused() { return false; }
            public boolean disabled() { return false; }
            public boolean isOwnHost(String url) { return false; }
            public boolean sensitiveGuardEnabled() { return true; }
            public String pasteText(long deadline) { throw new AssertionError(); }
            public BrowserSessionManager.Saved load() { return BrowserSessionManager.Saved.NEW; }
            public boolean save(BrowserSessionManager.Saved saved) { return true; }
        });
        var call = new BrowserSessionManager.Call("agent", "", Long.MAX_VALUE, () -> false);
        var first = manager.open(call, "https://sleep.test/old", Mode.DESKTOP);
        call = new BrowserSessionManager.Call("agent", first.task(), Long.MAX_VALUE, () -> false);
        for (int i = 0; i < BrowserSessionManager.MAX_LIVE_TABS; i++) {
            manager.open(call, "https://sleep.test/other", Mode.DESKTOP);
        }
        assertTrue(manager.tabs(call).get(0).sleeping());

        // The manager owns sleep and wake. The new renderer starts on about:blank,
        // like Cefrium's OSR bootstrap, and runs the real PageDriver command.
        try (var fresh = new HeadlessChromium(HeadlessChromium.installed())) {
            String target = "https://wake.test/new";
            fresh.serveDocument(target);
            engine.devTools = new PageDriver(fresh, fresh)::cdp;
            Reply reply = manager.cdp(call, first.page(), "Page.navigate", target,
                    new JSONObject().put("url", target).toString());
            assertEquals("", reply.error());
            JSONObject result = new JSONObject(reply.json());
            assertTrue(result.has("frameId"));
            assertFalse(result.has("errorText"));
            fresh.need("Runtime.evaluate", PageDriver.SHOWN);
            assertEquals(target, fresh.eval("location.href"));
            assertEquals("Awake", fresh.eval("document.title"));
            assertFalse(manager.tabs(call).get(0).sleeping());
            assertEquals(0, engine.last().restored);
            assertFalse(engine.last().done.contains("load"));
        }
    }

    @Test
    public void devToolsMethodsAnswer() throws Exception {
        page.show("<p id=p>Hi</p>");
        JSONObject root = new JSONObject(driver.cdp("DOM.getDocument", "{\"depth\":0}", 256 * KB, op).json());
        int id = root.getJSONObject("root").getInt("nodeId");
        String found = driver.cdp("DOM.querySelector", "{\"nodeId\":" + id + ",\"selector\":\"#p\"}", 256 * KB, op).json();
        assertTrue(found, new JSONObject(found).getInt("nodeId") > 0);
        assertEquals("{}", driver.cdp("DOM.enable", "{}", 256 * KB, op).json());
        Reply unknown = driver.cdp("DOM.noSuchMethod", "{}", 256 * KB, op);
        assertEquals("cdp_failed", unknown.error());
        assertTrue(unknown.message(), unknown.message().contains("noSuchMethod"));
        assertEquals("cdp_failed", driver.cdp("DOM.querySelector", "{}", 256 * KB, op).error());
        String big = "{\"expression\":\"'x'.repeat(300000)\",\"returnByValue\":true}";
        assertEquals("output_too_large", driver.cdp("Runtime.evaluate", big, 256 * KB, op).error());
        assertTrue(driver.cdp("Runtime.evaluate", big, 512 * KB, op).json().length() > 300_000);
    }
}
