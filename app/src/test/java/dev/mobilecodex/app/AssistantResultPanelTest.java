package dev.mobilecodex.app;

import android.app.Application;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowTextToSpeech;
import org.robolectric.util.ReflectionHelpers;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import dev.mobilecodex.app.Engine.AssistantControlResult;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantResultPanelTest {
    private Engine engine;
    private AssistantResultPanel panel;
    private PhoneUseService service;

    @Before public void setup() {
        Application app = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app).grantPermissions(app.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        service = Robolectric.buildService(PhoneUseService.class).create().get();
        engine = new Engine(app);
        panel = new AssistantResultPanel(app, engine);
        panel.attachOverlay(service);
    }

    @After public void cleanup() {
        panel.close();
        PhoneUseService.closeFloatingForUpdate();
        service.onDestroy();
        if (RuntimeEnvironment.getApplication() instanceof MobileCodexApp app) app.engine().io.shutdownNow();
        engine.io.shutdownNow();
    }

    @Test public void onlyCurrentResultIsShownAndDismissalIsNotReversedByLateEvents() {
        panel.begin("previous");
        panel.begin("current");
        reply("previous", "An old reply");
        assertEquals("", visibleText());
        panel.hideWhileActing();
        assertNull(ReflectionHelpers.getField(panel, "card"));
        reply("current", "AZUL 472\nSegunda línea");
        assertEquals("AZUL 472\nSegunda línea", visibleText());
        reply("current", "Duplicate result");
        assertEquals("AZUL 472\nSegunda línea", visibleText());
        panel.lock();
        reply("current", "Late result");
        assertNull(ReflectionHelpers.getField(panel, "card"));
    }

    @Test public void progressOnlyReturnsWhenAutomationIsClearAndDoesNotReplaceTheFinalReply() throws Exception {
        panel.begin("current");
        progress("previous", "Old update");
        assertEquals("", visibleText());
        panel.hideWhileActing();
        var pending = ReflectionHelpers.<Set<CompletableFuture<JSONObject>>>getField(service, "pending");
        var operation = new CompletableFuture<JSONObject>();
        pending.add(operation);
        progress("current", "Reading the screen");
        assertNull(ReflectionHelpers.getField(panel, "card"));
        pending.remove(operation);
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        try (PhoneScreen capture = new PhoneScreen(root, 1, 400, 800)) {
            ReflectionHelpers.setField(service, "screen", capture);
            progress("current", "The screen is ready");
            assertNull(ReflectionHelpers.getField(panel, "card"));
        } finally {
            ReflectionHelpers.setField(service, "screen", (PhoneScreen) null);
            root.recycle();
        }
        progress("current", "Found the button");
        assertEquals("Found the button", visibleText());
        View scroll = ReflectionHelpers.getField(panel, "scroll");
        assertEquals(View.VISIBLE, scroll.getVisibility());
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());

        reply("current", "Pressed the button.");
        progress("current", "Late update");
        assertEquals("Pressed the button.", visibleText());
        var speech = initializeSpeech(ShadowTextToSpeech.getLastTextToSpeechInstance());
        assertEquals(List.of("Pressed the button."), speech.getSpokenTextList());
    }

    @Test public void returnsAfterTheLastObservationExpiresWithoutNewCommentary() throws Exception {
        service.onServiceConnected();
        panel.begin("current");
        progress("current", "Working in the terminal");
        panel.hideWhileActing();
        var looper = Shadows.shadowOf(Looper.getMainLooper());
        ReflectionHelpers.setStaticField(PhoneUseService.class, "assistantResult", panel);
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        try (PhoneScreen capture = new PhoneScreen(root, 1, 400, 800)) {
            ReflectionHelpers.setField(service, "screen", capture);
            ReflectionHelpers.callInstanceMethod(service, "scheduleAssistantProgress");
            looper.idleFor(capture.validThrough() - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS);
            assertNull(ReflectionHelpers.getField(panel, "card"));
            looper.idleFor(1, TimeUnit.MILLISECONDS);
            assertEquals("Working in the terminal", visibleText());
            assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
        } finally {
            ReflectionHelpers.setField(service, "screen", (PhoneScreen) null);
            ReflectionHelpers.setStaticField(PhoneUseService.class, "assistantResult", null);
            root.recycle();
        }
    }

    @Test public void newListeningHidesPreviousCardAndCanReturnToTheSameContext() {
        panel.begin("current");
        reply("current", "Keep this response");
        panel.listening(true);
        assertNull(ReflectionHelpers.getField(panel, "card"));
        panel.listening(false);
        assertEquals("Keep this response", visibleText());
    }

    @Test public void finishingAnotherDictationRestoresAnIdleTurn() {
        panel.begin("current");
        progress("current", "Previous progress");
        panel.hideWhileActing();
        panel.listening(true);
        panel.restoreProgress();
        assertNull(ReflectionHelpers.getField(panel, "card"));
        panel.listening(false);
        assertEquals("Previous progress", visibleText());
    }

    @Test public void readsADeferredReplyOnceAfterBothListeningGatesClear() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        panel.begin("current");
        panel.listening(true);
        JSONObject dictation = VoiceInput.begin(app, "assistant", obj("scope", "assistant"));
        try {
            reply("current", "Abrí Ajustes.");
            assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
            panel.listening(false);
            assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
        } finally { VoiceInput.release(app, dictation.getString("receiptId")); }

        panel.voiceInputChanged();
        assertEquals("Abrí Ajustes.", visibleText());
        TextToSpeech instance = ShadowTextToSpeech.getLastTextToSpeechInstance();
        assertNotNull(instance);
        ShadowTextToSpeech speech = initializeSpeech(instance);
        panel.listening(false);
        panel.voiceInputChanged();
        assertEquals(List.of("Abrí Ajustes."), speech.getSpokenTextList());
    }

    @Test public void aSupersedingOrDismissedReplyIsNeverReadAfterListening() {
        panel.begin("old");
        panel.listening(true);
        reply("old", "Superseded reply");
        panel.begin("new");
        panel.listening(false);
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());

        panel.listening(true);
        reply("new", "Dismissed reply");
        panel.lock();
        panel.listening(false);
        panel.voiceInputChanged();
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
    }

    @Test public void onlyAnAcceptedReplyCanReopenItsConversationAndLockDisarmsTheButton() {
        var conversation = new Engine.AssistantConversation("voice-thread", "voice-account");
        panel.begin("expired");
        panel.begin("current");
        panel.accepted("expired", conversation);
        reply("current", "A reply without an accepted request");
        assertEquals(View.GONE, ReflectionHelpers.<TextView>getField(panel, "followUp").getVisibility());

        panel.begin("accepted");
        panel.accepted("accepted", conversation);
        var button = ReflectionHelpers.<TextView>getField(panel, "followUp");
        assertEquals(View.GONE, button.getVisibility());
        reply("accepted", "A reply to continue");
        assertEquals(View.VISIBLE, button.getVisibility());
        button.performClick();
        var app = Shadows.shadowOf(RuntimeEnvironment.getApplication());
        Intent launch = app.getNextStartedActivity();
        assertNotNull(launch);
        Intent expected = AssistantEntryActivity.followUpIntent(service, conversation);
        assertTrue(expected.filterEquals(launch));
        for (String key : expected.getExtras().keySet())
            assertEquals(expected.getStringExtra(key), launch.getStringExtra(key));

        panel.lock();
        button.performClick();
        assertNull(app.getNextStartedActivity());
    }

    @Test public void authorizesControlOnlyFromTheVisibleCurrentRequest() throws Exception {
        service.onServiceConnected();
        panel.begin("current");
        List<AssistantControlResult> results = new ArrayList<>();
        panel.requestControl("other", () -> { throw new AssertionError("Wrong request"); }, results::add);
        assertEquals(List.of(AssistantControlResult.NOT_GRANTED), results);

        panel.requestControl("current", () -> true, results::add);
        var dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, dialog.getWindow().getAttributes().type);
        assertTrue(dialog.isShowing());
        assertFalse(PhoneUseService.status(service).getBoolean("enabled"));
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(PhoneUseService.status(service).getBoolean("enabled"));
        assertEquals(List.of(AssistantControlResult.NOT_GRANTED, AssistantControlResult.GRANTED), results);
    }

    @Test public void anExpiredConsentDoesNotEnableControlEvenIfItsButtonIsInvoked() throws Exception {
        service.onServiceConnected();
        panel.begin("current");
        List<AssistantControlResult> results = new ArrayList<>();
        panel.requestControl("current", () -> { throw new AssertionError("Expired prompt"); }, results::add);
        var dialog = ShadowAlertDialog.getLatestAlertDialog();
        var obsolete = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.SECONDS);
        assertFalse(dialog.isShowing());
        obsolete.performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(AssistantControlResult.NOT_GRANTED), results);
        assertFalse(PhoneUseService.status(service).getBoolean("enabled"));
    }

    @Test public void unbindingPreservesTheOutcomeOfTheDialogThatJustClosed() {
        service.onServiceConnected();
        panel.begin("current");
        List<AssistantControlResult> results = new ArrayList<>();
        panel.requestControl("current", () -> { throw new AssertionError("Lost binding"); }, results::add);
        var obsolete = ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE);
        panel.detachOverlay(service);
        obsolete.performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(AssistantControlResult.DISCONNECTED), results);

        panel.attachOverlay(service);
        panel.requestControl("current", () -> { throw new AssertionError("Cancelled"); }, results::add);
        ShadowAlertDialog.getLatestAlertDialog().cancel();
        panel.detachOverlay(service);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(AssistantControlResult.DISCONNECTED, AssistantControlResult.NOT_GRANTED), results);
        assertFalse(PhoneUseService.status(service).optBoolean("enabled"));
    }

    @Test @Config(application = MobileCodexApp.class)
    public void disconnectedServiceSpeaksOnlyTheMatchingReplyOnce() throws Exception {
        MobileCodexApp app = beginAndDisconnect();
        emitReply(app, "other-request", "Should stay quiet");
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());

        emitReply(app, "active-request", "Abrí Ajustes.");
        TextToSpeech instance = ShadowTextToSpeech.getLastTextToSpeechInstance();
        assertNotNull(instance);
        ShadowTextToSpeech speech = initializeSpeech(instance);
        assertEquals(List.of("Abrí Ajustes."), speech.getSpokenTextList());

        var reconnect = Robolectric.buildService(PhoneUseService.class).create();
        try {
            reconnect.get().onServiceConnected();
            assertTrue(PhoneUseService.status(app).getBoolean("connected"));
            emitReply(app, "active-request", "Duplicate must stay quiet");
            assertSame(instance, ShadowTextToSpeech.getLastTextToSpeechInstance());
            assertEquals(List.of("Abrí Ajustes."), speech.getSpokenTextList());
        } finally {
            reconnect.destroy();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void lockingAfterDisconnectCancelsReplyEvenAfterUnlock() throws Exception {
        MobileCodexApp app = beginAndDisconnect();
        lockAndUnlock(app);
        emitReply(app, "active-request", "Should stay quiet after unlocking");
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
    }

    @Test @Config(application = MobileCodexApp.class)
    public void lockingAbortsDetachedReplyWhileSpeechInitializes() throws Exception {
        MobileCodexApp app = beginAndDisconnect();
        emitReply(app, "active-request", "Should stay quiet when speech initializes later");
        TextToSpeech instance = ShadowTextToSpeech.getLastTextToSpeechInstance();
        assertNotNull(instance);
        lockAndUnlock(app);
        assertTrue(initializeSpeech(instance).getSpokenTextList().isEmpty());
    }

    @Test @Config(application = MobileCodexApp.class)
    public void aNewRequestSupersedesTheDetachedReplyWithoutAnOverlay() throws Exception {
        MobileCodexApp app = beginAndDisconnect();
        PhoneUseService.assistantListening(true);
        assertFalse(PhoneUseService.beginAssistantResult("new-request"));
        PhoneUseService.assistantListening(false);
        emitReply(app, "active-request", "Old request must stay quiet");
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
    }

    private MobileCodexApp beginAndDisconnect() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        service.onServiceConnected();
        assertTrue(PhoneUseService.beginAssistantResult("active-request"));
        service.onUnbind(new Intent());
        assertFalse(PhoneUseService.status(app).getBoolean("connected"));
        return app;
    }

    private static void lockAndUnlock(Application app) {
        var power = Shadows.shadowOf(app.getSystemService(PowerManager.class));
        power.setIsInteractive(false);
        app.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        power.setIsInteractive(true);
    }

    private static void emitReply(MobileCodexApp app, String id, String text) throws Exception {
        app.engine().io.submit(() -> ReflectionHelpers.callInstanceMethod(app.engine(), "event",
            from(String.class, "assistant.reply"), from(JSONObject.class, obj("requestId", id, "text", text))))
            .get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static ShadowTextToSpeech initializeSpeech(TextToSpeech instance) {
        ShadowTextToSpeech speech = Shadows.shadowOf(instance);
        speech.getOnInitListener().onInit(TextToSpeech.SUCCESS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return speech;
    }

    private void reply(String requestId, String text) {
        panel.event("assistant.reply", obj("requestId", requestId, "text", text));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void progress(String requestId, String text) {
        panel.event("assistant.progress", obj("requestId", requestId, "text", text));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private String visibleText() {
        assertNotNull(ReflectionHelpers.getField(panel, "card"));
        TextView body = ReflectionHelpers.getField(panel, "body");
        return body.getText().toString();
    }
}
