package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.text.InputType;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityRecord;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.*;
import dev.mobilecodex.app.core.PhoneControlGate;
import dev.mobilecodex.app.core.ToolCatalog;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 35}, application = Application.class)
public class PhoneUseTest {
    @Test public void focusedInputAllowsLineFeedsOnlyForMultilineEditors() {
        assertTrue(PhoneUseService.isFocusedInputText("echo Pingüino 山 🎵", false));
        assertFalse(PhoneUseService.isFocusedInputText("first\nsecond", false));
        assertTrue(PhoneUseService.isFocusedInputText("Pingüino\n山 🎵\n", true));
        assertFalse(PhoneUseService.isFocusedInputText("", true));
        assertFalse(PhoneUseService.isFocusedInputText("first\r\nsecond", true));
        assertFalse(PhoneUseService.isFocusedInputText("first\u001b", true));
        assertFalse(PhoneUseService.isFocusedInputText("first\u2028second", true));
        assertFalse(PhoneUseService.isFocusedInputText("x".repeat(50001), true));
    }

    @Test public void screenRecognizesPasswordVariationsWithOtherInputFlags() {
        assertTrue(PhoneScreen.passwordType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        assertTrue(PhoneScreen.passwordType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        assertTrue(PhoneScreen.passwordType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
        assertTrue(PhoneScreen.passwordType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));
        assertFalse(PhoneScreen.passwordType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        assertFalse(PhoneScreen.passwordType(InputType.TYPE_NULL));
    }

    @Test public void selectionUsesExactUniqueMatchesAndWholeCharacters() throws Exception {
        assertEquals("Antes 🌱 ".length(), PhoneScreen.uniqueSelectionStart("Antes 🌱 corregir después", "corregir"));
        assertEquals(2, PhoneScreen.uniqueSelectionStart("A 👩‍💻 B", "👩‍💻"));
        assertThrows(IOException.class, () -> PhoneScreen.uniqueSelectionStart("aaaa", "aa"));
        assertThrows(IOException.class, () -> PhoneScreen.uniqueSelectionStart("Hello", "hello"));
        assertThrows(IOException.class, () -> PhoneScreen.uniqueSelectionStart("Hello", ""));
        assertThrows(IOException.class, () -> PhoneScreen.uniqueSelectionStart("A 👩‍💻 B", "👩"));
        assertThrows(IOException.class, () -> PhoneScreen.uniqueSelectionStart("Cafe\u0301", "Cafe"));
    }

    @Test @Config(sdk = 35) public void focusedEditorActionUsesDeclaredKeyboardOptions() {
        EditorInfo editor = new EditorInfo();
        editor.inputType = InputType.TYPE_NULL;
        editor.imeOptions = EditorInfo.IME_ACTION_UNSPECIFIED | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        assertEquals("enter", FocusedTextInput.editorActionName(editor));
        editor.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        assertEquals("enter", FocusedTextInput.editorActionName(editor));

        editor.inputType = InputType.TYPE_CLASS_TEXT;
        assertNull(FocusedTextInput.editorActionName(editor));
        editor.imeOptions = EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        assertEquals("search", FocusedTextInput.editorActionName(editor));
        editor.imeOptions |= EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        assertNull(FocusedTextInput.editorActionName(editor));
        editor.imeOptions = EditorInfo.IME_ACTION_DONE;
        assertEquals("done", FocusedTextInput.editorActionName(editor));
        editor.actionLabel = "Custom action";
        editor.actionId = EditorInfo.IME_ACTION_DONE;
        assertNull(FocusedTextInput.editorActionName(editor));
    }

    @Test @Config(sdk = 35) public void focusedMultilineCapabilityRequiresBothEditorAndNodeToAgree() {
        AccessibilityNodeInfo focus = AccessibilityNodeInfo.obtain();
        try {
            focus.setEditable(true);
            focus.setMultiLine(true);
            int multiline = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            assertTrue(FocusedTextInput.multilineEditor(multiline, focus));
            assertFalse(FocusedTextInput.multilineEditor(InputType.TYPE_NULL, focus));
            assertFalse(FocusedTextInput.multilineEditor(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE, focus));
            focus.setMultiLine(false);
            assertFalse(FocusedTextInput.multilineEditor(multiline, focus));
            focus.setMultiLine(true);
            focus.setEditable(false);
            assertFalse(FocusedTextInput.multilineEditor(multiline, focus));
        } finally { focus.recycle(); }
    }

    @Test public void passwordNodesAreRedactedAndSuppressScreenshot() throws Exception {
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        root.setPackageName("test.app"); root.setText("private-password"); root.setContentDescription("also-private");
        root.setPassword(true); root.setVisibleToUser(true); root.setBoundsInScreen(new Rect(0, 0, 200, 80));
        root.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, 100, 25));
        if (Build.VERSION.SDK_INT >= 30) root.setStateDescription("private-state");
        try (PhoneScreen screen = new PhoneScreen(root, 7, 400, 800)) {
            assertTrue(screen.passwordVisible);
            assertFalse(screen.data.toString().contains("private-password"));
            assertFalse(screen.data.toString().contains("also-private"));
            JSONObject node = screen.data.getJSONArray("nodes").getJSONObject(0);
            assertEquals("[password]", node.getString("text"));
            assertFalse(node.has("stateDescription"));
            assertFalse(node.has("range"));
        } finally { root.recycle(); }
    }
    @Test public void playbackControlsRetainVisibleGroupAndValidProgress() throws Exception {
        AccessibilityNodeInfo row = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo wrapper = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo progress = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo invalid = AccessibilityNodeInfo.obtain();
        row.setVisibleToUser(true); progress.setVisibleToUser(true); invalid.setVisibleToUser(true);
        progress.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, 100, 25));
        invalid.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, 100, 120));
        if (Build.VERSION.SDK_INT >= 30) progress.setStateDescription("Playing");
        Shadows.shadowOf(row).addChild(wrapper);
        Shadows.shadowOf(row).addChild(invalid);
        Shadows.shadowOf(wrapper).addChild(progress);
        try (PhoneScreen screen = new PhoneScreen(row, 7, 400, 800)) {
            var nodes = screen.data.getJSONArray("nodes");
            assertEquals(3, nodes.length());
            assertFalse(nodes.getJSONObject(1).has("range"));
            JSONObject playback = nodes.getJSONObject(2);
            assertEquals(nodes.getJSONObject(0).getString("id"), playback.getString("parentId"));
            assertEquals(25, playback.getJSONObject("range").getInt("current"));
            assertEquals(100, playback.getJSONObject("range").getInt("max"));
            assertEquals(Build.VERSION.SDK_INT >= 30 ? "Playing" : "", playback.optString("stateDescription"));
        } finally { row.recycle(); }
    }
    @Test public void observationCannotBeReusedAfterScreenChangeRotationOrAppSwitch() throws Exception {
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain(); root.setPackageName("test.app");
        try (PhoneScreen screen = new PhoneScreen(root, 7, 400, 800)) {
            screen.requireFresh(screen.id, 7, root.getWindowId(), "test.app", 400, 800);
            assertThrows(IOException.class, () -> screen.requireFresh("old-id", 7, root.getWindowId(), "test.app", 400, 800));
            assertThrows(IOException.class, () -> screen.requireFresh(screen.id, 8, root.getWindowId(), "test.app", 400, 800));
            assertThrows(IOException.class, () -> screen.requireFresh(screen.id, 7, root.getWindowId(), "other.app", 400, 800));
            assertThrows(IOException.class, () -> screen.requireFresh(screen.id, 7, root.getWindowId(), "test.app", 800, 400));
            assertThrows(IOException.class, () -> PhoneScreen.coordinate(obj("x", 400), "x", 400));
            assertThrows(IOException.class, () -> PhoneScreen.coordinate(obj("x", -1), "x", 400));
        } finally { root.recycle(); }
    }
    @Test public void tapUsesTheObservedRowAndRejectsAReboundLabel() throws Exception {
        AccessibilityNodeInfo root = itemOnScreen("", new Rect(0, 0, 400, 800));
        AccessibilityNodeInfo row = itemOnScreen("", new Rect(0, 50, 400, 130));
        AccessibilityNodeInfo label = itemOnScreen("Network and internet", new Rect(30, 70, 190, 110));
        row.setClickable(true);
        Shadows.shadowOf(root).addChild(row);
        Shadows.shadowOf(row).addChild(label);
        try (PhoneScreen screen = new PhoneScreen(root, 7, 400, 800)) {
            assertSame(screen.nodes.get("n1"), screen.tapTarget("n2"));
            screen.nodes.get("n2").setText("Reset preferences");
            assertThrows(IOException.class, () -> screen.tapTarget("n2"));
        } finally {
            label.recycle();
            row.recycle();
            root.recycle();
        }
    }
    @Test public void screenWaitMatchesTextAndViewIdOnOneVisibleNonPasswordNode() throws Exception {
        AccessibilityNodeInfo root = itemOnScreen("", new Rect(0, 0, 400, 800));
        AccessibilityNodeInfo label = itemOnScreen("Ready", new Rect(0, 20, 140, 40));
        AccessibilityNodeInfo row = itemOnScreen("Loading", new Rect(0, 50, 140, 70));
        AccessibilityNodeInfo password = itemOnScreen("Ready", new Rect(0, 80, 140, 100));
        row.setViewIdResourceName("test.app:id/target");
        row.setEnabled(false);
        password.setViewIdResourceName("test.app:id/target");
        password.setPassword(true);
        Shadows.shadowOf(root).addChild(label);
        Shadows.shadowOf(root).addChild(row);
        Shadows.shadowOf(root).addChild(password);
        try (PhoneScreen screen = new PhoneScreen(root, 7, 400, 800)) {
            assertTrue(screen.hasVisibleNode(obj("waitForText", "Ready")));
            assertTrue(screen.hasVisibleNode(obj("waitForViewId", "test.app:id/target")));
            assertFalse(screen.hasVisibleNode(obj("waitForText", "Ready", "waitForViewId", "test.app:id/target")));
            assertFalse(screen.hasVisibleNode(obj("waitForText", "[password]", "waitForViewId", "test.app:id/target", "waitForEnabled", true)));
            assertFalse(screen.hasVisibleNode(obj("waitForText", "Ready", "waitForViewId", "null")));
            assertTrue(screen.hasVisibleNode(obj("waitForText", "Loading", "waitForViewId", "test.app:id/target")));
            assertFalse(screen.hasVisibleNode(obj("waitForText", "Loading", "waitForViewId", "test.app:id/target", "waitForEnabled", true)));
            assertTrue(screen.hasVisibleNode(obj("waitForText", "Loading", "waitForViewId", "test.app:id/target", "waitForEnabled", false)));
        } finally {
            password.recycle();
            row.recycle();
            label.recycle();
            root.recycle();
        }
    }
    @Test public void screenWaitMatchesAnIconAndItsOwnExposedState() throws Exception {
        AccessibilityNodeInfo root = itemOnScreen("", new Rect(0, 0, 400, 800));
        AccessibilityNodeInfo icon = itemOnScreen("", new Rect(0, 20, 70, 70));
        AccessibilityNodeInfo other = itemOnScreen("", new Rect(80, 20, 150, 70));
        AccessibilityNodeInfo password = itemOnScreen("", new Rect(0, 80, 140, 100));
        icon.setContentDescription("Play voice note");
        icon.setViewIdResourceName("test.app:id/first");
        other.setContentDescription("Play another voice note");
        password.setContentDescription("Password only");
        password.setPassword(true);
        if (Build.VERSION.SDK_INT >= 30) {
            icon.setStateDescription("Paused");
            other.setStateDescription("Playing");
            password.setStateDescription("Password state");
        }
        Shadows.shadowOf(root).addChild(icon);
        Shadows.shadowOf(root).addChild(other);
        Shadows.shadowOf(root).addChild(password);
        try (PhoneScreen screen = new PhoneScreen(root, 7, 400, 800)) {
            assertTrue(screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app", "description", "Play voice note", "enabled", true))));
            assertFalse(screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app", "description", "Play voice note", "stateDescription", "Playing"))));
            assertEquals(Build.VERSION.SDK_INT >= 30, screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app",
                "viewId", "test.app:id/first", "description", "Play voice note", "stateDescription", "Paused"))));
            assertFalse(screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app", "description", "[password]"))));
            assertFalse(screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app", "description", "Password only"))));
            assertFalse(screen.hasVisibleNode(PhoneScreen.waitProbe(obj("package", "test.app", "stateDescription", "Password state"))));
        } finally {
            password.recycle();
            other.recycle();
            icon.recycle();
            root.recycle();
        }
    }
    @Test public void screenWaitRequiresAnExactBooleanFilterWithASelector() throws Exception {
        assertEquals(false, PhoneScreen.waitProbe(obj("package", "test.app", "text", "Wait", "enabled", false)).get("waitForEnabled"));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "enabled", true)));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "text", "Wait", "enabled", "true")));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "text", "Wait", "enabled", null)));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "description", "")));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "stateDescription", false)));
        assertThrows(IOException.class, () -> PhoneScreen.waitProbe(obj("package", "test.app", "stateDescription", null)));
    }
    private static AccessibilityNodeInfo itemOnScreen(String text, Rect bounds) {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain(new android.view.View(RuntimeEnvironment.getApplication()));
        node.setPackageName("test.app");
        node.setVisibleToUser(true);
        node.setEnabled(true);
        node.setText(text);
        node.setBoundsInScreen(bounds);
        return node;
    }
    @Test public void overlayUpdatesKeepObservationButTargetChangesAndNewWindowsDiscardIt() throws Exception {
        PhoneUseService service = Robolectric.buildService(PhoneUseService.class).create().get();
        PhoneControlGate gate = ReflectionHelpers.getField(service, "gate");
        gate.enable();

        AccessibilityWindowInfo targetWindow = AccessibilityWindowInfo.obtain();
        Shadows.shadowOf(targetWindow).setId(7);
        AccessibilityNodeInfo target = AccessibilityNodeInfo.obtain();
        target.setPackageName("test.app");
        Shadows.shadowOf(target).setAccessibilityWindowInfo(targetWindow);

        try (PhoneScreen screen = new PhoneScreen(target, 7, 400, 800)) {
            assertEquals(7, screen.windowId);
            ReflectionHelpers.setField(service, "screen", screen);
            setOverlayWindow(service, 8, service.getPackageName());
            observeEvent(service, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 8);
            setOverlayWindow(service, 8, service.getPackageName());
            observeEvent(service, AccessibilityEvent.TYPE_WINDOWS_CHANGED, 8);
            assertSame(screen, ReflectionHelpers.getField(service, "screen"));
            assertFalse(screen.coordinateTargetsChanged);
            setOverlayWindow(service, 9, "another.app");
            observeEvent(service, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 9);
            assertSame(screen, ReflectionHelpers.getField(service, "screen"));
            assertTrue(screen.coordinateTargetsChanged);
            observeEvent(service, AccessibilityEvent.TYPE_VIEW_SCROLLED, 7);
            assertNull(ReflectionHelpers.getField(service, "screen"));
        }
        try (PhoneScreen screen = new PhoneScreen(target, 8, 400, 800)) {
            ReflectionHelpers.setField(service, "screen", screen);
            setOverlayWindow(service, 9, "another.app");
            observeEvent(service, AccessibilityEvent.TYPE_WINDOWS_CHANGED, 9);
            assertNull(ReflectionHelpers.getField(service, "screen"));
        }
        target.recycle();
        targetWindow.recycle();
    }
    private static void setOverlayWindow(PhoneUseService service, int id, String packageName) {
        AccessibilityWindowInfo overlay = AccessibilityWindowInfo.obtain();
        Shadows.shadowOf(overlay).setId(id);
        Shadows.shadowOf(overlay).setType(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY);
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        root.setPackageName(packageName);
        Shadows.shadowOf(overlay).setRoot(root);
        Shadows.shadowOf(service).setWindows(List.of(overlay));
    }
    private static void observeEvent(PhoneUseService service, int type, int sourceWindow) {
        AccessibilityEvent event = AccessibilityEvent.obtain(type);
        try {
            Shadows.shadowOf((AccessibilityRecord) event).setWindowId(sourceWindow);
            service.onAccessibilityEvent(event);
        } finally {
            event.recycle();
        }
    }
    @Test public void statusCanExplainSetupButToolsCannotEnableControl() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        assertFalse(PhoneUseService.status(context).getBoolean("enabled"));
        assertTrue(PhoneUseService.execute(context, "mobile_phone_status", obj()).getBoolean("success"));
        assertThrows(IOException.class, () -> PhoneUseService.execute(context, "mobile_phone_apps", obj()));
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int i = 0; i < ToolCatalog.all().length(); i++) names.add(ToolCatalog.all().getJSONObject(i).getString("name"));
        assertTrue(names.containsAll(java.util.Set.of("mobile_phone_screen", "mobile_phone_action", "mobile_read", "mobile_write")));
        assertFalse(names.contains("mobile_phone_enable"));
    }
    @Test public void phoneScreenshotsDoNotBecomeGeneratedImagesInGallery() throws Exception {
        Engine engine = new Engine(RuntimeEnvironment.getApplication());
        try {
            Method record = Engine.class.getDeclaredMethod("recordImages", JSONObject.class, boolean.class, String.class); record.setAccessible(true);
            JSONObject item = obj("type", "dynamicToolCall", "tool", "mobile_phone_screen", "id", "screenshot", "contentItems",
                array(obj("type", "inputImage", "imageUrl", "data:image/png;base64,not-a-gallery-image")));
            assertEquals(false, record.invoke(engine, item, true, "turn"));
        } finally { engine.io.shutdownNow(); }
    }
    // This protocol-only test follows EngineOfflineSessionTest's SDK: API 35's unconfigured
    // Robolectric storage volumes cannot satisfy Engine's unrelated all-files-access query.
    @Test @Config(sdk = 29) public void newThreadsAdvertisePhoneToolsAndLegacyHistoryReportsMissingTools() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Engine engine = new Engine(context);
        try {
            Method start = Engine.class.getDeclaredMethod("threadStartParams", String.class); start.setAccessible(true);
            JSONObject params = (JSONObject) start.invoke(engine, "");
            assertTrue(params.getJSONArray("dynamicTools").toString().contains("mobile_phone_screen"));
            java.lang.reflect.Field active = Engine.class.getDeclaredField("active"); active.setAccessible(true);
            active.set(engine, obj("id", "legacy", "messages", array()));
            CompletableFuture<JSONObject> state = new CompletableFuture<>();
            engine.handle("state", obj(), (value, error) -> { if (error != null) state.completeExceptionally(error); else state.complete(value); });
            assertFalse(state.get(5, TimeUnit.SECONDS).getBoolean("phoneToolsAvailable"));
        } finally { engine.io.shutdownNow(); }
    }
}
