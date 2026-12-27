"""Drive the native omnibox, web controls and Android windows of an idle test phone."""
import re
import shlex
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urlsplit

from server import Fixture, options

PACKAGE = "me.hyunseob.droidpod"
ACTIVITY = PACKAGE + "/.BrowserActivity"
LABELS = {}
for path in (Path(__file__).resolve().parents[2] / "android-app/res").glob("values*/strings.xml"):
    for node in ET.parse(path).findall("string"):
        LABELS.setdefault(node.get("name"), set()).add(node.text)


def require(ok, message):
    if not ok:
        raise AssertionError(message)
    return ok


def wait(test, message, timeout=6):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = test()
        if result:
            return result
        time.sleep(.09)
    raise AssertionError(message)


class Phone:
    def __init__(self, serial, site):
        self.adb = ["adb", "-s", serial]
        self.site = site
        self.count = 0

    def shell(self, *args):
        command = shlex.join(map(str, args))
        out = subprocess.run(self.adb + ["shell", command], check=True, timeout=20,
                             text=True, capture_output=True)
        return out.stdout.replace("\r", "")

    def focus(self):
        line = next((s for s in self.shell("dumpsys", "window").splitlines()
                     if "mCurrentFocus=" in s), "")
        return line.replace(PACKAGE + "/" + PACKAGE + ".", PACKAGE + "/.")

    def launch(self):
        self.shell("am", "start", "-W", "-n", PACKAGE + "/.BrowserLauncherActivity")
        wait(lambda: ACTIVITY in self.focus(), "BrowserActivity did not come to the foreground")

    def tree(self):
        # Like the audit prototype, accumulate offsets down the native View hierarchy.
        raw = self.shell("dumpsys", "activity", ACTIVITY).partition("View Hierarchy")[2]
        nodes, stack = [], []
        for line in raw.splitlines():
            match = re.match(r"^(\s*)([\w.$]+)\{\w+ (\S+) \S+ (-?\d+),(-?\d+)-(-?\d+),(-?\d+)", line)
            if not match:
                if nodes and not line.strip():
                    break
                continue
            depth = len(match[1])
            while stack and stack[-1][0] >= depth:
                stack.pop()
            _, x, y, parent = stack[-1] if stack else (0, 0, 0, True)
            left, top, right, bottom = map(int, match.group(4, 5, 6, 7))
            visible = parent and match[3].startswith("V")
            stack.append((depth, x + left, y + top, visible))
            if visible and right > left and bottom > top:
                nodes.append((match[2].split(".")[-1], (left+x, top+y, right+x, bottom+y)))
        return nodes

    def bounds(self, kind):
        return next((rect for name, rect in self.tree() if name == kind), None)

    def xml(self):
        # Android 17's shell does not always have a tty. Keep dumps ephemeral.
        path = self.shell("mktemp").strip()
        try:
            for attempt in range(3):
                require(ACTIVITY in self.focus(), "Not in the test browser")
                try:
                    self.shell("uiautomator", "dump", path)
                    result = self.shell("cat", path)
                    if "<hierarchy" in result:
                        break
                except subprocess.CalledProcessError as exc:
                    if exc.returncode != 137 or attempt == 2:
                        raise
                time.sleep(.4)
        finally:
            self.shell("rm", "-f", path)
        start, end = result.find("<hierarchy"), result.rfind("</hierarchy>")
        require(start >= 0 and end >= start, "Cannot read Android window hierarchy")
        return list(ET.fromstring(result[start:end+12]).iter("node"))

    def native(self, key):
        for node in self.xml():
            for attr in ("text", "content-desc"):
                if node.get(attr) in LABELS[key]:
                    return tuple(map(int, re.findall(r"\d+", node.get("bounds"))))
        raise AssertionError("Android control missing: " + key)

    def address(self):
        return next((n.get("text") for n in self.xml() if n.get("class", "").endswith("EditText")), "")

    def tap(self, rect, x=.5, y=.5, hold=False):
        require(ACTIVITY in self.focus(), "Refusing to tap outside the test browser")
        require(rect and 0 < x < 1 and 0 < y < 1, "Control outside visible bounds")
        a, b, c, d = rect
        pt = round(a+(c-a)*x), round(b+(d-b)*y)
        if hold:
            self.shell("input", "swipe", *pt, *pt, 900)
        else:
            self.shell("input", "tap", *pt)

    def back(self):
        self.shell("input", "keyevent", "BACK")
        time.sleep(.35)

    def omni(self, target):
        self.tap(self.bounds("EditText"))
        time.sleep(.3)
        require(ACTIVITY in self.focus(), "Focus changed while editing the address")
        self.shell("input", "keycombination", "113", "29")  # Ctrl+A
        self.shell("input", "text", target)
        start = time.monotonic()
        self.shell("input", "keyevent", "ENTER")
        return start

    def event(self, start, **fields):
        def find():
            return next((e for e in reversed(self.site.since(start))
                         if all(e.get(k) == v for k, v in fields.items())), None)
        return wait(find, "Missing fixture event for " + str(fields), 9)

    def point(self, control):
        rect = self.bounds("CefriumSurfaceContainer")
        state = self.event(time.monotonic(), type="tick")
        return rect, state["box"][control]

    def web(self, control, hold=False):
        rect, xy = self.point(control)
        start = time.monotonic()
        self.tap(rect, *xy, hold=hold)
        return start

    def toolbar(self, name):
        nodes = self.tree()
        a, b, c, d = next(rect for kind, rect in nodes if kind == "EditText")
        rects = [rect for kind, rect in nodes if kind == "TextView" and rect[0] >= c
                 and rect[1] <= (b+d)/2 <= rect[3]]
        return sorted(rects)[-2 if name == "tabs" else -1]

    def passed(self, label):
        self.count += 1
        print(f"{self.count:02d} PASS  {label}", flush=True)

    def locale(self):
        locale = self.shell("getprop", "persist.sys.locale").strip()
        if not locale:
            locale = self.shell("getprop", "ro.product.locale").strip()
        return require(locale.replace("_", "-"), "No device locale found. Specify --language")

    def languages(self, start, expected):
        locale = None if expected else self.locale()
        values = {}
        for route in ("", "img", "default", "explicit"):
            header = self.event(start, type="request", route=route)["language"]
            values[route] = header
            if route == "explicit":
                ok = header == "fr-FR"
            else:
                ok = header == expected if expected else header and header.split(",")[0].lower() == locale.lower()
            require(ok, f"Unexpected {route or 'document'} Accept-Language {header!r}, expected "
                        + ("fr-FR" if route == "explicit" else expected or locale))
        require(values[""] == values["img"] == values["default"], "Inconsistent default languages")
        self.passed(f"Document, image and fetch {values['']}, explicit fetch fr-FR")

    def mode(self, key, width):
        self.tap(self.toolbar("tabs"))
        self.tap(self.native(key))
        return self.event(time.monotonic(), type="tick", width=width)

    def desktop(self, mobile_width):
        self.mode("browser_desktop_view", 1440)
        for x in (.04, .96):
            rect, (_, y) = self.point("fixed")
            start = time.monotonic()
            self.tap(rect, x, y)
            hit = self.event(start, type="fixed")["detail"]
            require(abs(hit["x"] - x) < .02 and abs(hit["y"] - y) < .02,
                    "Desktop touch missed the viewport edge")
        return self.mode("browser_mobile_view", mobile_width)

    def frame_dialog(self):
        start = self.web("frame")
        texts = {n.get("text") for n in self.xml()}
        require("Fixture frame" in texts, "Frame prompt missing")
        frame, top = (urlsplit(url).netloc for url in (self.site.frame, self.site.base))
        require("http://" + top not in texts, "Prompt falsely attributed to top document")
        actual = "http://" + frame in texts
        require(actual or texts.intersection(LABELS["browser_embedded"]), "No frame attribution")
        self.back()
        self.event(start, type="frameDone")
        return "frame origin" if actual else "embedded content label"

    def repeat_dialog(self):
        start = self.web("repeat")
        self.tap(self.native("browser_stop_dialogs"))
        self.back()
        self.event(start, type="repeated")

    def feedback(self, control, expected):
        # Toasts disappear before a hierarchy dump finishes. Filter on-device and
        # keep only the result of matching our own localized feedback.
        def listen():
            command = ("timeout 7 uiautomator events 2>/dev/null | grep -F TYPE_NOTIFICATION_STATE_CHANGED "
                       f"| grep -F {PACKAGE}")
            out = subprocess.run(self.adb + ["shell", command], text=True, capture_output=True, timeout=12)
            return any(label in out.stdout for label in LABELS[expected])

        with ThreadPoolExecutor(1) as pool:
            result = pool.submit(listen)
            time.sleep(1.75)
            if control == "burst":
                # Chromium can suppress additional window.open calls for the same tap.
                # Give each popup its own gesture within the five-second window.
                for _ in range(3):
                    self.event(self.web(control), type="request", route="burst")
            self.web(control)
            if not result.result():
                require(control == "isp", "Missing feedback for " + control)
                # A device with a registered handler must offer confirmation instead.
                self.native("browser_open_external")
                self.back()

    def tab_control(self, labels):
        self.tap(self.toolbar("tabs"))
        nodes = self.xml()
        node = next(n for n in nodes if n.get("text") in labels)
        self.tap(tuple(map(int, re.findall(r"\d+", node.get("bounds")))))

    def tab_sleep(self):
        # A second document distinguishes a restored navigation stack from a
        # URL-only reload. Four new blank tabs must evict this first renderer.
        before = self.event(self.web("next"), route="next", type="tick")
        for _ in range(4):
            self.tab_control({"+ " + label for label in LABELS["browser_new"]})
            time.sleep(.35)
            self.back()  # hide the keyboard
        self.tab_control({"DroidPod fixture"})
        after = self.event(time.monotonic(), route="next", type="tick")
        require(after["iid"] != before["iid"], "Expected a new renderer after discard")
        self.back()
        self.event(time.monotonic(), route="", type="tick")
        # Close only the four blanks created above. The first row is the fixture.
        for _ in range(4):
            self.tap(self.toolbar("tabs"))
            nodes = self.xml()
            blank = next(n for n in nodes if n.get("text") in LABELS["browser_new"])
            _, top, _, bottom = map(int, re.findall(r"\d+", blank.get("bounds")))
            buttons = [tuple(map(int, re.findall(r"\d+", n.get("bounds")))) for n in nodes
                       if n.get("content-desc") in LABELS["browser_close_tab"]]
            self.tap(next(rect for rect in buttons if rect[1] <= (top + bottom) / 2 <= rect[3]))
            time.sleep(.35)
        self.passed("Five tabs, discard, restore and Back to previous document")

    def complete_load(self):
        start = self.web("slow")
        page = self.event(start, route="hang", type="tick")
        self.event(start, type="request", route="slowimg")
        self.native("browser_stop_loading")
        while time.monotonic() - start < 15:
            require(self.bounds("ProgressBar"), "Progress disappeared before the slow image loaded")
            time.sleep(.6)
        self.event(start, type="loaded", iid=page["iid"])
        wait(lambda: not self.bounds("ProgressBar"), "Progress visible after load finished")
        self.back()
        self.event(time.monotonic(), route="", type="tick")

    def download(self):
        return self.site.name in self.shell("content", "query", "--uri", "content://media/external/downloads",
             "--projection", "_display_name", "--where", f"_display_name='{self.site.name}' AND is_pending=0")

    def cleanup(self):
        # Only after starting at zero, cancelling Close all and proving our page is still live.
        self.event(time.monotonic(), route="hang", type="tick")
        require(self.address() == self.site.base + "hang", "Unexpected address during cleanup")
        self.tap(self.toolbar("tabs"))
        nodes = self.xml()
        require(sum(n.get("content-desc") in LABELS["browser_close_tab"] for n in nodes) == 1
                and any(n.get("text") == "DroidPod fixture" for n in nodes), "Unexpected open tabs")
        self.back()
        self.tap(self.toolbar("menu"))
        self.tap(self.native("browser_close_all"))
        nodes = self.xml()
        require(any(n.get("text") in LABELS["browser_confirm_close"] for n in nodes), "Not a local test turn")
        button = next(n for n in nodes if n.get("resource-id") == "android:id/button1"
                      and n.get("text") in LABELS["browser_close_all"])
        self.tap(tuple(map(int, re.findall(r"\d+", button.get("bounds")))))
        wait(lambda: any(n.get("text") == "0" for n in self.xml()), "Test tab still open")
        self.shell("content", "delete", "--uri", "content://media/external/downloads",
                   "--where", f"_display_name='{self.site.name}'")
        require(not self.download(), "Test download still present")
        self.shell("input", "keyevent", "HOME")
        print("Removed fixture tab and CSV", flush=True)

    def run(self, language):
        self.launch()
        initial = self.xml()
        require(not any(n.get("text") in LABELS["browser_recover"] for n in initial),
                "A previous owner hold is active. The runner never ends a hold.")
        empty = {label.replace("%1$d", "0") for label in LABELS["browser_tabs"]}
        require(any(n.get("text") == "0" or n.get("content-desc") in empty
                    for n in initial), "Start with zero tabs on a dedicated test device")
        require(any(n.get("class", "").endswith("EditText") and n.get("focused") == "true"
                    and n.get("enabled") == "true"
                    for n in initial), "Address field not focused")
        self.passed("Cold start and omnibox focus")
        invalid = "file:///blocked"
        self.omni(invalid)
        require(self.address() == invalid, "Rejected address was erased")
        self.passed("Blocked address retained")
        start = self.omni(self.site.base)
        original = self.event(start, route="", type="tick")
        self.passed(f"Initial URL and live native surface (width={original['width']}, dark={original['dark']})")
        self.languages(start, language)
        self.event(self.web("fixed"), type="fixed")
        original = self.desktop(original["width"])
        self.passed("Mobile bottom control and both desktop bottom corners (1440 CSS px)")
        self.web("field")
        self.shell("input", "text", "test")
        self.event(start, type="input", length=4)
        self.shell("input", "keyevent", "HOME")
        time.sleep(.7)
        self.launch()
        self.event(time.monotonic(), iid=original["iid"], length=4, focused=True)
        self.shell("input", "text", "x")
        self.event(start, type="input", length=5)
        self.passed("Home and launcher preserve form, focus and renderer")
        if "mInputShown=true" in self.shell("dumpsys", "input_method"):
            self.back()
        self.back()
        wait(lambda: ACTIVITY not in self.focus(), "Root Back did not background the task")
        self.launch()
        self.event(time.monotonic(), iid=original["iid"], length=5)
        self.passed("Root Back and launcher preserve form and renderer")
        for button, label in (("al", "alert"), ("co", "confirm"), ("pr", "prompt")):
            start = self.web(button)
            require(any("Fixture " + label in n.get("text", "") for n in self.xml()), label + " not displayed")
            self.back()
            self.event(start, type=label)
            if label == "prompt":
                label += ", " + self.frame_dialog()
                self.repeat_dialog()
                label += " and repeat suppression"
            self.passed(label + " shown and dismissed")
        self.web("file")
        wait(lambda: ACTIVITY not in self.focus(), "File picker did not open")
        self.back()
        wait(lambda: ACTIVITY in self.focus(), "Picker did not return")
        self.passed("File picker and cancellation")
        self.web("image", hold=True)
        self.native("browser_new_link")
        self.native("browser_save_image")
        self.back()
        self.passed("Link and image long press")
        self.event(self.web("fs"), fullscreen=True)
        require(not self.bounds("EditText"), "Toolbar still visible in fullscreen")
        self.back()
        self.event(time.monotonic(), fullscreen=False)
        self.passed("Fullscreen and Back")
        self.event(self.web("push"), type="push")
        require(self.address().endswith("/spa"), "SPA address is stale")
        self.back()
        self.event(time.monotonic(), route="", iid=original["iid"])
        self.passed("SPA address and same-document history")
        self.event(self.web("blank"), route="popup", type="tick")
        self.back()
        self.event(time.monotonic(), route="", iid=original["iid"])
        self.passed("Popup Back selects opener")
        self.tab_sleep()
        start = time.monotonic()
        self.feedback("burst", "browser_popups_blocked")
        self.event(time.monotonic(), route="", type="tick")
        accepted = sum(e.get("type") == "request" and e.get("route") == "burst"
                       for e in self.site.since(start))
        require(accepted == 3, "Expected exactly three popup requests from four gestures")
        self.passed("Popup burst blocked, opener still usable")
        self.web("tel")
        self.native("browser_open_external")
        self.back()
        self.passed("External link asks before leaving")
        for link in ("intent", "empty", "sdk", "ispfallback"):
            self.event(self.web(link), route="fallback", type="tick")
            self.back()
            self.event(time.monotonic(), route="", type="tick")
        self.feedback("isp", "browser_no_app")
        self.passed("Standard, empty, Kakao SDK and ISP intent fallbacks and direct ISP link")
        for control in ("blob", "data"):
            self.feedback(control, "browser_memory_download")
        self.web("dl")
        wait(self.download, "No published download")
        self.passed("Blob and data download feedback and completed attachment in Downloads")
        self.complete_load()
        self.event(self.web("slow"), route="hang", type="tick")
        time.sleep(1)
        require(self.bounds("ProgressBar"), "No loading progress")
        self.back()
        self.event(time.monotonic(), route="", type="tick")
        self.event(self.web("slow"), route="hang", type="tick")
        self.event(self.omni(self.site.base + "next"), route="next", type="tick")
        self.event(self.web("slow"), route="hang", type="tick")
        require(self.bounds("ProgressBar"), "No progress on repeated navigation")
        stop = self.native("browser_stop_loading")
        self.tap(self.toolbar("tabs"))
        wait(lambda: self.bounds("ListView"), "Tab sheet blocked during load", 2)
        self.back()
        self.tap(self.toolbar("menu"))
        wait(lambda: self.bounds("ScrollView"), "Overflow blocked during load", 2)
        self.back()
        require(self.bounds("ProgressBar"), "Progress vanished before Stop")
        self.tap(stop)
        wait(lambda: not self.bounds("ProgressBar"), "Stop did not finish", 2)
        self.passed("16 s image progress until completion, Back, another URL, sheets and Stop")
        self.tap(self.toolbar("menu"))
        self.tap(self.native("browser_close_all"))
        self.native("browser_confirm_close")
        self.back()
        self.event(time.monotonic(), route="hang", type="tick")
        self.passed("Close all asks first and Cancel preserves the page")


def main():
    parser = options()
    parser.add_argument("--serial", required=True, help="An unlocked, dedicated adb device")
    parser.add_argument("--language", help="Exact expected Accept-Language header")
    parser.add_argument("--cleanup", action="store_true", help="Remove the sole fixture tab and CSV after success")
    args = parser.parse_args()
    with Fixture(args.host, args.port) as site, Fixture(args.host, 0) as frame:
        site.frame = frame.base + "frame"
        for server in (site, frame):
            threading.Thread(target=server.serve_forever, daemon=True).start()
        phone = Phone(args.serial, site)
        try:
            phone.run(args.language)
            if args.cleanup:
                phone.cleanup()
        except (AssertionError, KeyError, IndexError, StopIteration, ET.ParseError, subprocess.SubprocessError) as exc:
            print(f"FAIL after {phone.count}/22: {exc or type(exc).__name__}", file=sys.stderr)
            return 1
        finally:
            site.shutdown()
            frame.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
