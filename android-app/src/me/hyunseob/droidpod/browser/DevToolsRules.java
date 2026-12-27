package me.hyunseob.droidpod.browser;

import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Which methods of Chromium's DevTools protocol an agent may call on its page.
 *
 * <p>The engine runs in this app's own process and trusts whoever speaks the
 * protocol, so a few methods reach past the page: into the app's private files,
 * other tabs, the whole engine, or a request after its address was checked.
 * Those are refused. What stays within the page is the agent's to use.
 */
final class DevToolsRules {
    private static final Pattern METHOD = Pattern.compile("[A-Z][A-Za-z]{0,49}\\.[a-z][A-Za-z]{0,79}");

    /** These go to the address in their {@code url}, which is checked like any other that is typed. */
    private static final Set<String> NAVIGATES = Set.of("Page.navigate", "Target.createTarget");

    private static final Set<String> DOMAINS = Set.of(
            // The engine as a whole: permissions, downloads into any folder, its end.
            "Browser", "SystemInfo", "Tracing", "Debugger", "HeapProfiler", "Profiler",
            "DOMDebugger", "EventBreakpoints", "Memory", "Preload", "HeadlessExperimental",
            // Tabs that DroidPod does not know of or that are not the task's.
            "Target",
            // Another address for a request that has passed the check, or a port on the phone.
            "Fetch", "Tethering",
            // Whether a site's certificate counts, also while the owner signs in there.
            "Security",
            // Programs and files from the phone, and devices around it.
            "Extensions", "PWA", "Cast", "DeviceAccess");

    private static final Set<String> METHODS = Set.of(
            // Files of the app's, such as its keys, handed to a page.
            "DOM.setFileInputFiles", "Input.dispatchDragEvent", "Page.handleFileChooser",
            "Page.setDownloadBehavior",
            // As Fetch, and a request that is not the page's own.
            "Network.setRequestInterception", "Network.continueInterceptedRequest", "Network.loadNetworkResource",
            // Keep a page responsive when the owner takes over.
            "Page.waitForDebugger", "Emulation.setCPUThrottlingRate",
            "Network.emulateNetworkConditions", "Network.emulateNetworkConditionsByRule", "Network.overrideNetworkState",
            // The owner's tabs are the owner's to close.
            "Page.close", "Page.crash", "Page.setWebLifecycleState", "Page.stopLoading",
            "Page.startScreencast", "Page.printToPDF", "Page.captureSnapshot",
            "Runtime.terminateExecution", "Runtime.setMaxCallStackSizeToCapture",
            "Input.setIgnoreInputEvents", "Emulation.setVirtualTimePolicy", "Emulation.setScriptExecutionDisabled",
            "Emulation.setVisibleSize", "Emulation.setPageScaleFactor", "Emulation.setDisplayFeaturesOverride");

    private DevToolsRules() {
    }

    /** {@code url} is the parameter of this name, or null when there is none or it is not a text. */
    static void requireAllowed(String method, String url, Predicate<String> ownHost) throws BrowserException {
        if (method == null || !METHOD.matcher(method).matches()) {
            throw BrowserException.notSent("invalid_args", "method is the name of a DevTools method, like DOM.getDocument.");
        }
        if (method.equals("Page.captureScreenshot")) {
            throw BrowserException.notSent("unsupported", "Use the screenshot MCP tool with target browser.");
        }
        if (method.endsWith(".setDeviceMetricsOverride") || method.endsWith(".clearDeviceMetricsOverride")) {
            throw BrowserException.notSent("unsupported", "Use page.resize to change the viewport.");
        }
        if (NAVIGATES.contains(method)) BrowserUrls.requireOpenable(url, ownHost);
        if (METHODS.contains(method) || DOMAINS.contains(method.substring(0, method.indexOf('.')))) {
            throw BrowserException.notSent("unsupported",
                    "This DevTools method reaches past the page. Use the functions of page and browser instead.");
        }
    }
}
