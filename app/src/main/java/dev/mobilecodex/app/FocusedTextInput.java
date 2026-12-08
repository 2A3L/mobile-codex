package dev.mobilecodex.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.InputMethod;
import android.annotation.TargetApi;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;

/** A keyboard connection belonging to one screen observation. */
@TargetApi(33)
record FocusedTextInput(EditorInfo editor, InputMethod.AccessibilityInputConnection connection,
                        AccessibilityNodeInfo focus, boolean acceptsMultiline, String selectedEditorText) implements AutoCloseable {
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
        if ((focus.isEditable() && (!focus.refresh() || !focus.isFocused())) || !visibleEditor(focus)) {
            focus.recycle();
            return null;
        }
        CharSequence selectedText = focus.isEditable() && focus.getTextSelectionStart() != focus.getTextSelectionEnd()
            ? focus.getText() : null;
        return new FocusedTextInput(editor, connection, focus, multilineEditor(editor.inputType, focus),
            selectedText == null ? null : selectedText.toString());
    }

    boolean stillFocused(AccessibilityService service, AccessibilityNodeInfo root) {
        InputMethod method = service.getInputMethod();
        if (method == null || !method.getCurrentInputStarted() || method.getCurrentInputEditorInfo() != editor
            || !allowsInput(service, root, editor)) return false;
        AccessibilityNodeInfo current = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (current == null) return false;
        try {
            return current.equals(focus) && (selectedEditorText == null || current.refresh()) && visibleEditor(current)
                && acceptsMultiline == multilineEditor(editor.inputType, current)
                && (selectedEditorText == null || (current.isEditable() && TextUtils.equals(selectedEditorText, current.getText())))
                && current.getTextSelectionStart() == focus.getTextSelectionStart()
                && current.getTextSelectionEnd() == focus.getTextSelectionEnd();
        }
        finally { current.recycle(); }
    }

    private static boolean allowsInput(AccessibilityService service, AccessibilityNodeInfo root, EditorInfo editor) {
        if (editor == null || editor.packageName == null || editor.packageName.equals(service.getPackageName())
            || !editor.packageName.equals(PhoneScreen.value(root.getPackageName())) || PhoneScreen.passwordType(editor.inputType))
            return false;
        AccessibilityWindowInfo window = root.getWindow();
        if (window == null) return false;
        try {
            return window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused();
        } finally { window.recycle(); }
    }

    private static boolean visibleEditor(AccessibilityNodeInfo node) {
        return node.isVisibleToUser() && node.isEnabled() && !PhoneScreen.password(node)
            && (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive());
    }

    static boolean multilineEditor(int inputType, AccessibilityNodeInfo node) {
        return (inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
            && (inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            && node.isEditable() && node.isMultiLine();
    }

    void insert(String text) {
        connection.commitText(text, 1, null);
    }

    String editorActionName() {
        return editorActionName(editor);
    }

    static String editorActionName(EditorInfo editor) {
        if (editor.actionLabel != null || editor.actionId != 0) return null;
        int action = editor.imeOptions & EditorInfo.IME_MASK_ACTION;
        if ((action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED)
            && (editor.inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_NULL) return "enter";
        if ((editor.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return null;
        return switch (action) {
            case EditorInfo.IME_ACTION_GO -> "go";
            case EditorInfo.IME_ACTION_SEARCH -> "search";
            case EditorInfo.IME_ACTION_SEND -> "send";
            case EditorInfo.IME_ACTION_NEXT -> "next";
            case EditorInfo.IME_ACTION_DONE -> "done";
            case EditorInfo.IME_ACTION_PREVIOUS -> "previous";
            default -> null;
        };
    }

    void performEditorAction(String action) {
        // Use the captured editor connection because key events may reach a newly focused view.
        if ("enter".equals(action)) connection.commitText("\n", 1, null);
        else connection.performEditorAction(editor.imeOptions & EditorInfo.IME_MASK_ACTION);
    }

    @Override public void close() {
        focus.recycle();
    }
}
