package me.hyunseob.droidpod;

import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput;

/** Chromium owns the edit buffer. Keep no copy of page text in the Android editor. */
final class OsrInputConnection extends BaseInputConnection {
    private final BrowserCanvasView canvas;
    private boolean composing;

    OsrInputConnection(BrowserCanvasView canvas, EditorInfo info, TextInput mode) {
        super(canvas, false);
        this.canvas = canvas;
        info.inputType = switch (mode) {
            case PASSWORD -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
            case TEL -> InputType.TYPE_CLASS_PHONE;
            case URL -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
            case EMAIL -> InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
            case NUMBER -> InputType.TYPE_CLASS_NUMBER;
            case DECIMAL -> InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
            default -> InputType.TYPE_CLASS_TEXT;
        };
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                | (mode == TextInput.SEARCH ? EditorInfo.IME_ACTION_SEARCH : EditorInfo.IME_ACTION_DONE);
    }

    private boolean send(OwnerInput input) { return canvas.edit(this, input); }

    private boolean end(boolean keep) {
        if (!composing) return true;
        if (!send(OwnerInput.endComposing(keep))) return false;
        composing = false;
        return true;
    }

    @Override public boolean setComposingText(CharSequence text, int cursor) {
        if (text == null || text.length() == 0) return end(false);
        if (text.length() > BrowserSessionManager.MAX_TEXT) return false;
        if (!send(OwnerInput.compose(text.toString()))) return false;
        composing = true;
        return true;
    }

    @Override public boolean commitText(CharSequence text, int cursor) {
        if (text == null || text.length() == 0) return end(false);
        if (text.length() > BrowserSessionManager.MAX_TEXT) return false;
        if ("\n".contentEquals(text)) return key(Key.ENTER);
        if (!send(OwnerInput.commit(text.toString()))) return false;
        composing = false;
        return true;
    }

    @Override public boolean finishComposingText() { return end(true); }

    private boolean key(Key key) { return end(true) && send(OwnerInput.key(key)); }

    @Override public boolean deleteSurroundingText(int before, int after) {
        // These are UTF-16 units. Without reading page text, two units might mean one
        // emoji or two letters. Refuse ambiguous spans instead of deleting an extra character.
        if (before > 1 || after > 1) return false;
        return deleteSurroundingTextInCodePoints(before, after);
    }

    @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
        if (before < 0 || after < 0 || before > 64 || after > 64) return false;
        for (int i = 0; i < before; i++) if (!key(Key.BACKSPACE)) return false;
        for (int i = 0; i < after; i++) if (!key(Key.DELETE)) return false;
        return true;
    }

    @Override public boolean performEditorAction(int action) {
        return switch (action) {
            case EditorInfo.IME_ACTION_NEXT -> key(Key.TAB);
            case EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEARCH,
                    EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_DONE -> key(Key.ENTER);
            default -> false;
        };
    }

    @Override public boolean sendKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP) return true;
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        Key key = switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.ENTER;
            case KeyEvent.KEYCODE_DEL -> Key.BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL -> Key.DELETE;
            case KeyEvent.KEYCODE_TAB -> Key.TAB;
            case KeyEvent.KEYCODE_ESCAPE -> Key.ESCAPE;
            case KeyEvent.KEYCODE_SPACE -> Key.SPACE;
            case KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT;
            case KeyEvent.KEYCODE_DPAD_UP -> Key.UP;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT;
            case KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN;
            case KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_HOME -> Key.HOME;
            case KeyEvent.KEYCODE_MOVE_END -> Key.END;
            case KeyEvent.KEYCODE_PAGE_UP -> Key.PAGE_UP;
            case KeyEvent.KEYCODE_PAGE_DOWN -> Key.PAGE_DOWN;
            default -> null;
        };
        if (key != null) return key(key);
        int c = event.getUnicodeChar();
        return Character.isValidCodePoint(c) && !Character.isISOControl(c)
                && commitText(new String(Character.toChars(c)), 1);
    }
}
