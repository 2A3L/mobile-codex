package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.graphics.Rect;
import android.icu.text.BreakIterator;
import android.os.Build;
import android.os.SystemClock;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;

/** Short-lived node references, never persisted. Coordinates and nodes share one observation. */
final class PhoneScreen implements AutoCloseable {
    private static final long MAX_AGE_MS = 30_000;
    private record PendingNode(AccessibilityNodeInfo node, String parentId) {}
    private record ObservedNode(JSONObject data, boolean clickable, boolean tapBoundary, String selectionText) {}
    final String id = UUID.randomUUID().toString();
    final long revision, capturedAt = SystemClock.uptimeMillis();
    final int width, height, windowId;
    final String packageName;
    final Map<String, AccessibilityNodeInfo> nodes = new LinkedHashMap<>();
    final Map<String, Rect> bounds = new HashMap<>();
    private final Map<String, ObservedNode> visibleNodes = new HashMap<>();
    final JSONObject data;
    boolean passwordVisible, coordinateTargetsChanged;
    PhoneScreen(AccessibilityNodeInfo root, long revision, int width, int height) throws Exception {
        this.revision = revision; this.width = width; this.height = height;
        windowId = root.getWindowId(); packageName = value(root.getPackageName());
        JSONArray items = new JSONArray();
        ArrayDeque<PendingNode> queue = new ArrayDeque<>();
        queue.add(new PendingNode(AccessibilityNodeInfo.obtain(root), null));
        boolean truncated = false;
        try {
            int visited = 0;
            while (!queue.isEmpty() && visited++ < 600) {
                PendingNode pending = queue.removeFirst();
                AccessibilityNodeInfo node = pending.node();
                // Selection changes can reach the view before they invalidate Android's accessibility cache.
                if (node.isFocused() && node.isEditable() && !node.refresh()) {
                    node.recycle();
                    continue;
                }
                String key = "n" + nodes.size(); nodes.put(key, node);
                Rect box = new Rect(); node.getBoundsInScreen(box); bounds.put(key, box);
                boolean visible = node.isVisibleToUser(), password = password(node);
                passwordVisible |= password && visible;
                if (visible) {
                    JSONObject observed = nodeData(key, pending.parentId(), node, box, password);
                    String selectionText = selectableText(node);
                    if (selectionText != null) {
                        observed.put("canSelectText", true);
                        observed.put("selectionStart", node.getTextSelectionStart());
                        observed.put("selectionEnd", node.getTextSelectionEnd());
                    }
                    items.put(observed);
                    visibleNodes.put(key, new ObservedNode(observed, supportsClick(node), tapBoundary(node), selectionText));
                }
                String childParent = visible ? key : pending.parentId();
                for (int i = 0; i < node.getChildCount(); i++) {
                    if (nodes.size() + queue.size() >= 600) { truncated = true; break; }
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) queue.addLast(new PendingNode(child, childParent));
                }
            }
            truncated |= !queue.isEmpty();
        } finally { while (!queue.isEmpty()) queue.removeFirst().node().recycle(); }
        data = obj("snapshotId", id, "package", packageName, "windowId", windowId, "width", width, "height", height,
            "coordinateSpace", "physical_screen_pixels", "nodes", items, "truncated", truncated);
    }
    private static JSONObject nodeData(String id, String parentId, AccessibilityNodeInfo node, Rect box, boolean password) throws Exception {
        JSONObject data = obj("id", id, "text", password ? "[password]" : value(node.getText()),
            "description", password ? "[password]" : value(node.getContentDescription()),
            "class", value(node.getClassName()), "viewId", node.getViewIdResourceName(),
            "bounds", array(box.left, box.top, box.right, box.bottom), "clickable", node.isClickable(),
            "longClickable", node.isLongClickable(), "editable", node.isEditable(), "scrollable", node.isScrollable(),
            "enabled", node.isEnabled(), "focused", node.isFocused(), "checked", node.isChecked(), "password", password);
        if (parentId != null) data.put("parentId", parentId);
        if (password) return data;

        String state = Build.VERSION.SDK_INT >= 30 ? value(node.getStateDescription()) : "";
        if (!state.isBlank()) data.put("stateDescription", state);
        AccessibilityNodeInfo.RangeInfo range = node.getRangeInfo();
        if (range != null) {
            float min = range.getMin(), max = range.getMax(), current = range.getCurrent();
            if (Float.isFinite(min) && Float.isFinite(max) && Float.isFinite(current) && min <= current && current <= max)
                data.put("range", obj("min", min, "max", max, "current", current));
        }
        return data;
    }
    long validThrough() { return capturedAt + MAX_AGE_MS; }
    void requireFresh(String requested, long currentRevision, int currentWindow, String currentPackage, int currentWidth, int currentHeight) throws IOException {
        if (!id.equals(requested) || revision != currentRevision || SystemClock.uptimeMillis() > validThrough() ||
            windowId != currentWindow || !packageName.equals(currentPackage) || width != currentWidth || height != currentHeight)
            throw new IOException(t("화면이 바뀌었거나 오래된 좌표입니다. mobile_phone_screen으로 다시 확인해 주세요."));
    }
    static JSONObject waitProbe(JSONObject args) throws IOException {
        Set<String> selectors = Set.of("text", "viewId", "description", "stateDescription");
        boolean hasSelector = false;
        for (Iterator<String> keys = args.keys(); keys.hasNext(); ) {
            String field = keys.next();
            if (field.equals("package") || field.equals("enabled")) continue;
            if (!selectors.contains(field)) throw new IOException("Unknown Android screen wait argument.");
            if (!(args.opt(field) instanceof String value) || value.isEmpty())
                throw new IOException("Android screen wait selectors must be nonempty strings.");
            hasSelector = true;
        }
        Object enabled = args.opt("enabled");
        if (!(args.opt("package") instanceof String target) || target.isBlank()
                || (enabled != null && (!(enabled instanceof Boolean) || !hasSelector)))
            throw new IOException("Expected an Android package. The enabled filter requires a selector and a boolean.");
        return obj("waitForPackage", target, "waitForText", args.optString("text"),
            "waitForViewId", args.optString("viewId"), "waitForDescription", args.optString("description"),
            "waitForStateDescription", args.optString("stateDescription"), "waitForEnabled", enabled, "screenshot", false);
    }
    boolean hasVisibleNode(JSONObject probe) {
        String text = probe.optString("waitForText"), viewId = probe.optString("waitForViewId");
        String description = probe.optString("waitForDescription"), stateDescription = probe.optString("waitForStateDescription");
        Boolean enabled = probe.opt("waitForEnabled") instanceof Boolean state ? state : null;
        if (text.isEmpty() && viewId.isEmpty() && description.isEmpty() && stateDescription.isEmpty() && enabled == null) return true;
        JSONArray visible = data.optJSONArray("nodes");
        for (int i = 0; i < visible.length(); i++) {
            JSONObject node = visible.optJSONObject(i);
            if (!node.optBoolean("password") && (text.isEmpty() || text.equals(node.opt("text")))
                    && (viewId.isEmpty() || viewId.equals(node.opt("viewId")))
                    && (description.isEmpty() || description.equals(node.opt("description")))
                    && (stateDescription.isEmpty() || stateDescription.equals(node.opt("stateDescription")))
                    && (enabled == null || enabled.equals(node.opt("enabled")))) return true;
        }
        return false;
    }
    AccessibilityNodeInfo node(String id) throws IOException {
        AccessibilityNodeInfo node = nodes.get(id);
        if (node == null || !node.refresh() || !node.isVisibleToUser() || !node.isEnabled()) throw new IOException(t("화면 요소가 더 이상 유효하지 않습니다. 화면을 다시 읽어 주세요."));
        Rect now = new Rect(); node.getBoundsInScreen(now);
        if (!now.equals(bounds.get(id))) throw new IOException(t("화면 요소의 위치가 바뀌었습니다. 화면을 다시 읽어 주세요."));
        return node;
    }
    int selectionStart(String id, AccessibilityNodeInfo node, String fragment) throws IOException {
        ObservedNode observed = visibleNodes.get(id);
        if (observed == null || observed.selectionText() == null)
            throw new IOException("Focus a visible editor that supports text selection, then read the screen again.");
        String current = selectableText(node);
        if (node.getWindowId() != windowId || !packageName.equals(value(node.getPackageName()))
                || !observed.selectionText().equals(current)
                || observed.data().optInt("selectionStart") != node.getTextSelectionStart()
                || observed.data().optInt("selectionEnd") != node.getTextSelectionEnd())
            throw new IOException("The editor or its selection changed. Read the screen again before selecting text.");
        if (fragment.isEmpty() || !observed.data().optString("text").contains(fragment))
            throw new IOException("Provide an exact nonempty fragment shown in the editor.");
        return uniqueSelectionStart(current, fragment);
    }
    static int uniqueSelectionStart(String text, String fragment) throws IOException {
        int start = text.indexOf(fragment);
        if (fragment.isEmpty() || start < 0 || text.indexOf(fragment, start + 1) >= 0)
            throw new IOException("The fragment must appear exactly once in this editor.");
        BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
        characters.setText(text);
        if (!characters.isBoundary(start) || !characters.isBoundary(start + fragment.length()))
            throw new IOException("The fragment splits a character. Select the whole character.");
        return start;
    }
    private static String selectableText(AccessibilityNodeInfo node) {
        if (!node.isEnabled() || !node.isFocused() || !node.isEditable() || password(node) || node.isShowingHintText()
                || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive())
                || !node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION))
            return null;
        CharSequence text = node.getText();
        // shortcut: Android can truncate large editor contents; require bounded text until the provider can expose it completely.
        if (text == null || text.length() == 0 || text.length() > 50000) return null;
        int start = node.getTextSelectionStart(), end = node.getTextSelectionEnd();
        return start >= 0 && end >= 0 && start <= text.length() && end <= text.length() ? text.toString() : null;
    }
    static boolean password(AccessibilityNodeInfo node) {
        return node.isPassword() || passwordType(node.getInputType());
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
    AccessibilityNodeInfo tapTarget(String id) throws IOException {
        AccessibilityNodeInfo label = node(id);
        ObservedNode observed = visibleNodes.get(id);
        Rect labelBounds = bounds.get(id);
        if (observed == null || observed.clickable() || observed.tapBoundary() || labelBounds.isEmpty()
                || (observed.data().optString("text").isBlank() && observed.data().optString("description").isBlank()))
            return label;
        requireSameTapNode(label, observed);
        AccessibilityNodeInfo child = label;
        String parentId = observed.data().optString("parentId");
        while (!parentId.isEmpty()) {
            ObservedNode parentObserved = visibleNodes.get(parentId);
            String next = parentObserved.data().optString("parentId");
            if (next.isEmpty() || parentObserved.tapBoundary()) break;
            AccessibilityNodeInfo parent = node(parentId);
            requireSameTapNode(parent, parentObserved);
            AccessibilityNodeInfo currentParent = child.getParent();
            try {
                if (!parent.equals(currentParent) || !bounds.get(parentId).contains(labelBounds))
                    throw changedTapTarget();
            } finally { if (currentParent != null) currentParent.recycle(); }
            if (parentObserved.clickable()) return parent;
            child = parent;
            parentId = next;
        }
        return label;
    }
    private void requireSameTapNode(AccessibilityNodeInfo node, ObservedNode observed) throws IOException {
        JSONObject original = observed.data();
        String viewId = original.isNull("viewId") ? "" : original.optString("viewId");
        if (node.getWindowId() != windowId || !packageName.equals(value(node.getPackageName())) || !original.optBoolean("enabled")
                || supportsClick(node) != observed.clickable() || tapBoundary(node) != observed.tapBoundary()
                || !original.optString("text").equals(value(node.getText()))
                || !original.optString("description").equals(value(node.getContentDescription()))
                || !original.optString("class").equals(value(node.getClassName()))
                || !viewId.equals(value(node.getViewIdResourceName()))
                || original.optBoolean("checked") != node.isChecked())
            throw changedTapTarget();
    }
    private static IOException changedTapTarget() {
        return new IOException(t("화면 요소가 더 이상 유효하지 않습니다. 화면을 다시 읽어 주세요."));
    }
    private static boolean supportsClick(AccessibilityNodeInfo node) {
        return node.isClickable() || node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
    }
    private static boolean tapBoundary(AccessibilityNodeInfo node) {
        return node.isEditable() || password(node) || node.isScrollable() || node.getCollectionInfo() != null;
    }
    static String value(CharSequence text) { if (text == null) return ""; String s = text.toString(); return s.substring(0, Math.min(s.length(), 1500)); }
    static float coordinate(JSONObject args, String name, int limit) throws Exception {
        double value = args.getDouble(name);
        if (!Double.isFinite(value) || value < 0 || value >= limit) throw new IOException(t("화면 밖 좌표입니다: ") + name);
        return (float)value;
    }
    @Override public void close() { for (AccessibilityNodeInfo node : nodes.values()) node.recycle(); nodes.clear(); bounds.clear(); visibleNodes.clear(); }
}
