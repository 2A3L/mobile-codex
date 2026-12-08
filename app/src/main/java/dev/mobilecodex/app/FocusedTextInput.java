package dev.mobilecodex.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.InputMethod;
import android.annotation.TargetApi;
import android.os.Build;
import android.text.InputType;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;

/** A keyboard connection belonging to one screen observation. */
@TargetApi(33)
record FocusedTextInput(EditorInfo editor, InputMethod.AccessibilityInputConnection connection,
                        AccessibilityNodeInfo focus) implements AutoCloseable {
    static void setEnabled(AccessibilityService service, boolean enabled) {
        try {
            AccessibilityServiceInfo info = service.getServiceInfo();
            if (info == null) return;
            int flag = AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR;
            int flags = enabled ? info.flags | flag : info.flags & ~flag;
            if (flags == info.flags) return;
            info.flags = flags;
            service.setServiceInfo(info);
        } catch (RuntimeException unavailable) {
            Log.w("MobileCodexPhone", "Could not update the accessibility keyboard connection", unavailable);
        }
    }

    static FocusedTextInput capture(AccessibilityService service, AccessibilityNodeInfo root) {
        InputMethod method = service.getInputMethod();
        if (method == null || !method.getCurrentInputStarted()) return null;
        EditorInfo editor = method.getCurrentInputEditorInfo();
        if (!allowsInput(service, root, editor)) return null;
        var connection = method.getCurrentInputConnection();
        if (connection == null) return null;
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        // Android can hide the focused node of a protected editor while providing a keyboard connection.
        if (focus == null) return null;
        if (!visibleEditor(focus)) {
            focus.recycle();
            return null;
        }
        return new FocusedTextInput(editor, connection, focus);
    }

    boolean stillFocused(AccessibilityService service, AccessibilityNodeInfo root) {
        InputMethod method = service.getInputMethod();
        if (method == null || !method.getCurrentInputStarted() || method.getCurrentInputEditorInfo() != editor
            || !allowsInput(service, root, editor)) return false;
        AccessibilityNodeInfo current = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (current == null) return false;
        try {
            return current.equals(focus) && visibleEditor(current)
                && current.getTextSelectionStart() == focus.getTextSelectionStart()
                && current.getTextSelectionEnd() == focus.getTextSelectionEnd();
        }
        finally { current.recycle(); }
    }

    private static boolean allowsInput(AccessibilityService service, AccessibilityNodeInfo root, EditorInfo editor) {
        if (editor == null || editor.packageName == null || editor.packageName.equals(service.getPackageName())
            || !editor.packageName.equals(PhoneScreen.value(root.getPackageName())) || passwordType(editor.inputType))
            return false;
        AccessibilityWindowInfo window = root.getWindow();
        if (window == null) return false;
        try {
            return window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused();
        } finally { window.recycle(); }
    }

    private static boolean visibleEditor(AccessibilityNodeInfo node) {
        return node.isVisibleToUser() && node.isEnabled() && !node.isPassword()
            && (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive());
    }

    static boolean passwordType(int inputType) {
        return switch (inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION)) {
            case InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true;
            default -> false;
        };
    }

    void insert(String text) {
        connection.commitText(text, 1, null);
    }

    @Override public void close() {
        focus.recycle();
    }
}
