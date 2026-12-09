package dev.mobilecodex.app;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.json.JSONException;

import static dev.mobilecodex.app.core.Texts.t;

public final class AssistantActionActivity extends Activity {
    private static final String APPROVAL_ID = "approvalId";
    private Engine engine;
    private Engine.AssistantApproval request;
    private volatile boolean resumed, focused;
    private boolean stopped;
    private Runnable afterStop;
    private LinearLayout card;
    private final List<Supplier<String>> questionAnswers = new ArrayList<>();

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
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(content);
        if (request.approval.form != null) {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            for (AssistantQuestionForm.Question question : request.approval.form.questions()) addQuestion(body, question);
        }
        scroll.addView(body);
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
            try {
                if (!submit()) { cancel(); return; }
            } catch (JSONException incomplete) {
                content.setText(R.string.assistant_question_incomplete);
                scroll.smoothScrollTo(0, 0);
                return;
            }
            confirm.setEnabled(false);
            content.setText(request.microphone ? R.string.phone_external_listening : R.string.assistant_processing);
        });
        buttons.addView(confirm);
        card.addView(buttons);
        setContentView(card);
    }

    private boolean submit() throws JSONException {
        if (request.approval.form == null) return engine.confirmAssistantApproval(request, this);
        List<String> answers = new ArrayList<>();
        for (Supplier<String> answer : questionAnswers) answers.add(answer.get());
        return engine.answerAssistantQuestion(request, this, answers);
    }

    private void addQuestion(LinearLayout body, AssistantQuestionForm.Question question) {
        TextView label = new TextView(this);
        String header = question.header();
        label.setText(AssistantServerApproval.visibleText(header.isBlank() ? question.text() : header + "\n" + question.text()));
        label.setAccessibilityHeading(true);
        label.setPadding(0, dp(8), 0, 0);
        body.addView(label);

        EditText text = question.allowsText() ? answerField(label) : null;
        if (question.options().isEmpty()) {
            body.addView(text);
            questionAnswers.add(() -> text.getText().toString());
            return;
        }

        RadioGroup choices = new RadioGroup(this);
        List<RadioButton> buttons = new ArrayList<>();
        for (AssistantQuestionForm.Option option : question.options()) {
            String description = option.description();
            buttons.add(addChoice(choices, AssistantServerApproval.visibleText(description.isBlank() ? option.label() : option.label() + "\n" + description)));
        }
        body.addView(choices);
        if (text != null) {
            RadioButton other = addChoice(choices, getString(R.string.assistant_question_other));
            text.setVisibility(View.GONE);
            choices.setOnCheckedChangeListener((group, id) -> text.setVisibility(id == other.getId() ? View.VISIBLE : View.GONE));
            body.addView(text);
        }
        questionAnswers.add(() -> {
            int selected = choices.getCheckedRadioButtonId();
            for (int i = 0; i < buttons.size(); i++) if (buttons.get(i).getId() == selected) return question.options().get(i).label();
            return selected == View.NO_ID || text == null ? null : text.getText().toString();
        });
    }

    private EditText answerField(TextView label) {
        EditText text = new EditText(this);
        text.setId(View.generateViewId());
        label.setLabelFor(text.getId());
        text.setHint(R.string.assistant_question_answer);
        text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setFilters(new InputFilter[]{new InputFilter.LengthFilter(AssistantQuestionForm.ANSWER_LIMIT)});
        text.setSaveEnabled(false);
        text.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return text;
    }

    private RadioButton addChoice(RadioGroup group, String text) {
        RadioButton button = new RadioButton(this);
        button.setId(View.generateViewId());
        button.setText(text);
        button.setSaveEnabled(false);
        group.addView(button);
        return button;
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
    private void finishApproval() {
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
