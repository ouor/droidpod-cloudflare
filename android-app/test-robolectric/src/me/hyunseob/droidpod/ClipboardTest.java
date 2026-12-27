package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
public class ClipboardTest {
    private static final String READ = "{\"action\":\"read\"}";
    private static final String WRITE = "{\"action\":\"write\",\"text\":\"x\"}";
    private A11y ax;
    private Bridge bridge;
    private ClipboardManager cm;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        ax = new A11y();
        PhoneAccessibilityService.instance = ax.service;
        bridge = new Bridge(new Transcript());
        cm = TestApp.app().getSystemService(ClipboardManager.class);
    }

    @Test public void writesOnlyOnExplicitValidRequest() throws Exception {
        String body = "{\"action\":\"write\",\"text\":\"한글 ✨\"}";
        JSONObject result = bridge.dispatch("clipboard", body);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertFalse(result.has("text"));
        assertEquals("한글 ✨", ClipboardActivity.readFocused(TestApp.app()).getString("text"));
        assertFalse(bridge.dispatch("status", "{}").toString().contains("한글"));
        for (String bad : new String[]{"{}", "{\"action\":\"read\",\"text\":\"oops\"}",
                "{\"action\":\"write\"}", "{\"action\":\"write\",\"text\":42}"}) {
            assertEquals("invalid_args", bridge.dispatch("clipboard", bad).optString("error_code"));
        }
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        assertEquals("paused", bridge.dispatch("clipboard", body.replace("한글", "oops")).optString("error_code"));
        assertEquals("한글 ✨", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test public void onlyWriteCanRunOverMainActivityAndTakesNoFocus() throws Exception {
        ax.app("DroidPod", Node.of(BridgeService.PACKAGE, MainActivity.class.getName(), 0, 0, 320, 470));
        AgentOverlay overlay = new AgentOverlay(ax.service);
        ReflectionHelpers.setField(ax.service, "overlay", overlay);
        String caller = ReflectionHelpers.getStaticField(RpcDispatcher.class, "screenCaller");
        try {
            String write = new JSONObject(WRITE).put(RpcDispatcher.PARAM_CALLER_ID, "writer").toString();
            JSONObject result = bridge.dispatch("clipboard", write);
            assertEquals("sent", result.getString("outcome"));
            assertFalse(result.has("text") || result.has("screen"));
            assertEquals("x", cm.getPrimaryClip().getItemAt(0).getText().toString());
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
            assertEquals(caller, ReflectionHelpers.getStaticField(RpcDispatcher.class, "screenCaller"));
        } finally {
            ReflectionHelpers.setField(ax.service, "overlay", null);
            overlay.destroy();
        }
        for (String args : new String[]{READ, "{}", "{\"action\":\"bad\"}", "{\"action\":null}"}) {
            assertEquals("protected_ui", bridge.dispatch("clipboard", args).getString("error_code"));
        }
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
    }

    private void refusesBothActions(String code) throws Exception {
        cm.setPrimaryClip(ClipData.newPlainText("", "unchanged"));
        for (String args : new String[]{READ, WRITE}) {
            assertEquals(code, bridge.dispatch("clipboard", args).getString("error_code"));
        }
        assertEquals("unchanged", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test public void writeRestoresFloatingBrowserWatchWithTheSameTask() throws Exception {
        BridgeState.update(e -> e.serviceRunning = true);
        ax.app("Public", Node.of("com.public", "View", 0, 0, 320, 470));
        ax.service.onServiceConnected();
        try {
            assertTrue(bridge.dispatch("browser_open", "{url:'https://example.org'}").getBoolean("ok"));
            TestApp.settlePreview();
            assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
            assertTrue(ax.service.browserPip.showing());
            assertFalse(BrowserDisplay.privateScreen());
            String task = BrowserRpc.taskId(TestApp.app());
            JSONObject result = bridge.dispatch("clipboard", WRITE);
            assertEquals("sent", result.optString("outcome"));
            assertEquals("x", cm.getPrimaryClip().getItemAt(0).getText().toString());
            assertFalse(ax.service.browserPip.showing());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settlePreview();
            assertTrue(ax.service.browserPip.showing());
            assertEquals(task, BrowserRpc.taskId(TestApp.app()));
        } finally {
            ax.service.onDestroy();
        }
    }

    @Test public void refusesBothActionsOverManualAndOwnerBrowser() throws Exception {
        ActivityController<BrowserActivity> viewer = Robolectric.buildActivity(BrowserActivity.class).setup();
        try {
            assertTrue(BrowserDisplay.privateScreen());
            refusesBothActions("protected_ui");
            assertFalse(viewer.get().isFinishing());

            BrowserRpc rpc = BrowserRpc.get(TestApp.app());
            rpc.localTake(rpc.localView(), SystemClock.uptimeMillis() + 5000);
            assertTrue(rpc.localOwner());
            refusesBothActions("protected_ui");
            assertFalse(viewer.get().isFinishing());
        } finally {
            viewer.pause().stop().destroy();
        }
    }

    @Test @Config(sdk = 29)
    public void refusesBothActionsDuringCaptureConsent() throws Exception {
        BridgeState.update(bs -> bs.legacyConsentPending = true);
        refusesBothActions("protected_ui");
    }

    @Test public void requiresAnAwakeUnlockedPhoneUnderAgentControl() throws Exception {
        PowerManager power = TestApp.app().getSystemService(PowerManager.class);
        shadowOf(power).turnScreenOn(false);
        refusesBothActions("screen_off");
        shadowOf(power).turnScreenOn(true);
        KeyguardManager lock = TestApp.app().getSystemService(KeyguardManager.class);
        shadowOf(lock).setKeyguardLocked(true);
        refusesBothActions("device_locked");
        shadowOf(lock).setKeyguardLocked(false);
        TestApp.prefs().edit().putBoolean("take_blocked", true).commit();
        refusesBothActions("owner_control");
    }

    private FutureTask<JSONObject> read;

    private Intent startRead() throws Exception {
        read = new FutureTask<>(() -> bridge.dispatch("clipboard", READ));
        new Thread(read).start();
        Intent started;
        while ((started = shadowOf(TestApp.app()).getNextStartedActivity()) == null && !read.isDone()) {
            Thread.sleep(5);
        }
        assertNotNull(started);
        assertEquals(ClipboardActivity.class.getName(), started.getComponent().getClassName());
        return started;
    }

    @Test public void readsEvenWhenDestructionLags() throws Exception {
        cm.setPrimaryClip(ClipData.newPlainText("", "read me"));
        ActivityController<ClipboardActivity> activity =
                Robolectric.buildActivity(ClipboardActivity.class, startRead()).setup();
        activity.get().onWindowFocusChanged(true);
        assertTrue(activity.get().isFinishing());
        JSONObject result = read.get(3, TimeUnit.SECONDS);
        activity.pause().stop().destroy();
        assertEquals(result.toString(), "read me", result.optString("text"));
    }

    @Test public void lateLaunchCannotConsumeNextRead() throws Exception {
        Intent late = startRead();
        assertEquals("clipboard_unavailable", read.get(4, TimeUnit.SECONDS).getString("error_code"));
        Intent current = startRead();
        ActivityController<ClipboardActivity> old = Robolectric.buildActivity(ClipboardActivity.class, late).create();
        assertTrue(old.get().isFinishing());
        old.destroy();
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        ActivityController<ClipboardActivity> activity = Robolectric.buildActivity(ClipboardActivity.class, current).setup();
        activity.get().onWindowFocusChanged(true);
        activity.pause().stop().destroy();
        assertEquals("paused", read.get(3, TimeUnit.SECONDS).getString("error_code"));
    }

    @Test public void disconnectedBeforeFocus() throws Exception {
        Intent started = startRead();
        PhoneAccessibilityService.instance = null;
        ActivityController<ClipboardActivity> activity = Robolectric.buildActivity(ClipboardActivity.class, started).setup();
        activity.get().onWindowFocusChanged(true);
        activity.pause().stop().destroy();
        assertEquals("accessibility_disabled", read.get(3, TimeUnit.SECONDS).getString("error_code"));
    }

    @Test public void refusesBothActionsOverProtectedApp() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "example.privateapp").commit();
        ax.app("Private", Node.of("example.privateapp", "View", 0, 0, 320, 470));
        refusesBothActions("blocked_app");
    }

    @Test public void protectsSecretsAndSensitiveClips() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_AUTHKEY, "saved-key")
                .putString(Prefs.KEY_WEBHOOK_SECRET, "webhook-secret").commit();
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts",
                Collections.singleton("private message"));
        for (String text : new String[]{"code " + Prefs.getPairingCode(TestApp.app()), "sensitive",
                "config tskey-auth-example", "prefix saved-key", "webhook-secret", "private message"}) {
            ClipData clip = ClipData.newPlainText("", text);
            if (text.equals("sensitive")) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
            try {
                ClipboardActivity.readFocused(TestApp.app());
                fail("returned a protected clip");
            } catch (BridgeException e) {
                assertEquals("clipboard_protected", e.code);
            }
        }
    }
}
