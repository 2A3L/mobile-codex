package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.*;
import android.content.pm.ResolveInfo;
import android.graphics.*;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.*;
import android.view.accessibility.*;
import android.widget.Button;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import dev.mobilecodex.app.Engine.AssistantControlResult;
import dev.mobilecodex.app.core.PhoneControlGate;
import dev.mobilecodex.app.core.ToolCatalog;
import static dev.mobilecodex.app.core.Json.*;

/** Explicitly enabled, visible Android automation. No event text logging or background recording. */
public final class PhoneUseService extends AccessibilityService {
    private static volatile PhoneUseService instance;
    private final PhoneControlGate gate = new PhoneControlGate();
    private volatile Object binding = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<CompletableFuture<JSONObject>> pending = ConcurrentHashMap.newKeySet();
    private final Runnable restoreAssistantProgress = () -> {
        if (instance == this && assistantResult != null) assistantResult.restoreProgress();
    };
    private long revision;
    private PhoneScreen screen;
    private GestureDescription runningGesture;
    private FocusedTextInput focusedTextInput;
    private Button stopButton;
    private FloatingChat floatingChat;
    // The main-thread voice result belongs to the request, even if Android unbinds its overlay.
    private static AssistantResultPanel assistantResult;

    static JSONObject status(Context context) {
        PhoneUseService service = instance;
        boolean connected = service != null, enabled = connected && service.gate.enabled();
        return obj("connected", connected, "enabled", enabled, "floating", connected && service.floatingChat != null && service.floatingChat.visible(), "floatingChatOpen", connected && service.floatingChat != null && service.floatingChat.editing(), "voiceInputActive", VoiceInput.active(), "screenshotsSupported", Build.VERSION.SDK_INT >= 30,
            "status", enabled ? t("휴대폰 제어 켜짐") : connected ? t("접근성 연결됨 · 제어 꺼짐") : t("접근성 권한 필요"));
    }
    static void closeFloatingForUpdate() {
        PhoneUseService service = instance;
        if (service != null && service.floatingChat != null) service.floatingChat.close();
        closeAssistantResult();
    }
    static void collapseFloatingForAssistant() {
        PhoneUseService service = instance;
        if (service != null && service.floatingChat != null) service.floatingChat.collapseForAction();
    }
    static void assistantListening(boolean active) {
        if (assistantResult != null) assistantResult.listening(active);
    }
    static boolean beginAssistantResult(String requestId) {
        PhoneUseService service = instance;
        if (service == null) {
            closeAssistantResult();
            return false;
        }
        if (assistantResult == null) {
            Engine engine = ((MobileCodexApp) service.getApplication()).engine();
            assistantResult = new AssistantResultPanel(service, engine);
        }
        assistantResult.attachOverlay(service);
        if (assistantResult.begin(requestId)) return true;
        closeAssistantResult();
        return false;
    }
    static void failAssistantResult(String requestId, String error) {
        if (assistantResult != null) assistantResult.finish(requestId, "", error);
    }
    static void acceptAssistantResult(String requestId, Engine.AssistantConversation conversation) {
        if (assistantResult != null) assistantResult.accepted(requestId, conversation);
    }
    static boolean launchAssistantApproval(String requestId, String approvalId) {
        return assistantResult != null && assistantResult.launchApproval(requestId, approvalId);
    }
    static Object controlBinding() {
        PhoneUseService service = instance;
        return service == null ? null : service.binding;
    }
    boolean canShowAssistantProgress() {
        return (screen == null || SystemClock.uptimeMillis() > screen.validThrough())
            && pending.isEmpty() && runningGesture == null;
    }
    static void assistantApprovalClosed() {
        PhoneUseService service = instance;
        if (service != null) service.scheduleAssistantProgress();
    }
    void scheduleAssistantProgress() {
        main.post(() -> {
            if (instance != this || assistantResult == null) return;
            main.removeCallbacks(restoreAssistantProgress);
            // Allow a following screen probe to start without flashing the card over it.
            long restoreAt = SystemClock.uptimeMillis() + 300;
            if (screen != null) restoreAt = Math.max(restoreAt, screen.validThrough() + 1);
            main.postAtTime(restoreAssistantProgress, restoreAt);
        });
    }
    static void requestAssistantControl(String requestId, Object expectedBinding, BooleanSupplier claimApproval, Consumer<AssistantControlResult> finished) {
        PhoneUseService service = instance;
        if (service == null) { finished.accept(AssistantControlResult.DISCONNECTED); return; }
        service.main.post(() -> {
            if (service != instance || service.binding != expectedBinding) finished.accept(AssistantControlResult.DISCONNECTED);
            else if (assistantResult == null) finished.accept(AssistantControlResult.NOT_GRANTED);
            else assistantResult.requestControl(requestId, claimApproval, finished);
        });
    }
    static void cancelAssistantControl(String requestId, Object expectedBinding) {
        PhoneUseService service = instance;
        if (service != null) service.main.post(() -> {
            if (service == instance && service.binding == expectedBinding && assistantResult != null)
                assistantResult.cancelControl(requestId);
        });
    }
    private static void closeAssistantResult() {
        if (assistantResult == null) return;
        assistantResult.close();
        assistantResult = null;
    }
    static void voiceInputChanged() {
        if (assistantResult != null) assistantResult.voiceInputChanged();
        PhoneUseService service = instance;
        if (service == null) return;
        service.invalidate();
        if (service.floatingChat != null) service.floatingChat.voiceChanged();
        service.changed();
    }
    static void showFloatingChat(boolean expanded) throws Exception {
        PhoneUseService service = instance;
        if (service == null) throw new IOException(t("접근성 설정에서 Mobile Codex 휴대폰 제어를 먼저 연결해 주세요."));
        service.requireUnlocked();
        Engine engine = ((MobileCodexApp) service.getApplication()).engine();
        if (service.floatingChat == null) service.floatingChat = new FloatingChat(service, engine);
        service.floatingChat.show(expanded);
        engine.restoreAccount();
        service.changed();
    }
    static Intent settingsIntent(Context context) {
        // Service-detail actions are not part of the public SDK; use the supported settings entry.
        return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
    }
    static AlertDialog.Builder controlConsent(Context context, Runnable agree, Runnable cancel) {
        return new AlertDialog.Builder(context).setTitle(t("휴대폰 제어 켜기"))
            .setMessage(t("Codex가 요청을 수행하면서 다른 앱의 화면 내용과 스크린샷을 AI 서비스로 전송하고 탭·입력·스크롤할 수 있습니다. 화면 정보는 Codex 대화 기록에 남을 수 있습니다. 화면 위의 중지 버튼이나 앱 설정에서 언제든 끌 수 있습니다."))
            .setPositiveButton(t("동의하고 켜기"), (dialog, which) -> agree.run())
            .setNegativeButton(t("취소"), (dialog, which) -> cancel.run())
            .setOnCancelListener(dialog -> cancel.run());
    }
    /** Only called after local user consent; never exposed as a model tool. */
    static void enableFromUi() throws Exception {
        PhoneUseService service = instance;
        if (service == null) throw new IOException(t("Android 접근성 설정에서 Mobile Codex 휴대폰 제어를 먼저 켜 주세요."));
        service.enableFromUi(() -> true);
    }
    synchronized boolean enableFromUi(BooleanSupplier claimApproval) throws Exception {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
        if (instance != this) return false;
        requireUnlocked();
        if (!claimApproval.getAsBoolean()) return false;
        showStopButton();
        if (Build.VERSION.SDK_INT >= 33) FocusedTextInput.setEnabled(this, true);
        invalidate(); gate.enable(); changed();
        return true;
    }
    /** Revocation is synchronous even if Engine's serial I/O queue is occupied. */
    static void stopControl() {
        PhoneUseService service = instance;
        if (service == null) return;
        Engine engine = service.getApplication() instanceof MobileCodexApp app ? app.engine() : null;
        synchronized (service) {
            if (engine != null) {
                engine.cancelAssistantControl();
                engine.revokeAssistantApprovals();
            }
            service.gate.stop();
        }
        if (engine != null) engine.cancelExternalPhoneAction(null);
        for (CompletableFuture<JSONObject> future : service.pending)
            future.completeExceptionally(new IOException(t("휴대폰 제어가 중지되었습니다.")));
        Runnable cleanup = () -> {
            // A delayed cleanup from an earlier stop must not remove a newly enabled stop button.
            AudioPlaybackService.stopForControl(service);
            if (service != instance || service.gate.enabled()) return;
            if (assistantResult != null) assistantResult.cancelControl();
            service.invalidate(); service.removeStopButton();
            if (Build.VERSION.SDK_INT >= 33) FocusedTextInput.setEnabled(service, false);
            service.changed();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run(); else service.main.post(cleanup);
    }
    @Override protected void onServiceConnected() {
        gate.stop();
        binding = new Object();
        instance = this;
        if (Build.VERSION.SDK_INT >= 33) FocusedTextInput.setEnabled(this, false);
        if (assistantResult != null) assistantResult.attachOverlay(this);
        changed();
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!gate.enabled() || screen == null) return;
        int sourceWindow = event.getWindowId();
        boolean targetOrUnknown = sourceWindow == screen.windowId || sourceWindow < 0;
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (targetOrUnknown) invalidate();
                else if (!screen.coordinateTargetsChanged && !isOwnOverlayWindow(sourceWindow))
                    screen.coordinateTargetsChanged = true;
            }
            case AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                if (targetOrUnknown && focusedTextInput != null) invalidate();
            }
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                // The assistant updates its own overlays while a tool is running.
                if (targetOrUnknown || !isOwnOverlayWindow(sourceWindow)) invalidate();
            }
        }
    }
    private boolean isOwnOverlayWindow(int id) {
        boolean own = false;
        for (AccessibilityWindowInfo window : getWindows()) {
            try {
                if (window.getId() != id || window.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root != null) {
                    try { own = getPackageName().equals(PhoneScreen.value(root.getPackageName())); }
                    finally { root.recycle(); }
                }
            } finally { window.recycle(); }
        }
        return own;
    }
    @Override public void onInterrupt() { stopControl(); }
    @Override public boolean onUnbind(Intent intent) { disconnect(); return super.onUnbind(intent); }
    @Override public void onDestroy() { disconnect(); super.onDestroy(); }
    private void disconnect() {
        main.removeCallbacks(restoreAssistantProgress);
        gate.stop(); for (CompletableFuture<JSONObject> future : pending) future.completeExceptionally(new IOException(t("접근성 연결이 끊어졌습니다.")));
        runningGesture = null;
        AudioPlaybackService.stopForControl(this);
        if (assistantResult != null) assistantResult.detachOverlay(this);
        invalidate(); removeStopButton(); if (floatingChat != null) { floatingChat.close(); floatingChat = null; } if (instance == this) instance = null; changed();
    }
    private void changed() {
        if (getApplication() instanceof MobileCodexApp app) app.engine().phoneStateChanged();
    }
    private void invalidate() {
        revision++;
        if (screen != null) { screen.close(); screen = null; scheduleAssistantProgress(); }
        if (focusedTextInput != null) { focusedTextInput.close(); focusedTextInput = null; }
    }
    private void requireUnlocked() throws IOException {
        requireUnlocked(this);
    }
    static void requireUnlocked(Context context) throws IOException {
        KeyguardManager lock = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        if ((lock != null && lock.isDeviceLocked()) || (power != null && !power.isInteractive()))
            throw new IOException(t("기기의 잠금을 직접 해제하고 화면을 켜 주세요."));
    }
    private void showStopButton() {
        if (stopButton != null) return;
        Button button = new Button(this); button.setText(t("휴대폰 제어 중지")); button.setTextSize(13);
        button.setTextColor(Color.WHITE); button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(125, 37, 37)));
        button.setContentDescription(t("Codex의 휴대폰 제어 즉시 중지"));
        button.setOnClickListener(v -> {
            if (v != stopButton || !gate.enabled()) return;
            stopControl();
            if (assistantResult != null) assistantResult.stopForegroundTask();
        });
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.END; params.y = Math.round(48 * getResources().getDisplayMetrics().density);
        // Human drag keeps the stop affordance from permanently covering another app's controls.
        float[] drag = new float[4]; boolean[] moved = new boolean[1];
        button.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                drag[0] = event.getRawX(); drag[1] = event.getRawY(); drag[2] = params.x; drag[3] = params.y; moved[0] = false; return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                float dx = event.getRawX() - drag[0], dy = event.getRawY() - drag[1];
                if (Math.abs(dx) + Math.abs(dy) > 12 * getResources().getDisplayMetrics().density) moved[0] = true;
                if (moved[0]) {
                    DisplayMetrics size = metrics();
                    params.x = Math.max(0, Math.min(size.widthPixels - view.getWidth(), (int)(drag[2] - dx)));
                    params.y = Math.max(0, Math.min(size.heightPixels - view.getHeight(), (int)(drag[3] + dy)));
                    getSystemService(WindowManager.class).updateViewLayout(view, params); invalidate();
                }
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP) { if (!moved[0]) view.performClick(); return true; }
            return event.getActionMasked() == MotionEvent.ACTION_CANCEL;
        });
        getSystemService(WindowManager.class).addView(button, params); stopButton = button;
    }
    private void removeStopButton() {
        if (stopButton != null) { try { getSystemService(WindowManager.class).removeView(stopButton); } catch (IllegalArgumentException ignored) {} stopButton = null; }
    }
    private Rect stopBounds() {
        Rect bounds = new Rect();
        if (stopButton != null) { int[] xy = new int[2]; stopButton.getLocationOnScreen(xy); bounds.set(xy[0], xy[1], xy[0] + stopButton.getWidth(), xy[1] + stopButton.getHeight()); }
        return bounds;
    }
    @SuppressWarnings("deprecation")
    private DisplayMetrics metrics() {
        DisplayMetrics metrics = new DisplayMetrics(); getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(metrics); return metrics;
    }
    private void requireDefaultDisplay(AccessibilityNodeInfo node) throws IOException {
        if (Build.VERSION.SDK_INT >= 30) {
            AccessibilityWindowInfo window = node.getWindow();
            if (window != null) {
                try { if (window.getDisplayId() != Display.DEFAULT_DISPLAY) throw new IOException(t("기기의 기본 화면에서 앱을 열어 주세요. 외부 화면은 제어하지 않습니다.")); }
                finally { window.recycle(); }
            }
        }
    }
    record CliConsent(PhoneUseService service, long ticket) {
        void check() throws IOException {
            if (service != instance) throw new IOException("Android Accessibility disconnected.");
            service.gate.check(ticket);
            service.requireUnlocked();
            service.gate.check(ticket);
        }
        JSONObject execute(String tool, JSONObject args, long deadline, BooleanSupplier connected) throws Exception {
            return service.execute(tool, args, ticket, deadline, connected);
        }
        CompletableFuture<JSONObject> probeScreen(JSONObject args, long deadline, BooleanSupplier connected) {
            return service.postTool("mobile_phone_screen", args, ticket, deadline, connected);
        }
    }
    @FunctionalInterface interface ActionPermission { void check() throws IOException; }

    static CliConsent cliConsent() throws IOException {
        PhoneUseService service = instance;
        if (service == null) throw new IOException("Android Accessibility disconnected.");
        return new CliConsent(service, service.gate.ticket());
    }

    static CliConsent activeConsent() {
        try { return cliConsent(); }
        catch (IOException | IllegalStateException disabled) { return null; }
    }

    private static JSONObject nowPlaying(Context context, JSONObject args) throws Exception {
        Object packageName = args.opt("package");
        Object includeState = args.opt("includeState");
        if ((packageName != null && !(packageName instanceof String)) || (includeState != null && !(includeState instanceof Boolean)))
            throw new IOException(context.getString(R.string.phone_external_invalid_request));
        return PhoneIntegrations.nowPlaying(context, (String) packageName, Boolean.TRUE.equals(includeState));
    }

    static JSONObject execute(Context context, String tool, JSONObject args) throws Exception {
        if (tool.equals("mobile_phone_status")) return ToolCatalog.result(true, status(context).toString());
        if (tool.equals("mobile_phone_now_playing")) {
            requireUnlocked(context);
            return ToolCatalog.result(true, nowPlaying(context, args).toString());
        }
        PhoneUseService service = instance;
        if (service == null) throw new IOException(t("접근성 서비스가 연결되어 있지 않습니다. 설정 → 도구 → 접근성 설정을 열어 주세요."));
        return service.execute(tool, args, service.gate.ticket(), SystemClock.elapsedRealtime() + 12_000, () -> true);
    }

    private JSONObject execute(String tool, JSONObject args, long ticket, long deadline, BooleanSupplier connected) throws Exception {
        CompletableFuture<JSONObject> future = postTool(tool, args, ticket, deadline, connected);
        try { return future.get(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) { throw new IOException(t("휴대폰 응답 시간이 초과되었습니다. 실행 여부를 화면에서 확인해 주세요."), e); }
        finally { future.cancel(false); }
    }
    private CompletableFuture<JSONObject> postTool(String tool, JSONObject args, long ticket, long deadline, BooleanSupplier connected) {
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        pending.add(future);
        future.whenComplete((value, error) -> {
            pending.remove(future);
            scheduleAssistantProgress();
        });
        main.post(() -> {
            try {
                if (future.isDone()) return;
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("The Android command timed out.");
                if (!connected.getAsBoolean()) throw new IOException("The Android command was cancelled before dispatch.");
                new CliConsent(this, ticket).check();
                if (assistantResult != null &&
                    (tool.equals("mobile_phone_screen") || (tool.equals("mobile_phone_action") && !args.optString("action").equals("media_control"))))
                    assistantResult.hideWhileActing();
                ActionPermission permission = () -> {
                    requireAutomationView();
                    new CliConsent(this, ticket).check();
                    if (future.isDone() || SystemClock.elapsedRealtime() >= deadline || !connected.getAsBoolean())
                        throw new IOException("The Android command was cancelled before dispatch.");
                };
                switch (tool) {
                    case "mobile_phone_apps" -> success(future, ticket, apps());
                    case "mobile_phone_screen" -> observe(args, ticket, deadline, connected, future);
                    case "mobile_phone_action" -> act(args, ticket, future, permission);
                    case "mobile_phone_now_playing" -> success(future, ticket, nowPlaying(this, args));
                    case "mobile_phone_play_audio" -> {
                        requireAutomationView();
                        Intent intent = PhoneIntegrations.audioIntent(this, args.getString("contentUri"));
                        invalidate();
                        CliConsent consent = new CliConsent(this, ticket);
                        if (!AudioPlaybackService.request(this, consent, intent, args.optString("title"), true, future, permission::check)) {
                            permission.check();
                            success(future, ticket, PhoneIntegrations.openExternalAudioPlayer(this, intent));
                        }
                    }
                    case "mobile_phone_compose_email", "mobile_phone_open_music" -> {
                        requireAutomationView();
                        JSONObject result = switch (tool) {
                            case "mobile_phone_compose_email" -> PhoneIntegrations.composeEmail(this,
                                args.getString("recipient"), args.getString("subject"), args.getString("body"), permission);
                            default -> PhoneIntegrations.openMusic(this, args.optString("package"), permission);
                        };
                        invalidate();
                        success(future, ticket, result);
                    }
                    default -> throw new IOException(t("알 수 없는 휴대폰 도구입니다."));
                }
            } catch (Exception e) { future.completeExceptionally(e); }
        });
        return future;
    }
    private void success(CompletableFuture<JSONObject> future, long ticket, JSONObject value) {
        try { gate.check(ticket); future.complete(ToolCatalog.result(true, value.toString())); }
        catch (Exception e) { future.completeExceptionally(e); }
    }
    private JSONObject apps() {
        JSONArray apps = new JSONArray(); Set<String> seen = new HashSet<>();
        for (ResolveInfo app : getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            if (app.activityInfo != null && seen.add(app.activityInfo.packageName))
                apps.put(obj("package", app.activityInfo.packageName, "label", app.loadLabel(getPackageManager()).toString()));
        }
        return obj("apps", apps);
    }
    private void observe(JSONObject args, long ticket, long deadline, BooleanSupplier connected,
                         CompletableFuture<JSONObject> future) throws Exception {
        requireAutomationView();
        String waitForPackage = args.optString("waitForPackage");
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            if (waitForPackage.isEmpty()) {
                invalidate();
                throw new IOException(t("활성 화면을 읽을 수 없습니다. 앱을 열고 다시 시도해 주세요."));
            }
            success(future, ticket, obj("status", "waiting"));
            return;
        }
        try {
            if (!waitForPackage.isEmpty() && !waitForPackage.equals(PhoneScreen.value(root.getPackageName()))) {
                success(future, ticket, obj("status", "waiting"));
                return;
            }
            requireDefaultDisplay(root);
            DisplayMetrics metrics = metrics();
            PhoneScreen candidate = new PhoneScreen(root, revision + 1, metrics.widthPixels, metrics.heightPixels);
            try {
                if (!candidate.hasVisibleNode(args)) {
                    success(future, ticket, obj("status", "waiting"));
                    return;
                }
                if (future.isDone()) return;
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("The Android command timed out.");
                if (!connected.getAsBoolean()) throw new IOException("The Codex connection ended before the Android command ran.");
                new CliConsent(this, ticket).check();
                invalidate();
                screen = candidate;
                if (Build.VERSION.SDK_INT >= 33) focusedTextInput = FocusedTextInput.capture(this, root);
            } finally { if (screen != candidate) candidate.close(); }
        }
        finally { root.recycle(); }
        PhoneScreen captured = screen;
        captured.data.put("focusedTextInputAvailable", focusedTextInput != null);
        captured.data.put("focusedTextInputMultiline", focusedTextInput != null && focusedTextInput.acceptsMultiline());
        if (focusedTextInput != null) captured.data.put("focusedEditorAction", focusedTextInput.editorActionName());
        Boolean mediaActive = PhoneIntegrations.deviceMediaActive(this);
        if (mediaActive != null) captured.data.put("deviceMediaActive", mediaActive);
        Rect overlay = stopBounds();
        Rect chat = floatingChat == null ? new Rect() : floatingChat.bounds(); captured.data.put("floatingChatBounds", array(chat.left, chat.top, chat.right, chat.bottom));
        Rect reply = assistantResult == null ? new Rect() : assistantResult.bounds();
        captured.data.put("assistantResultBounds", array(reply.left, reply.top, reply.right, reply.bottom));
        captured.data.put("stopButtonBounds", array(overlay.left, overlay.top, overlay.right, overlay.bottom));
        if (!waitForPackage.isEmpty() && (args.opt("waitForEnabled") instanceof Boolean
                || !args.optString("waitForDescription").isEmpty() || !args.optString("waitForStateDescription").isEmpty())) {
            finishReadinessProbe(captured, ticket, deadline, connected, future);
            return;
        }
        if (!args.optBoolean("screenshot", true)) { success(future, ticket, captured.data); return; }
        if (Build.VERSION.SDK_INT < 30 || captured.passwordVisible) {
            captured.data.put("screenshotUnavailable", captured.passwordVisible ? t("비밀번호 필드가 보이는 화면은 이미지로 전송하지 않습니다.") : t("Android 10은 화면 요소로 조작합니다. 스크린샷 API는 Android 11 이상에서 제공됩니다."));
            success(future, ticket, captured.data); return;
        }
        capture(captured, ticket, future);
    }
    private void finishReadinessProbe(PhoneScreen captured, long ticket, long deadline, BooleanSupplier connected,
                                      CompletableFuture<JSONObject> future) {
        AccessibilityServiceInfo configuration = getServiceInfo();
        // Android can deliver the accessibility event for the matching change after our first read.
        main.postDelayed(() -> {
            if (future.isDone()) return;
            try {
                requireAutomationView();
                if (SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("Waiting for the requested Android screen timed out.");
                if (!connected.getAsBoolean())
                    throw new IOException("The Codex connection ended before the Android screen wait completed.");
                new CliConsent(this, ticket).check();
                success(future, ticket, screen == captured && !captured.coordinateTargetsChanged
                    ? captured.data : obj("status", "waiting"));
            } catch (Exception error) { future.completeExceptionally(error); }
        }, configuration == null ? 0 : configuration.notificationTimeout);
    }
    @android.annotation.TargetApi(30)
    private void capture(PhoneScreen captured, long ticket, CompletableFuture<JSONObject> future) {
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult result) {
                HardwareBuffer buffer = result.getHardwareBuffer(); Bitmap hardware = null, bitmap = null;
                try {
                    if (future.isDone()) return;
                    gate.check(ticket); requireUnlocked(); requireAutomationView();
                    if (screen != captured || revision != captured.revision || captured.coordinateTargetsChanged)
                        throw new IOException(t("캡처 중 화면이 변경되었습니다. 화면을 다시 읽어 주세요."));
                    hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                    if (hardware == null) throw new IOException(t("화면 이미지 변환에 실패했습니다."));
                    bitmap = hardware.copy(Bitmap.Config.ARGB_8888, false);
                    if (bitmap == null || bitmap.getWidth() != captured.width || bitmap.getHeight() != captured.height)
                        throw new IOException(t("화면 크기가 변경되었습니다. 화면을 다시 읽어 주세요."));
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 80, bytes)) throw new IOException(t("화면 이미지 인코딩에 실패했습니다."));
                    gate.check(ticket);
                    JSONObject output = ToolCatalog.result(true, captured.data.toString());
                    output.getJSONArray("contentItems").put(obj("type", "inputImage", "imageUrl", "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)));
                    future.complete(output);
                } catch (Exception e) { future.completeExceptionally(e); }
                finally { if (bitmap != null) bitmap.recycle(); if (hardware != null) hardware.recycle(); buffer.close(); }
            }
            @Override public void onFailure(int errorCode) {
                try { captured.data.put("screenshotUnavailable", t("Android가 화면 캡처를 허용하지 않았습니다 (") + errorCode + t("). 화면 요소만 반환합니다.")); success(future, ticket, captured.data); }
                catch (Exception e) { future.completeExceptionally(e); }
            }
        });
    }
    private void act(JSONObject args, long ticket, CompletableFuture<JSONObject> future, ActionPermission permission) throws Exception {
        requireAutomationView();
        String action = args.getString("action");
        Integer global = switch (action) {
            case "back" -> GLOBAL_ACTION_BACK; case "home" -> GLOBAL_ACTION_HOME; case "recents" -> GLOBAL_ACTION_RECENTS;
            case "notifications" -> GLOBAL_ACTION_NOTIFICATIONS; case "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS; default -> null;
        };
        if (global != null) {
            permission.check();
            boolean accepted = performGlobalAction(global);
            invalidate(); success(future, ticket, obj("accepted", accepted, "action", action)); return;
        }
        if (action.equals("open_app")) {
            String name = args.getString("package"); Intent launch = getPackageManager().getLaunchIntentForPackage(name);
            if (launch == null) throw new IOException(t("실행 가능한 앱이 없습니다. mobile_phone_apps로 패키지 이름을 확인해 주세요."));
            permission.check();
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); invalidate(); success(future, ticket, obj("accepted", true, "package", name)); return;
        }
        if (action.equals("media_control")) {
            if (args.length() != 3 || !(args.opt("package") instanceof String target) ||
                    !(args.opt("mediaAction") instanceof String operation))
                throw new IOException(getString(R.string.phone_external_invalid_request));
            PhoneIntegrations.controlMedia(this, target, operation, permission);
            invalidate();
            success(future, ticket, obj("accepted", true, "action", action, "package", target,
                "mediaAction", operation, "verify", "mobile_phone_now_playing"));
            return;
        }
        if (action.equals("open_url")) {
            if (args.length() != 2 || !(args.opt("url") instanceof String url))
                throw new IOException(getString(R.string.phone_url_invalid));
            PhoneIntegrations.openUrl(this, url, permission);
            invalidate();
            success(future, ticket, obj("accepted", true, "action", action, "verify", "mobile_phone_screen"));
            return;
        }
        if (action.equals("open_file") || action.equals("share_file")) {
            JSONArray selection = args.getJSONArray("files");
            List<PhoneIntegrations.WorkspaceFile> files = new ArrayList<>(selection.length());
            for (int i = 0; i < selection.length(); i++) {
                JSONObject file = selection.getJSONObject(i);
                files.add(new PhoneIntegrations.WorkspaceFile(Uri.parse(file.getString("contentUri")), file.optString("mime")));
            }
            PhoneIntegrations.handoffWorkspaceFiles(this, files, action.equals("share_file"), permission);
            invalidate();
            success(future, ticket, obj("accepted", true, "action", action, "fileCount", files.size(), "verify", "mobile_phone_screen"));
            return;
        }
        if (screen == null) throw new IOException(t("mobile_phone_screen으로 화면을 먼저 읽어 주세요."));
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new IOException(t("활성 화면이 없습니다."));
        DisplayMetrics metrics = metrics();
        try {
            requireDefaultDisplay(root);
            screen.requireFresh(args.optString("snapshotId"), revision, root.getWindowId(),
                PhoneScreen.value(root.getPackageName()), metrics.widthPixels, metrics.heightPixels);
            if (action.equals("insert_text") || action.equals("editor_action")) {
                actOnFocusedEditor(action, args, root, ticket, future, permission);
                return;
            }
        }
        finally { root.recycle(); }
        if (!args.optString("nodeId").isEmpty()) {
            String nodeId = args.getString("nodeId");
            AccessibilityNodeInfo node = action.equals("tap") ? screen.tapTarget(nodeId) : screen.node(nodeId);
            AccessibilityWindowInfo window = node.getWindow();
            if (window != null) {
                try { if (window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) throw new IOException(t("접근성 제어창은 사용자가 직접 조작합니다.")); }
                finally { window.recycle(); }
            }
            if (action.equals("select_text")) {
                if (!(args.opt("text") instanceof String fragment) || args.has("x") || args.has("y") || args.has("editorAction"))
                    throw new IOException("Provide the exact text fragment and editor nodeId for selection.");
                int start = screen.selectionStart(nodeId, node, fragment), end = start + fragment.length();
                Bundle selection = new Bundle();
                selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start);
                selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
                permission.check();
                boolean accepted = (node.getTextSelectionStart() == start && node.getTextSelectionEnd() == end)
                    || node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
                invalidate();
                success(future, ticket, obj("accepted", accepted, "action", action, "verify", "mobile_phone_screen",
                    "selectionStart", start, "selectionEnd", end));
                return;
            }
            int nativeAction = switch (action) {
                case "tap" -> AccessibilityNodeInfo.ACTION_CLICK; case "long_press" -> AccessibilityNodeInfo.ACTION_LONG_CLICK;
                case "set_text" -> AccessibilityNodeInfo.ACTION_SET_TEXT; case "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                case "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD; default -> throw new IOException(t("이 작업은 화면 요소를 사용하지 않습니다."));
            };
            Bundle arguments = new Bundle();
            if (action.equals("set_text")) {
                if (!node.isEditable()) throw new IOException(t("입력 가능한 요소가 아닙니다."));
                String text = args.getString("text"); if (text.length() > 50000) throw new IOException(t("입력할 텍스트가 너무 깁니다."));
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            }
            permission.check();
            boolean accepted = node.performAction(nativeAction, arguments); invalidate();
            success(future, ticket, obj("accepted", accepted, "action", action, "verify", "mobile_phone_screen")); return;
        }
        if (!Set.of("tap", "long_press", "swipe").contains(action)) throw new IOException(t("이 작업에는 화면 요소 nodeId가 필요합니다."));
        if (screen.coordinateTargetsChanged)
            throw new IOException(t("화면이 바뀌었거나 오래된 좌표입니다. mobile_phone_screen으로 다시 확인해 주세요."));
        float x = PhoneScreen.coordinate(args, "x", screen.width), y = PhoneScreen.coordinate(args, "y", screen.height);
        float endX = action.equals("swipe") ? PhoneScreen.coordinate(args, "endX", screen.width) : x;
        float endY = action.equals("swipe") ? PhoneScreen.coordinate(args, "endY", screen.height) : y;
        Rect overlay = stopBounds();
        Rect chat = floatingChat == null ? new Rect() : floatingChat.bounds();
        Rect gestureBounds = new Rect((int)Math.min(x, endX), (int)Math.min(y, endY), (int)Math.max(x, endX) + 1, (int)Math.max(y, endY) + 1);
        if (Rect.intersects(chat, gestureBounds)) throw new IOException(t("플로팅 대화창은 사용자가 직접 조작합니다. 다른 영역을 선택해 주세요."));
        if (assistantResult != null && Rect.intersects(assistantResult.bounds(), gestureBounds))
            throw new IOException("The assistant response covers that location. Use an accessibility node or wait for the user to close the card.");
        // Never let an agent hide or activate its own emergency stop control.
        if (Rect.intersects(overlay, new Rect((int)Math.min(x, endX), (int)Math.min(y, endY), (int)Math.max(x, endX) + 1, (int)Math.max(y, endY) + 1)))
            throw new IOException(t("중지 버튼 영역은 직접 조작할 수 없습니다."));
        long duration = action.equals("swipe") ? args.optLong("durationMs", 400) : action.equals("long_press") ? 650 : 70;
        if (duration < 1 || duration > 2000) throw new IOException(t("제스처 시간은 2초 이하여야 합니다."));
        Path path = new Path(); path.moveTo(x, y); if (action.equals("swipe")) path.lineTo(endX, endY);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
        permission.check();
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription description) {
                if (runningGesture == gesture) runningGesture = null;
                success(future, ticket, obj("accepted", true, "action", action, "verify", "mobile_phone_screen"));
                scheduleAssistantProgress();
            }
            @Override public void onCancelled(GestureDescription description) {
                if (runningGesture == gesture) runningGesture = null;
                success(future, ticket, obj("accepted", false, "action", action, "reason", "Android cancelled gesture; inspect before retrying"));
                scheduleAssistantProgress();
            }
        }, main);
        invalidate();
        if (dispatched) runningGesture = gesture;
        else success(future, ticket, obj("accepted", false, "action", action));
    }

    private void actOnFocusedEditor(String action, JSONObject args, AccessibilityNodeInfo root, long ticket,
                                    CompletableFuture<JSONObject> future, ActionPermission permission) throws Exception {
        if (Build.VERSION.SDK_INT < 33 || focusedTextInput == null || !focusedTextInput.stillFocused(this, root))
            throw new IOException(getString(R.string.phone_focused_input_unavailable));
        String text = null, editorAction = null;
        if (action.equals("insert_text")) {
            if (args.has("nodeId") || args.has("editorAction") || !(args.opt("text") instanceof String input)
                    || !isFocusedInputText(input, focusedTextInput.acceptsMultiline()))
                throw new IOException(getString(R.string.phone_focused_input_invalid));
            text = input;
        } else {
            editorAction = focusedTextInput.editorActionName();
            if (args.has("nodeId") || args.has("text") || editorAction == null || !editorAction.equals(args.opt("editorAction")))
                throw new IOException(getString(R.string.phone_focused_editor_action_invalid));
        }
        synchronized (this) {
            permission.check();
            if (text != null) focusedTextInput.insert(text);
            else focusedTextInput.performEditorAction(editorAction);
        }
        invalidate();
        success(future, ticket, obj("accepted", true, "status", "dispatched", "action", action, "verify", "mobile_phone_screen"));
    }

    static boolean isFocusedInputText(String text, boolean multiline) {
        return !text.isEmpty() && text.length() <= 50000 &&
            text.chars().noneMatch(c -> (Character.isISOControl(c) && !(multiline && c == '\n')) || c == 0x2028 || c == 0x2029);
    }

    private void requireAutomationView() throws IOException {
        if (getApplication() instanceof MobileCodexApp app && app.engine().assistantApprovalVisible())
            throw new IOException(getString(R.string.phone_external_in_progress));
        if (AssistantEntryActivity.localCardVisible()) throw new IOException(getString(R.string.assistant_local_card_control_paused));
        if (AssistantIntegrationsSettings.editing()) throw new IOException(getString(R.string.phone_external_settings_secure));
        if (VoiceInput.active()) throw new IOException(t("사용자가 음성 입력 중입니다. 인식이 끝날 때까지 화면 읽기·조작을 기다려 주세요."));
        if (floatingChat != null && floatingChat.editing()) throw new IOException(t("플로팅 대화창에서 사용자가 입력 중입니다. 창을 접거나 지시를 보낼 때까지 화면 읽기·조작을 기다려 주세요."));
    }
}
