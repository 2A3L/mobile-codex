package dev.mobilecodex.app;

import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Displays a single voice turn over the previous app without taking focus. */
final class AssistantResultPanel implements Engine.Ui {
    private static final long CONTROL_PROMPT_TIMEOUT_MS = 25000;
    private final PhoneUseService service;
    private final Engine engine;
    private final WindowManager windows;
    private final AssistantSpeech speech;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String requestId = "", text = "";
    private boolean waiting, listening, dismissed, hiddenForControl;
    private LinearLayout card;
    private TextView title, body, read;
    private ScrollView scroll;
    private AlertDialog controlDialog;
    private BooleanSupplier controlClaim;

    AssistantResultPanel(PhoneUseService service, Engine engine) {
        this.service = service;
        this.engine = engine;
        windows = service.getSystemService(WindowManager.class);
        speech = new AssistantSpeech(service);
    }

    boolean begin(String id) {
        cancelControl();
        speech.stop();
        requestId = id;
        text = "";
        waiting = true;
        listening = false;
        dismissed = false;
        hiddenForControl = false;
        render();
        if (card == null) return false;
        engine.observe(this);
        return true;
    }

    void listening(boolean active) {
        listening = active;
        if (active) {
            cancelControl();
            speech.stop();
        }
        render();
    }
    void voiceInputChanged() {
        if (VoiceInput.active()) {
            cancelControl();
            speech.stop();
        }
        render();
    }

    void hideWhileActing() {
        if (waiting && !hiddenForControl) {
            hiddenForControl = true;
            remove();
        }
    }

    void lock() {
        dismissed = true;
        engine.cancelAssistantApproval(requestId);
        cancelControl();
        speech.stop();
        remove();
    }

    boolean launchApproval(String id, String approvalId) {
        if (!waiting || !requestId.equals(id) || !canPresent()) return false;
        hideWhileActing();
        AssistantActionActivity.open(service, approvalId);
        return true;
    }

    void close() {
        lock();
        engine.unobserve(this);
        waiting = false;
        requestId = "";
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
        if (text.isBlank()) text = service.getString(R.string.assistant_empty_result);
        render();
        if (canPresent()) speech.speak(text);
    }

    void requestControl(String id, BooleanSupplier claimApproval, Consumer<Boolean> finished) {
        if (!waiting || !requestId.equals(id) || !canPresent() || controlDialog != null) {
            finished.accept(false);
            return;
        }
        boolean[] granted = {false};
        AlertDialog dialog = PhoneUseService.controlConsent(service, () -> {
            if (controlClaim != claimApproval || !waiting || !requestId.equals(id) || !canPresent()) return;
            try {
                granted[0] = service.enableFromUi(claimApproval);
            } catch (Exception failure) {
                android.widget.Toast.makeText(service, failure.getMessage(), android.widget.Toast.LENGTH_LONG).show();
            }
        }, () -> {}).create();
        Runnable timeout = dialog::dismiss;
        dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        dialog.setOnDismissListener(ignored -> {
            main.removeCallbacks(timeout);
            if (controlDialog == dialog) {
                controlDialog = null;
                controlClaim = null;
            }
            finished.accept(granted[0]);
        });
        controlDialog = dialog;
        controlClaim = claimApproval;
        try {
            dialog.show();
            main.postDelayed(timeout, CONTROL_PROMPT_TIMEOUT_MS);
        } catch (WindowManager.BadTokenException unavailable) {
            dialog.setOnDismissListener(null);
            controlDialog = null;
            controlClaim = null;
            finished.accept(false);
        }
    }

    void cancelControl(String id) {
        if (requestId.equals(id)) cancelControl();
    }

    void cancelControl() {
        controlClaim = null;
        if (controlDialog != null) {
            AlertDialog dialog = controlDialog;
            controlDialog = null;
            dialog.dismiss();
        }
    }

    @Override public void event(String name, JSONObject data) {
        if (!name.equals("assistant.reply")) return;
        String id = data.optString("requestId"), reply = data.optString("text"), error = data.optString("error");
        main.post(() -> finish(id, reply, error));
    }

    @Override public void approval(Engine.Approval approval) { }

    private boolean canPresent() {
        if (listening || VoiceInput.active() || dismissed) return false;
        try { PhoneUseService.requireUnlocked(service); }
        catch (IOException locked) { return false; }
        KeyguardManager lock = service.getSystemService(KeyguardManager.class);
        return lock == null || !lock.isKeyguardLocked();
    }

    private void render() {
        if (!canPresent() || hiddenForControl || requestId.isEmpty()) {
            remove();
            return;
        }
        if (card == null) {
            try { attach(); }
            catch (WindowManager.BadTokenException unavailable) { remove(); return; }
        }
        if (waiting) title.setText(R.string.assistant_processing);
        else title.setText("Codex");
        body.setText(text);
        scroll.setVisibility(waiting ? View.GONE : View.VISIBLE);
        read.setVisibility(waiting ? View.GONE : View.VISIBLE);
    }

    private void remove() {
        if (card == null) return;
        if (card.getParent() != null) windows.removeView(card);
        card = null;
    }

    private int dp(int value) { return Math.round(value * service.getResources().getDisplayMetrics().density); }

    private TextView button(int label, Runnable action) {
        TextView button = new TextView(service);
        button.setText(label);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(0xff93ebd4);
        button.setTextSize(15);
        button.setMinWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void attach() {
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
        read = button(R.string.assistant_read_result, () -> {
            if (canPresent()) speech.speak(text);
        });
        header.addView(read);
        TextView dismiss = button(R.string.assistant_close_result, this::lock);
        dismiss.setContentDescription(dismiss.getText());
        dismiss.setText("×");
        dismiss.setTextSize(24);
        header.addView(dismiss);
        card.addView(header);

        scroll = new ScrollView(service) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(dp(200), MeasureSpec.AT_MOST));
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
        windows.addView(card, layout);
    }
}
