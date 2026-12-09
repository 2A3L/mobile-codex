package dev.mobilecodex.app;

import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.mobilecodex.app.Engine.AssistantControlResult;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Displays a single voice turn over the previous app without taking focus. */
final class AssistantResultPanel implements Engine.Ui {
    private static final long CONTROL_PROMPT_TIMEOUT_MS = 25000;
    private final Context context;
    private final Engine engine;
    private final AssistantSpeech speech;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { lock(); }
    };
    private PhoneUseService overlay;
    private String requestId = "", text = "";
    private Engine.AssistantConversation conversation;
    private boolean waiting, stopping, listening, hiddenForControl, watchingScreen, readReplyWhenAvailable;
    private LinearLayout card;
    private TextView title, body, read, followUp, stop;
    private ScrollView scroll;
    private ControlPrompt controlPrompt;

    private static final class ControlPrompt {
        AlertDialog dialog;
        AssistantControlResult result;

        void resolve(AssistantControlResult decision) {
            if (result == null) result = decision;
        }
    }

    AssistantResultPanel(Context context, Engine engine) {
        this.context = context.getApplicationContext();
        this.engine = engine;
        speech = new AssistantSpeech(this.context, this::canPresent);
    }

    void attachOverlay(PhoneUseService service) {
        if (overlay == service) return;
        if (overlay != null) detachOverlay(overlay);
        overlay = service;
        render();
    }

    void detachOverlay(PhoneUseService service) {
        if (overlay != service) return;
        engine.cancelAssistantApproval(requestId);
        cancelControl(AssistantControlResult.DISCONNECTED);
        remove();
        overlay = null;
    }

    boolean begin(String id) {
        cancelControl();
        speech.stop();
        requestId = id;
        text = "";
        conversation = null;
        waiting = true;
        stopping = false;
        listening = false;
        hiddenForControl = false;
        readReplyWhenAvailable = false;
        render();
        if (card == null) return false;
        if (!watchingScreen) {
            ContextCompat.registerReceiver(context, screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED);
            watchingScreen = true;
        }
        engine.observe(this);
        return true;
    }

    void accepted(String id, Engine.AssistantConversation conversation) {
        if (waiting && requestId.equals(id)) {
            this.conversation = conversation;
            render();
        }
    }

    void stopForegroundTask() {
        if (engine.isForegroundAssistant(requestId)) stopTask();
    }

    private void stopTask() {
        if (!waiting || conversation == null || stopping || !canPresent()) return;
        String id = requestId;
        stopping = true;
        render();
        engine.stopAssistant(id, (value, error) -> main.post(() -> {
            if (!waiting || !requestId.equals(id) || (error == null && value.optBoolean("ok"))) return;
            stopping = false;
            hiddenForControl = false;
            render();
            if (card != null) android.widget.Toast.makeText(card.getContext(), R.string.assistant_stop_failed,
                android.widget.Toast.LENGTH_SHORT).show();
        }));
    }

    void listening(boolean active) {
        listening = active;
        if (active) {
            cancelControl();
            speech.stop();
        }
        presentReply();
    }
    void voiceInputChanged() {
        if (VoiceInput.active()) {
            cancelControl();
            speech.stop();
        }
        presentReply();
    }

    void hideWhileActing() {
        if (waiting && !hiddenForControl) {
            hiddenForControl = true;
            remove();
        }
    }

    void lock() {
        engine.cancelAssistantApproval(requestId);
        cancelControl();
        engine.unobserve(this);
        waiting = false;
        readReplyWhenAvailable = false;
        requestId = "";
        text = "";
        conversation = null;
        speech.stop();
        remove();
        if (watchingScreen) {
            context.unregisterReceiver(screenOff);
            watchingScreen = false;
        }
    }

    boolean launchApproval(String id, String approvalId) {
        if (overlay == null || !waiting || !requestId.equals(id) || !canPresent()) return false;
        hideWhileActing();
        AssistantActionActivity.open(overlay, approvalId);
        return true;
    }

    void close() {
        lock();
        overlay = null;
        speech.close();
    }

    Rect bounds() {
        Rect box = new Rect();
        if (card != null && card.isAttachedToWindow()) {
            int[] position = new int[2];
            card.getLocationOnScreen(position);
            box.set(position[0], position[1], position[0] + card.getWidth(), position[1] + card.getHeight());
        }
        return box;
    }

    void finish(String id, String reply, String error) {
        if (!waiting || !requestId.equals(id)) return;
        cancelControl();
        waiting = false;
        hiddenForControl = false;
        engine.unobserve(this);
        text = error.isBlank() ? reply : error;
        if (text.isBlank()) text = context.getString(R.string.assistant_empty_result);
        readReplyWhenAvailable = true;
        presentReply();
    }

    private void presentReply() {
        if (waiting && hiddenForControl) restoreProgress();
        else render();
        if (!readReplyWhenAvailable || !canPresent()) return;
        readReplyWhenAvailable = false;
        speech.speak(text);
    }

    void requestControl(String id, BooleanSupplier claimApproval, Consumer<AssistantControlResult> finished) {
        PhoneUseService service = overlay;
        if (service == null || !waiting || !requestId.equals(id) || !canPresent() || controlPrompt != null) {
            finished.accept(AssistantControlResult.NOT_GRANTED);
            return;
        }
        ControlPrompt prompt = new ControlPrompt();
        Runnable decline = () -> prompt.resolve(AssistantControlResult.NOT_GRANTED);
        AlertDialog dialog = PhoneUseService.controlConsent(service, () -> {
            if (controlPrompt != prompt || prompt.result != null || !prompt.dialog.isShowing() || overlay != service
                    || !waiting || !requestId.equals(id) || !canPresent()) return;
            try {
                if (service.enableFromUi(claimApproval)) prompt.resolve(AssistantControlResult.GRANTED);
            } catch (Exception failure) {
                android.widget.Toast.makeText(service, failure.getMessage(), android.widget.Toast.LENGTH_LONG).show();
            }
            decline.run();
        }, decline).create();
        prompt.dialog = dialog;
        Runnable timeout = () -> { decline.run(); dialog.dismiss(); };
        dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        dialog.setOnDismissListener(ignored -> {
            main.removeCallbacks(timeout);
            if (controlPrompt == prompt) {
                controlPrompt = null;
                service.scheduleAssistantProgress();
            }
            decline.run();
            finished.accept(prompt.result);
        });
        controlPrompt = prompt;
        try {
            dialog.show();
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener(view -> {
                decline.run();
                dialog.dismiss();
            });
            main.postDelayed(timeout, CONTROL_PROMPT_TIMEOUT_MS);
        } catch (WindowManager.BadTokenException unavailable) {
            dialog.setOnDismissListener(null);
            controlPrompt = null;
            finished.accept(AssistantControlResult.NOT_GRANTED);
        }
    }

    void cancelControl(String id) {
        if (requestId.equals(id)) cancelControl();
    }

    void cancelControl() {
        cancelControl(AssistantControlResult.NOT_GRANTED);
    }

    private void cancelControl(AssistantControlResult decision) {
        ControlPrompt prompt = controlPrompt;
        if (prompt == null) return;
        controlPrompt = null;
        if (prompt.dialog.isShowing()) prompt.resolve(decision);
        prompt.dialog.dismiss();
    }

    private void showProgress(String id, String update) {
        if (!waiting || stopping || !requestId.equals(id) || update.isBlank()) return;
        text = update;
        if (hiddenForControl) restoreProgress();
        else render();
    }

    void restoreProgress() {
        if (!waiting || !hiddenForControl || overlay == null || !canPresent() || controlPrompt != null
                || engine.assistantApprovalVisible() || !overlay.canShowAssistantProgress()) return;
        hiddenForControl = false;
        render();
    }

    @Override public void event(String name, JSONObject data) {
        if (!name.equals("assistant.progress") && !name.equals("assistant.reply")) return;
        String id = data.optString("requestId"), reply = data.optString("text"), error = data.optString("error");
        if (name.equals("assistant.progress")) main.post(() -> showProgress(id, reply));
        else main.post(() -> finish(id, reply, error));
    }

    @Override public void approval(Engine.Approval approval) { }

    private boolean canPresent() {
        if (requestId.isEmpty() || listening || VoiceInput.active()) return false;
        try { PhoneUseService.requireUnlocked(context); }
        catch (IOException locked) { return false; }
        KeyguardManager lock = context.getSystemService(KeyguardManager.class);
        return lock == null || !lock.isKeyguardLocked();
    }

    private void render() {
        if (overlay == null || hiddenForControl || !canPresent()) {
            remove();
            return;
        }
        if (card == null) {
            try { attach(); }
            catch (WindowManager.BadTokenException unavailable) { remove(); return; }
        }
        if (waiting) title.setText(stopping ? R.string.assistant_stopping : R.string.assistant_processing);
        else title.setText("Codex");
        body.setText(text);
        body.setMaxLines(waiting ? 3 : Integer.MAX_VALUE);
        body.setEllipsize(waiting ? TextUtils.TruncateAt.END : null);
        scroll.setVisibility(text.isBlank() ? View.GONE : View.VISIBLE);
        read.setVisibility(waiting ? View.GONE : View.VISIBLE);
        followUp.setVisibility(waiting || conversation == null ? View.GONE : View.VISIBLE);
        stop.setVisibility(waiting && conversation != null && !stopping ? View.VISIBLE : View.GONE);
    }

    private void followUp() {
        if (overlay == null || card == null || !card.isAttachedToWindow() || waiting || conversation == null || !canPresent()) return;
        try {
            speech.stop();
            overlay.startActivity(AssistantEntryActivity.followUpIntent(overlay, conversation));
        } catch (SecurityException unavailable) {
            android.widget.Toast.makeText(overlay, R.string.assistant_try_again, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void remove() {
        if (card == null) return;
        try {
            if (card.getParent() != null) overlay.getSystemService(WindowManager.class).removeView(card);
        } catch (IllegalArgumentException detached) { /* Android may remove the overlay when revoking its token. */ }
        finally {
            card = null;
            title = body = read = followUp = stop = null;
            scroll = null;
        }
    }

    private int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    private TextView button(int label, View.OnClickListener action) {
        TextView button = new TextView(overlay);
        button.setText(label);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(0xff93ebd4);
        button.setTextSize(15);
        button.setMinWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setFocusable(true);
        button.setOnClickListener(action);
        return button;
    }

    private void attach() {
        PhoneUseService service = overlay;
        card = new LinearLayout(service);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(4), dp(8), dp(8));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xff17242d);
        background.setCornerRadius(dp(26));
        background.setStroke(dp(1), 0xff49636a);
        card.setBackground(background);
        card.setElevation(dp(10));

        LinearLayout header = new LinearLayout(service);
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = new TextView(service);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextSize(16);
        title.setTextColor(0xff93ebd4);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        read = button(R.string.assistant_read_result, view -> {
            if (canPresent()) speech.speak(text);
        });
        header.addView(read);
        followUp = button(R.string.assistant_follow_up, view -> followUp());
        header.addView(followUp);
        stop = button(R.string.assistant_stop_task, view -> {
            if (view == stop && view.isAttachedToWindow() && view.isShown()) stopTask();
        });
        header.addView(stop);
        TextView dismiss = button(R.string.assistant_close_result, view -> lock());
        dismiss.setContentDescription(dismiss.getText());
        dismiss.setText("×");
        dismiss.setTextSize(24);
        header.addView(dismiss);
        card.addView(header);

        scroll = new ScrollView(service) {
            @Override protected void onMeasure(int width, int height) {
                int maxHeight = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED ? dp(200)
                    : Math.min(dp(200), MeasureSpec.getSize(height));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
            }
        };
        body = new TextView(service);
        body.setTextColor(0xfff1f6f7);
        body.setTextSize(17);
        body.setPadding(0, 0, dp(8), dp(8));
        scroll.addView(body);
        card.addView(scroll);

        int width = Math.max(dp(160), Math.min(dp(480), service.getResources().getDisplayMetrics().widthPixels - dp(28)));
        WindowManager.LayoutParams layout = new WindowManager.LayoutParams(width, -2,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        layout.y = dp(12);
        service.getSystemService(WindowManager.class).addView(card, layout);
    }
}
