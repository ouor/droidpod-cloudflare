package me.hyunseob.droidpod.browser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A real Chromium for the tests, spoken to over a pipe as the engine on a phone
 * is spoken to in its own process: the same protocol, the same page scripts.
 */
final class HeadlessChromium implements PageDriver.Cdp, PageDriver.Hand, AutoCloseable {
    private final Process process;
    private final File data;
    private final OutputStream out;
    private final Map<Integer, CompletableFuture<JSONObject>> waiting = new ConcurrentHashMap<>();
    private int last;
    private String session;

    /** The browser to use, or null when this machine has none: CHROME_BIN, the PATH, then the usual places. */
    static File installed() {
        String named = System.getenv("CHROME_BIN");
        if (named != null && !named.isEmpty()) return new File(named);
        List<File> places = new ArrayList<>();
        String path = System.getenv("PATH");
        for (String folder : (path == null ? "" : path).split(File.pathSeparator)) {
            for (String name : new String[] {"chrome-headless-shell", "google-chrome", "google-chrome-stable", "chromium",
                    "chromium-browser"}) {
                places.add(new File(folder, name));
            }
        }
        for (String app : new String[] {"Google Chrome", "Chromium"}) {
            places.add(new File("/Applications/" + app + ".app/Contents/MacOS/" + app));
        }
        // What Playwright has downloaded for other projects.
        for (String cache : new String[] {"Library/Caches/ms-playwright", ".cache/ms-playwright"}) {
            File[] versions = new File(System.getProperty("user.home"), cache).listFiles();
            if (versions == null) continue;
            Arrays.sort(versions);
            for (File version : versions) {
                if (!version.getName().startsWith("chromium_headless_shell-")) continue;
                File[] builds = version.listFiles(File::isDirectory);
                for (File build : builds == null ? new File[0] : builds) {
                    places.add(new File(build, "chrome-headless-shell"));
                    places.add(new File(build, "headless_shell"));
                }
            }
        }
        for (File place : places) if (place.canExecute() && place.isFile()) return place;
        return null;
    }

    HeadlessChromium(File browser) throws Exception {
        data = Files.createTempDirectory("droidpod-chromium").toFile();
        // Chromium reads its orders from descriptor 3 and answers on 4.
        process = new ProcessBuilder("/bin/sh", "-c", "exec \"$0\" \"$@\" 3<&0 4>&1 </dev/null >/dev/null 2>&1",
                browser.getPath(), "--headless", "--remote-debugging-pipe", "--no-sandbox", "--disable-gpu",
                "--no-first-run", "--no-default-browser-check", "--disable-background-networking",
                "--user-data-dir=" + data.getPath(), "about:blank").start();
        out = process.getOutputStream();
        Thread reader = new Thread(this::read, "chromium");
        reader.setDaemon(true);
        reader.start();
        String target = send("Target.createTarget", "{\"url\":\"about:blank\"}", null).getString("targetId");
        session = send("Target.attachToTarget", "{\"targetId\":\"" + target + "\",\"flatten\":true}", null)
                .getString("sessionId");
        need("Page.enable", "{}");
        need("Emulation.setDeviceMetricsOverride",
                "{\"width\":1440,\"height\":900,\"deviceScaleFactor\":1,\"mobile\":false}");
    }

    /** Serve a document over CDP on a dedicated test target, without a network request. */
    void serveDocument(String url) throws Exception {
        need("Fetch.enable", "{\"patterns\":[{\"urlPattern\":" + JSONObject.quote(url) + "}]}");
    }

    private void read() {
        try (InputStream in = process.getInputStream()) {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            byte[] part = new byte[64 * 1024];
            for (int n; (n = in.read(part)) >= 0; ) {
                for (int i = 0; i < n; i++) {
                    if (part[i] != 0) {
                        message.write(part[i]);
                        continue;
                    }
                    JSONObject json = new JSONObject(message.toString("UTF-8"));
                    message.reset();
                    if ("Fetch.requestPaused".equals(json.optString("method"))) {
                        // Do not wait for a reply on the reader thread.
                        JSONObject response = new JSONObject().put("requestId", json.getJSONObject("params").getString("requestId"))
                                .put("responseCode", 200).put("body", Base64.getEncoder().encodeToString(
                                        "<title>Awake</title>".getBytes(StandardCharsets.UTF_8)));
                        post("Fetch.fulfillRequest", response.toString(), json.getString("sessionId"));
                        continue;
                    }
                    CompletableFuture<JSONObject> asked = waiting.remove(json.optInt("id"));
                    if (asked != null) asked.complete(json);
                }
            }
        } catch (IOException | JSONException e) {
            // Whoever still waits is told below.
        }
        for (CompletableFuture<JSONObject> asked : waiting.values()) asked.completeExceptionally(new IOException("closed"));
    }

    /** The result, or null when Chromium refused. */
    private JSONObject send(String method, String params, String to) throws Exception {
        return post(method, params, to).get(30, TimeUnit.SECONDS).optJSONObject("result");
    }

    private CompletableFuture<JSONObject> post(String method, String params, String to) throws IOException, JSONException {
        CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        synchronized (this) {
            int id = ++last;
            waiting.put(id, answer);
            JSONObject message = new JSONObject().put("id", id).put("method", method).put("params", new JSONObject(params));
            if (to != null) message.put("sessionId", to);
            out.write((message + "\0").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        return answer;
    }

    JSONObject need(String method, String params) throws Exception {
        JSONObject answer = send(method, params, session);
        if (answer == null) throw new AssertionError(method);
        return answer;
    }

    JSONObject navigationHistory() throws Exception {
        JSONObject reply = post("Page.getNavigationHistory", "{}", session).get(5, TimeUnit.SECONDS);
        JSONObject error = reply.optJSONObject("error");
        if (error != null && "Not attached to an active page".equals(error.optString("message"))) return null;
        return reply.getJSONObject("result");
    }

    /** The old document can still paint, or lose its context, while a navigation commits. */
    boolean documentReady(String url, boolean reload) throws Exception {
        String check = "location.href === " + JSONObject.quote(url);
        if (reload) check += " && document.readyState === 'complete'"
                + " && performance.getEntriesByType('navigation')[0].type === 'reload'";
        JSONObject reply = send("Runtime.evaluate", new JSONObject().put("expression", check).toString(), session);
        return reply != null && reply.getJSONObject("result").optBoolean("value");
    }

    /** Shows a page and waits until it is there. */
    void show(String html) throws Exception {
        String page = "<!doctype html><meta charset=utf-8><title>Test</title>" + html;
        need("Page.navigate", new JSONObject().put("url", "data:text/html;charset=utf-8;base64,"
                + Base64.getEncoder().encodeToString(page.getBytes(StandardCharsets.UTF_8))).toString());
        need("Runtime.evaluate", PageDriver.SHOWN);
        eval("new Promise(done => document.readyState === 'complete' ? done() : addEventListener('load', done))");
    }

    /** Runs a script as the page itself would. */
    Object eval(String script) throws Exception {
        JSONObject answer = need("Runtime.evaluate", new JSONObject().put("expression", script).put("awaitPromise", true)
                .put("returnByValue", true).toString());
        if (answer.has("exceptionDetails")) throw new AssertionError(answer.toString());
        return answer.getJSONObject("result").opt("value");
    }

    @Override
    public String call(String method, String params, boolean commit, Op op) throws BrowserException {
        if (commit) op.commit();
        else op.check();
        try {
            JSONObject answer = send(method, params, session);
            return answer == null ? null : answer.toString();
        } catch (Exception e) {
            throw new AssertionError(method, e);
        }
    }

    @Override
    public PageDriver.Answer ask(String method, String params, Op op) throws BrowserException {
        op.commit();
        try {
            CompletableFuture<JSONObject> answer = post(method, params, session);
            while (true) {
                try {
                    JSONObject told = answer.get(20, TimeUnit.MILLISECONDS);
                    JSONObject result = told.optJSONObject("result");
                    return new PageDriver.Answer(result != null, (result != null ? result : told.getJSONObject("error")).toString());
                } catch (TimeoutException e) {
                    op.check();
                }
            }
        } catch (BrowserException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(method, e);
        }
    }

    @Override
    public void click(int x, int y, Op op) throws BrowserException {
        op.commit();
        try {
            for (String type : new String[] {"mousePressed", "mouseReleased"}) {
                need("Input.dispatchMouseEvent", new JSONObject().put("type", type).put("x", x).put("y", y)
                        .put("button", "left").put("clickCount", 1).toString());
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public void write(String text, Op op) throws BrowserException {
        op.commit();
        try {
            need("Input.insertText", new JSONObject().put("text", text).toString());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public void close() {
        process.destroyForcibly();
        try {
            process.waitFor(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        delete(data);
    }

    private static void delete(File file) {
        File[] inside = Files.isSymbolicLink(file.toPath()) ? null : file.listFiles();
        if (inside != null) for (File each : inside) delete(each);
        file.delete();
    }
}
