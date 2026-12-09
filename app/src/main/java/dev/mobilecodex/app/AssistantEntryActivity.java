package dev.mobilecodex.app;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.IOException;
import java.util.UUID;

import static dev.mobilecodex.app.core.Json.obj;

public final class AssistantEntryActivity extends Activity implements Engine.Ui {
    private static final int MICROPHONE_REQUEST = 1;
    private static final String FOLLOW_UP_THREAD = "followUpThread", FOLLOW_UP_ACCOUNT = "followUpAccount";
    private static final int PRIMARY = 0xfff1f6f7, SECONDARY = 0xffafbfca, ACCENT = 0xff93ebd4;
    private static AssistantEntryActivity visibleLocalCard;
    private InlineDictation dictation;
    private Engine engine;
    private AssistantSpeech localSpeech;
    private JSONObject destination, outgoing;
    private Engine.AssistantConversation continuation, localConversation;
    private String transcript = "", localReplyRequest = "", localReply = "";
    private String localApprovalId = "";
    private int destinationLookup;
    private boolean resumed, requested, askingPermission, resultPaused;
    private boolean readReplyOnFocus;
    private TextView status, words, control, keyboard, replay, followUp, stop;
    private VoiceMeter meter;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null || !Intent.ACTION_ASSIST.equals(getIntent().getAction()) || !unlocked()) {
            finish();
            return;
        }
        engine = ((MobileCodexApp) getApplication()).engine();
        continuation = continuationFrom(getIntent());
        buildPanel();
        PhoneUseService.collapseFloatingForAssistant();
        pauseResult();
        dictation = new InlineDictation(this, this::showRecognition, this::voiceEnded);
    }

    private void loadDestination() {
        destination = null;
        int lookup = ++destinationLookup;
        engine.assistantDestination(continuation, (value, error) -> runOnUiThread(() -> {
            if (isFinishing() || lookup != destinationLookup) return;
            if (error != null) {
                dictation.cancel();
                showError(error.getMessage());
                return;
            }
            destination = value;
            if (continuation == null) sendWhenReady();
            else if (resumed && hasWindowFocus() && unlocked()) dictation.start();
        }));
    }

    private boolean unlocked() {
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) return false;
        try { PhoneUseService.requireUnlocked(this); return true; }
        catch (IOException locked) { return false; }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!localReplyRequest.isEmpty() || !localReply.isEmpty()) visibleLocalCard = this;
        listenWhenFocused();
        sendWhenReady();
        presentLocalApproval();
        if (readReplyOnFocus) speakLocalReply();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (Intent.ACTION_ASSIST.equals(intent.getAction()) && dictation != null && !dictation.busy()
            && !askingPermission && outgoing == null && transcript.isBlank()) {
            restartListening(continuationFrom(intent));
        }
    }

    static Intent followUpIntent(Context context, Engine.AssistantConversation conversation) {
        return new Intent(Intent.ACTION_ASSIST, null, context, AssistantEntryActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(FOLLOW_UP_THREAD, conversation.threadId())
            .putExtra(FOLLOW_UP_ACCOUNT, conversation.accountKey());
    }

    private static Engine.AssistantConversation continuationFrom(Intent intent) {
        String threadId = intent.getStringExtra(FOLLOW_UP_THREAD), account = intent.getStringExtra(FOLLOW_UP_ACCOUNT);
        return threadId == null || account == null ? null : new Engine.AssistantConversation(threadId, account);
    }

    private void restartListening(Engine.AssistantConversation conversation) {
        if (localSpeech != null) localSpeech.stop();
        readReplyOnFocus = false;
        localReplyRequest = "";
        localReply = "";
        localApprovalId = "";
        localConversation = null;
        continuation = conversation;
        engine.unobserve(this);
        replay.setVisibility(View.GONE);
        followUp.setVisibility(View.GONE);
        stop.setVisibility(View.GONE);
        destination = null;
        destinationLookup++;
        requested = false;
        listenWhenFocused();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            listenWhenFocused();
            sendWhenReady();
            presentLocalApproval();
            if (readReplyOnFocus) speakLocalReply();
        }
        else if (dictation != null && !isFinishing() && (dictation.busy() || !transcript.isEmpty())) {
            if (!unlocked() || (dictation.busy() && !dictation.processingResult())) finish();
        }
    }

    private void listenWhenFocused() {
        if (dictation == null || requested || askingPermission || !resumed || !hasWindowFocus() || isFinishing()) return;
        if (!unlocked()) { finish(); return; }
        requested = true;
        if (engine.externalMicrophoneBusy()) { showError(getString(R.string.phone_external_in_progress)); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askingPermission = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MICROPHONE_REQUEST);
            return;
        }
        try {
            pauseResult();
            dictation.prepare(obj("scope", "assistant"));
            engine.restoreAccount();
            loadDestination();
            if (continuation == null) dictation.start();
        } catch (Exception error) { showError(error.getMessage()); }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode != MICROPHONE_REQUEST || isFinishing()) return;
        askingPermission = false;
        if (grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED) {
            showError(getString(R.string.assistant_mic_denied));
            return;
        }
        requested = false;
        listenWhenFocused();
    }

    private void showRecognition(JSONObject state) {
        String phase = state.optString("phase");
        if ("idle".equals(phase) || isFinishing()) return;
        status.setText(switch (phase) {
            case "listening" -> R.string.assistant_listening;
            case "transcribing" -> R.string.assistant_processing;
            default -> R.string.assistant_starting;
        });
        String partial = state.optString("partial");
        words.setMaxLines(3);
        words.setText(partial);
        words.setVisibility(partial.isBlank() ? View.GONE : View.VISIBLE);
        keyboard.setVisibility(View.GONE);
        meter.level = (float) state.optDouble("level", 0);
        meter.invalidate();
    }

    private void voiceEnded(String text, String error) {
        if (isFinishing() || !resumed) return;
        if (!error.isEmpty()) { showError(error); return; }
        if (text.isBlank()) return;
        if (!unlocked()) { finish(); return; }
        transcript = text;
        status.setText(R.string.assistant_processing);
        sendWhenReady();
    }

    private void sendWhenReady() {
        if (destination == null || transcript.isBlank() || !resumed || !hasWindowFocus() || isFinishing()) return;
        if (!unlocked()) { finish(); return; }
        JSONObject workspace = destination.optJSONObject("workspace");
        String requestId = UUID.randomUUID().toString();
        JSONObject args = obj("requestId", requestId, "text", transcript, "expectedThreadId", destination.optString("threadId"),
            "workspaceKey", workspace == null ? "" : workspace.optString("key"), "expectedTurnId", destination.optString("turnId"),
            "assistantAccountKey", destination.optString("assistantAccountKey"), "assistantFollowUp", continuation != null);
        transcript = "";
        if (PhoneUseService.beginAssistantResult(requestId)) {
            outgoing = args;
            finish();
        } else {
            sendOnCard(args, requestId);
        }
    }

    private void sendOnCard(JSONObject args, String requestId) {
        visibleLocalCard = this;
        localReplyRequest = requestId;
        status.setText(R.string.assistant_processing);
        words.setVisibility(View.GONE);
        control.setVisibility(View.VISIBLE);
        if (localSpeech == null) localSpeech = new AssistantSpeech(this, this::canSpeakLocalReply);
        engine.observe(this);
        engine.sendFromAssistant(args, approvalId -> {
            if (!requestId.equals(localReplyRequest) || isFinishing() || !unlocked()) return false;
            localApprovalId = approvalId;
            presentLocalApproval();
            return true;
        }, (value, error) -> runOnUiThread(() -> {
            if (error != null) showLocalReply(requestId, errorText(error));
            else if (requestId.equals(localReplyRequest)) {
                localConversation = Engine.AssistantConversation.from(value);
                stop.setEnabled(true);
                stop.setVisibility(View.VISIBLE);
            }
        }));
    }

    private void stopLocalTask() {
        if (localReplyRequest.isEmpty() || !stop.isShown() || !stop.isEnabled() || !canSpeakLocalReply() || isFinishing()) return;
        String requestId = localReplyRequest;
        stop.setEnabled(false);
        status.setText(R.string.assistant_stopping);
        engine.stopAssistant(requestId, (value, error) -> runOnUiThread(() -> {
            if (isFinishing() || !requestId.equals(localReplyRequest) || (error == null && value.optBoolean("ok"))) return;
            status.setText(R.string.assistant_processing);
            stop.setEnabled(true);
            Toast.makeText(this, R.string.assistant_stop_failed, Toast.LENGTH_SHORT).show();
        }));
    }

    private void presentLocalApproval() {
        if (localApprovalId.isEmpty() || !resumed || !hasWindowFocus() || isFinishing()) return;
        String id = localApprovalId;
        localApprovalId = "";
        if (!engine.isAssistantApprovalPending(id)) return;
        try {
            if (unlocked()) { AssistantActionActivity.open(this, id); return; }
        } catch (RuntimeException unavailable) { /* The window may have lost foreground access. */ }
        engine.cancelAssistantApproval(localReplyRequest);
    }

    @Override public void event(String name, JSONObject data) {
        if (!name.equals("assistant.progress") && !name.equals("assistant.reply")) return;
        String requestId = data.optString("requestId");
        if (name.equals("assistant.progress")) {
            String update = data.optString("text");
            runOnUiThread(() -> {
                if (requestId.isEmpty() || !requestId.equals(localReplyRequest) || isFinishing() || isDestroyed()
                        || !unlocked() || !stop.isEnabled() || update.isBlank()) return;
                words.setMaxLines(3);
                words.setText(update);
                words.setVisibility(View.VISIBLE);
            });
        } else {
            String error = data.optString("error");
            String reply = error.isBlank() ? data.optString("text") : error;
            runOnUiThread(() -> showLocalReply(requestId, reply));
        }
    }

    @Override public void approval(Engine.Approval approval) { }

    private void showLocalReply(String requestId, String reply) {
        if (isFinishing() || isDestroyed() || requestId.isEmpty() || !localReplyRequest.equals(requestId)) return;
        localReplyRequest = "";
        localApprovalId = "";
        stop.setVisibility(View.GONE);
        engine.unobserve(this);
        localReply = reply.isBlank() ? getString(R.string.assistant_empty_result) : reply;
        status.setText("Codex");
        words.setMaxLines(Integer.MAX_VALUE);
        words.setText(localReply);
        words.setVisibility(View.VISIBLE);
        replay.setVisibility(View.VISIBLE);
        followUp.setVisibility(localConversation == null ? View.GONE : View.VISIBLE);
        readReplyOnFocus = true;
        speakLocalReply();
    }

    private void speakLocalReply() {
        if (localSpeech != null && canSpeakLocalReply()) {
            readReplyOnFocus = false;
            localSpeech.speak(localReply);
        }
    }

    private boolean canSpeakLocalReply() { return resumed && hasWindowFocus() && unlocked() && !VoiceInput.active(); }

    private String errorText(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? getString(R.string.assistant_empty_result) : message;
    }

    @Override protected void onPause() {
        resumed = false;
        if (localSpeech != null) localSpeech.stop();
        if (dictation != null && (dictation.busy() || !transcript.isEmpty())) {
            dictation.cancel();
            transcript = "";
            if (!isFinishing()) finish();
        }
        super.onPause();
    }

    @Override protected void onStop() {
        super.onStop();
        if (visibleLocalCard == this) visibleLocalCard = null;
        if (!askingPermission || isFinishing()) resumeResult();
        JSONObject args = outgoing;
        outgoing = null;
        if (args != null && unlocked()) {
            String requestId = args.optString("requestId");
            engine.sendFromAssistant(args, approvalId -> PhoneUseService.launchAssistantApproval(requestId, approvalId),
                (value, error) -> runOnUiThread(() -> {
                    if (error != null) PhoneUseService.failAssistantResult(requestId, errorText(error));
                    else PhoneUseService.acceptAssistantResult(requestId, Engine.AssistantConversation.from(value));
                }));
        }
    }

    @Override protected void onDestroy() {
        if (engine != null) {
            if (!localApprovalId.isEmpty()) engine.cancelAssistantApproval(localReplyRequest);
            engine.unobserve(this);
        }
        if (localSpeech != null) localSpeech.close();
        resumeResult();
        super.onDestroy();
    }

    private void pauseResult() {
        if (resultPaused) return;
        resultPaused = true;
        PhoneUseService.assistantListening(true);
    }

    private void resumeResult() {
        if (!resultPaused) return;
        resultPaused = false;
        PhoneUseService.assistantListening(false);
    }

    static boolean localCardVisible() { return visibleLocalCard != null; }

    private void showError(String message) {
        status.setText(R.string.assistant_try_again);
        words.setText(message);
        words.setVisibility(View.VISIBLE);
        keyboard.setVisibility(View.VISIBLE);
        meter.level = 0;
        meter.invalidate();
    }

    private void requestControl() {
        dictation.cancel();
        if (!PhoneUseService.status(this).optBoolean("connected")) {
            startActivity(PhoneUseService.settingsIntent(this));
            finish();
            return;
        }
        var dialog = PhoneUseService.controlConsent(this, () -> {
            try { PhoneUseService.enableFromUi(); control.setVisibility(View.GONE); }
            catch (Exception error) { Toast.makeText(this, error.getMessage(), Toast.LENGTH_LONG).show(); }
        }, () -> {}).create();
        dialog.setOnDismissListener(ignored -> {
            if (!localReplyRequest.isEmpty() || !localReply.isEmpty()) return;
            requested = false;
            listenWhenFocused();
        });
        dialog.show();
    }

    private void openKeyboardFallback() {
        dictation.cancel();
        try { PhoneUseService.showFloatingChat(true); }
        catch (Exception unavailable) {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        finish();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(int resource, int size, int color) {
        TextView text = new TextView(this);
        if (resource != 0) text.setText(resource);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private TextView button(int resource, Runnable action) {
        TextView button = label(resource, 14, ACCENT);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setMinHeight(dp(48));
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void buildPanel() {
        FrameLayout backdrop = new FrameLayout(this);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(6), dp(8), dp(6));
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(0xff17242d);
        surface.setCornerRadius(dp(26));
        surface.setStroke(dp(1), 0xff49636a);
        card.setBackground(surface);
        card.setElevation(dp(10));
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        placement.setMargins(dp(14), 0, dp(14), dp(12));
        backdrop.addView(card, placement);
        backdrop.setOnApplyWindowInsetsListener((view, insets) -> {
            int bottom = Build.VERSION.SDK_INT >= 30 ? insets.getInsets(WindowInsets.Type.systemBars()).bottom
                : insets.getSystemWindowInsetBottom();
            if (placement.bottomMargin != dp(12) + bottom) {
                placement.bottomMargin = dp(12) + bottom;
                card.setLayoutParams(placement);
            }
            return insets;
        });
        setContentView(backdrop);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        meter = new VoiceMeter();
        row.addView(meter, new LinearLayout.LayoutParams(dp(38), dp(36)));
        status = label(R.string.assistant_starting, 17, PRIMARY);
        status.setPadding(dp(12), 0, dp(4), 0);
        status.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        TextView cancel = button(0, this::finish);
        cancel.setText("×");
        cancel.setTextSize(25);
        cancel.setContentDescription(getString(R.string.assistant_cancel));
        row.addView(cancel, new LinearLayout.LayoutParams(dp(48), dp(48)));
        card.addView(row);

        words = label(0, 14, SECONDARY);
        words.setMaxLines(3);
        words.setPadding(dp(50), 0, dp(14), dp(8));
        words.setVisibility(View.GONE);
        ScrollView details = new ScrollView(this) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(dp(200), MeasureSpec.AT_MOST));
            }
        };
        details.addView(words);
        card.addView(details);
        LinearLayout replyActions = new LinearLayout(this);
        replyActions.setGravity(Gravity.END);
        replay = button(R.string.assistant_read_result, this::speakLocalReply);
        replay.setVisibility(View.GONE);
        replyActions.addView(replay);
        followUp = button(R.string.assistant_follow_up, () -> {
            if (localConversation != null && canSpeakLocalReply() && !isFinishing()) restartListening(localConversation);
        });
        followUp.setVisibility(View.GONE);
        replyActions.addView(followUp);
        stop = button(R.string.assistant_stop_task, this::stopLocalTask);
        stop.setVisibility(View.GONE);
        replyActions.addView(stop);
        card.addView(replyActions);
        control = button(R.string.assistant_enable_control, this::requestControl);
        control.setVisibility(PhoneUseService.status(this).optBoolean("enabled") ? View.GONE : View.VISIBLE);
        card.addView(control);
        keyboard = button(R.string.assistant_write, this::openKeyboardFallback);
        keyboard.setVisibility(View.GONE);
        card.addView(keyboard);
    }

    private final class VoiceMeter extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float level;
        VoiceMeter() { super(AssistantEntryActivity.this); setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(ACCENT);
            for (int i = 0; i < 5; i++) {
                float center = getWidth() / 2f + dp(6) * (i - 2);
                float height = dp(5 + (2 - Math.abs(i - 2)) * (3 + 6 * level));
                float middle = getHeight() / 2f;
                canvas.drawRoundRect(center - dp(1.5f), middle - height / 2, center + dp(1.5f),
                    middle + height / 2, dp(2), dp(2), paint);
            }
        }
    }
}
