package me.hyunseob.droidpod.browser;

/**
 * The managed browser on a phone that cannot run one. Session state still
 * works, so that the owner can end or clear what an earlier version left.
 */
public final class UnavailableBrowserEngine implements ManagedBrowserEngine {
    private final Availability reason;

    /** {@code reason} is a fixed code, such as {@code android_version}. */
    public UnavailableBrowserEngine(String reason) {
        this.reason = new Availability(false, reason);
    }

    @Override
    public Availability availability() {
        return reason;
    }

    @Override
    public void start(String profile, UrlPolicy policy, Op op) throws BrowserException {
        throw unavailable();
    }

    @Override
    public Tab openTab(String profile, Mode mode, TabListener listener, Op op) throws BrowserException {
        throw unavailable();
    }

    @Override
    public Tab openSurface(SurfaceHost host, String profile, Mode mode, TabListener listener, Op op)
            throws BrowserException {
        throw unavailable();
    }

    @Override
    public void deleteProfile(String profile) {
    }

    private static BrowserException unavailable() {
        return BrowserException.notSent("browser_unavailable", "The managed browser cannot run on this phone.");
    }
}
