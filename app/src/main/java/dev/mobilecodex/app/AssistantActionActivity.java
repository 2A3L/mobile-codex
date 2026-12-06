package dev.mobilecodex.app;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;

import static dev.mobilecodex.app.core.Texts.t;

public final class AssistantActionActivity extends Activity {
    private static final String APPROVAL_ID = "approvalId";
    private Engine engine;
    private Engine.AssistantApproval request;
    private volatile boolean resumed, focused;
    private boolean stopped;
    private Runnable afterStop;
    private LinearLayout card;

    static void open(Context context, String approvalId) {
        Intent intent = new Intent(context, AssistantActionActivity.class).putExtra(APPROVAL_ID, approvalId);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        engine = ((MobileCodexApp) getApplication()).engine();
        request = engine.attachAssistantApproval(getIntent().getStringExtra(APPROVAL_ID), this);
        if (request == null) { finish(); return; }
        if (!unlocked()) { cancel(); return; }

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(16), dp(20), dp(8));
        TextView title = new TextView(this);
        title.setText(request.approval.title);
        title.setTextSize(20);
        title.setAccessibilityHeading(true);
        card.addView(title);
        TextView content = new TextView(this);
        content.setText(request.approval.message);
        content.setTextIsSelectable(true);
        content.setPadding(0, dp(12), 0, dp(12));
        ScrollView scroll = new ScrollView(this) {
            @Override protected void onMeasure(int width, int height) {
                int max = dp(260);
                if (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED) max = Math.min(max, MeasureSpec.getSize(height));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(content);
        card.addView(scroll);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.END);
        Button decline = new Button(this);
        decline.setText(request.approval.declineLabel == null ? t("취소") : request.approval.declineLabel);
        decline.setOnClickListener(view -> cancel());
        buttons.addView(decline);
        Button confirm = new Button(this);
        confirm.setText(request.approval.confirmLabel == null ? t("적용") : request.approval.confirmLabel);
        confirm.setFilterTouchesWhenObscured(true);
        confirm.setOnTouchListener((view, motion) -> (motion.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
        confirm.setOnClickListener(view -> {
            if (!engine.confirmAssistantApproval(request, this)) { cancel(); return; }
            confirm.setEnabled(false);
            content.setText(request.microphone ? R.string.phone_external_listening : R.string.assistant_processing);
        });
        buttons.addView(confirm);
        card.addView(buttons);
        setContentView(card);
    }

    @Override protected void onResume() { super.onResume(); resumed = true; }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        boolean lost = focused && !hasFocus;
        focused = hasFocus;
        if (lost && !isFinishing()) cancel();
    }
    @Override protected void onPause() {
        resumed = false;
        if (!isFinishing()) cancel();
        super.onPause();
    }
    @Override protected void onStop() {
        super.onStop();
        stopped = true;
        notifyClosed();
    }
    @Override protected void onDestroy() {
        if (request != null) engine.cancelAssistantApproval(request, this);
        notifyClosed();
        super.onDestroy();
    }

    boolean available(boolean microphone) {
        if (!resumed || !focused || AssistantIntegrationsSettings.editing() ||
                (microphone && (!ExternalPhoneActions.microphoneGranted(this) || VoiceInput.active()))) return false;
        return unlocked();
    }
    private boolean unlocked() {
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) return false;
        try { PhoneUseService.requireUnlocked(this); return true; }
        catch (IOException locked) { return false; }
    }

    private void cancel() {
        if (request != null) engine.cancelAssistantApproval(request, this);
        finishApproval();
    }
    void finishApproval() {
        resumed = false;
        if (card != null) card.setVisibility(View.INVISIBLE);
        finish();
    }
    void finishApprovalAfterStop(Runnable continuation) {
        if (stopped || isDestroyed()) { finishApproval(); continuation.run(); return; }
        afterStop = continuation;
        finishApproval();
    }
    private void notifyClosed() {
        Runnable continuation = afterStop;
        afterStop = null;
        if (continuation != null) continuation.run();
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
