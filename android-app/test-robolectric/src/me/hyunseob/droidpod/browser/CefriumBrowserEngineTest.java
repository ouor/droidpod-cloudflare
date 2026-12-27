package me.hyunseob.droidpod.browser;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.List;
import me.hyunseob.droidpod.BrowserActivity;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Tab;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TabListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** Exercise real PageTab callbacks with the native end of the browser replaced. */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = CefriumBrowserEngineTest.Browser.class, instrumentedPackages = "com.cefrium")
public class CefriumBrowserEngineTest {
    @Implements(className = "com.cefrium.CefriumBrowser", isInAndroidSdk = false)
    public static class Browser {
        Runnable onCheck;
        @Implementation protected void __constructor__(int w, int h, float scale,
                @org.robolectric.annotation.ClassName("com.cefrium.CefriumProfile") Object profile) {}
        @Implementation protected boolean isClosed() {
            if (onCheck != null) onCheck.run();
            return false;
        }
        @Implementation protected void setAudioMuted(boolean mute) {}
    }

    private Tab tab;
    private Browser nativeEnd;

    @Before public void setUp() throws Exception {
        var engine = new CefriumBrowserEngine(RuntimeEnvironment.getApplication());
        Object browser = Shadow.newInstanceOf("com.cefrium.CefriumBrowser");
        nativeEnd = Shadow.extract(browser);
        var listener = Proxy.newProxyInstance(TabListener.class.getClassLoader(), new Class<?>[]{TabListener.class},
                (proxy, method, args) -> null);
        var constructor = Class.forName(CefriumBrowserEngine.class.getName() + "$PageTab").getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        tab = (Tab) constructor.newInstance(engine, browser, Mode.MOBILE, listener);
    }

    @Test public void hiddenPasswordFieldRetainsItsTypeEvenWhenTheKeyboardIsDismissed() {
        ReflectionHelpers.setField(tab, "focused", TextInput.PASSWORD);
        for (TextInput request : List.of(TextInput.NUMBER, TextInput.NONE)) {
            ReflectionHelpers.callInstanceMethod(tab, "requestKeyboard", ClassParameter.from(TextInput.class, request));
            assertEquals(TextInput.PASSWORD, tab.editorFocus().mode());
        }
    }

    @Test public void closingDuringThePromptCheckCannotDereferenceADetachedHost() {
        var host = Robolectric.buildActivity(BrowserActivity.class).get();
        tab.present(new Presentation(host, tab, 1, 1, tab.editorFocus()));
        nativeEnd.onCheck = () -> ReflectionHelpers.callInstanceMethod(tab, "ended");
        assertNull(ReflectionHelpers.callInstanceMethod(tab, "human"));
        assertTrue(tab.closed());
    }
}
