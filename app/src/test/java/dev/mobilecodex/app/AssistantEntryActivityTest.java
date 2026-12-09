package dev.mobilecodex.app;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.Application;
import android.os.PowerManager;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowSpeechRecognizer;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import dev.mobilecodex.app.core.RpcClient;
import dev.mobilecodex.app.core.Texts;
import dev.mobilecodex.app.core.Utf8Files;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantEntryActivityTest {
    @After public void resetTranslations() {
        Texts.configure(true, Map.of());
    }

    @Test public void systemAssistAndLauncherResolveToSeparateTasks() {
        Application app = RuntimeEnvironment.getApplication();
        PackageManager packages = app.getPackageManager();
        Intent assist = new Intent(Intent.ACTION_ASSIST).setPackage(app.getPackageName());
        ActivityInfo shortcut = packages.resolveActivity(assist, PackageManager.MATCH_DEFAULT_ONLY).activityInfo;
        assertEquals(AssistantEntryActivity.class.getName(), shortcut.name);
        assertEquals("android.permission.STATUS_BAR_SERVICE", shortcut.permission);
        assertNull(shortcut.taskAffinity);

        Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(app.getPackageName());
        assertEquals(MainActivity.class.getName(), packages.resolveActivity(launch, 0).activityInfo.name);
    }

    @Test public void ignoresUnexpectedAction() {
        AssistantEntryActivity shortcut = Robolectric.buildActivity(AssistantEntryActivity.class,
            new Intent(Intent.ACTION_VIEW)).create().get();
        assertTrue(shortcut.isFinishing());
    }

    @Test @Config(application = MobileCodexApp.class)
    public void shortcutStartsListeningAndSendsOnlyAfterLeavingTheForeground() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        List<String> turns = new ArrayList<>();
        configureVoiceFixture(app, turns);
        Shadows.shadowOf(app).grantPermissions(app.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        var service = Robolectric.buildService(PhoneUseService.class).create();
        service.get().onServiceConnected();

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            var speech = beginListening(activity, engine);
            speech.triggerOnPartialResults(recognized("Open settings"));
            assertTrue(turns.isEmpty());
            speech.triggerOnResults(recognized("Open settings"));
            assertTrue(activity.get().isFinishing());
            assertTrue(turns.isEmpty());

            activity.pause().stop();
            drain(engine);
            assertEquals(List.of("Open settings"), turns);
        } finally {
            PhoneUseService.closeFloatingForUpdate();
            activity.destroy();
            service.destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void coldAccountRestoreWaitsForFocusAndBindsTheVoiceResultToTheRestoredProfile() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        configureRecognizer(app);
        Utf8Files.write(new File(engine.processHomeForTest(), "auth.json").toPath(),
            obj("tokens", obj("access_token", "assistant-fixture-token")).toString());
        AccountProfiles accounts = ReflectionHelpers.getField(engine, "accountProfiles");
        assertEquals("", accounts.activeKey());
        CountDownLatch readingAccount = new CountDownLatch(1);
        CountDownLatch releaseAccount = new CountDownLatch(1);
        List<String> turns = new ArrayList<>();
        engine.setTestAccountValidation(true);
        engine.setTestTransport((method, params) -> switch (method) {
            case "account/read" -> {
                readingAccount.countDown();
                assertTrue(releaseAccount.await(5, TimeUnit.SECONDS));
                yield obj("account", obj("type", "chatgpt", "email", "fixture@example.test"));
            }
            case "account/rateLimits/read" -> obj("rateLimits", obj());
            case "thread/start" -> obj("thread", obj("id", "assistant-thread"));
            case "turn/start" -> recordAssistantTurn(params, turns);
            default -> throw new AssertionError(method);
        });

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            activity.windowFocusChanged(true);
            assertTrue(readingAccount.await(5, TimeUnit.SECONDS));
            var speech = Shadows.shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            speech.triggerOnReadyForSpeech(new Bundle());
            speech.triggerOnResults(recognized("Escribe el texto de prueba"));
            activity.windowFocusChanged(false);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(turns.isEmpty());
            assertFalse(activity.get().isFinishing());

            releaseAccount.countDown();
            drain(engine);
            drain(engine);
            String restored = accounts.activeKey();
            assertFalse(restored.isBlank());
            JSONObject destination = ReflectionHelpers.getField(activity.get(), "destination");
            assertEquals(restored, destination.getString("assistantAccountKey"));
            assertTrue(turns.isEmpty());
            activity.windowFocusChanged(true);
            drain(engine);
            assertEquals(List.of("Escribe el texto de prueba"), turns);
        } finally {
            releaseAccount.countDown();
            activity.pause().stop().destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void finalRecognitionWhileTemporarilyUnfocusedWaitsForFocusAndSendsOnce() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        List<String> turns = new ArrayList<>();
        configureVoiceFixture(app, turns);

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            var speech = beginListening(activity, engine);
            speech.triggerOnEndOfSpeech();
            activity.windowFocusChanged(false);
            speech.triggerOnResults(recognized("Abre Ajustes"));
            drain(engine);
            assertFalse(activity.get().isFinishing());
            assertTrue(turns.isEmpty());

            activity.windowFocusChanged(true);
            activity.windowFocusChanged(true);
            drain(engine);
            assertEquals(List.of("Abre Ajustes"), turns);
        } finally {
            activity.pause().stop().destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void disconnectedAccessibilityKeepsTheReplyInTheAssistantCard() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        List<String> turns = new ArrayList<>();
        configureVoiceFixture(app, turns);
        assertFalse(PhoneUseService.status(app).optBoolean("connected"));

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            var speech = beginListening(activity, engine);
            speech.triggerOnResults(recognized("Show mandarina"));
            drain(engine);
            assertFalse(activity.get().isFinishing());
            assertEquals(List.of("Show mandarina"), turns);

            String requestId = ReflectionHelpers.getField(activity.get(), "localReplyRequest");
            assertFalse(requestId.isBlank());
            TextView words = ReflectionHelpers.getField(activity.get(), "words");
            String pendingText = words.getText().toString();
            emitAssistantReply(engine, "another-request", "wrong answer");
            assertEquals(pendingText, words.getText().toString());

            engine.io.submit(() -> ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, "item/completed"),
                from(JSONObject.class, obj("threadId", "assistant-thread", "turnId", "assistant-turn",
                    "item", obj("id", "preparing", "type", "agentMessage", "phase", "commentary", "text", "Preparando la respuesta")))))
                .get(5, TimeUnit.SECONDS);
            drain(engine);
            assertEquals("Preparando la respuesta", words.getText().toString());
            assertEquals(View.VISIBLE, words.getVisibility());
            assertFalse(ReflectionHelpers.<Boolean>getField(activity.get(), "readReplyOnFocus"));

            activity.windowFocusChanged(false);
            completeVoiceTurn(engine, "Mandarina\nSegunda línea");
            assertEquals("Mandarina\nSegunda línea", words.getText().toString());
            assertEquals(View.VISIBLE, words.getVisibility());
            assertFalse(activity.get().isFinishing());
            assertEquals(List.of("Show mandarina"), turns);
            assertTrue(ReflectionHelpers.<Boolean>getField(activity.get(), "readReplyOnFocus"));
            activity.windowFocusChanged(true);
            assertFalse(ReflectionHelpers.<Boolean>getField(activity.get(), "readReplyOnFocus"));

            ArrayList<View> controls = new ArrayList<>();
            activity.get().getWindow().getDecorView().findViewsWithText(controls,
                activity.get().getString(R.string.assistant_read_result), View.FIND_VIEWS_WITH_TEXT);
            assertTrue(controls.stream().anyMatch(View::isShown));

            TextView followUp = ReflectionHelpers.getField(activity.get(), "followUp");
            assertTrue(followUp.isShown());
            assertTrue(followUp.performClick());
            assertFalse(followUp.isShown());
            var next = beginListening(activity, engine);
            next.triggerOnResults(recognized("Ahora en mayúsculas"));
            drain(engine);
            assertEquals(List.of("Show mandarina", "Ahora en mayúsculas"), turns);
            assertFalse(activity.get().isFinishing());
        } finally {
            activity.pause().stop().destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void localStopKeepsItsSpaceUntilTheTurnEnds() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        List<String> turns = new ArrayList<>(), interrupts = new ArrayList<>();
        configureVoiceFixture(app, turns);
        engine.setTestTransport((method, params) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", "assistant-thread"));
            case "turn/start" -> recordAssistantTurn(params, turns);
            case "turn/interrupt" -> { interrupts.add(params.getString("turnId")); yield obj(); }
            default -> throw new AssertionError(method);
        });

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            beginListening(activity, engine).triggerOnResults(recognized("Open Settings"));
            drain(engine);
            TextView stop = ReflectionHelpers.getField(activity.get(), "stop");
            assertTrue(stop.isShown());
            stop.performClick();
            assertTrue(stop.isShown());
            assertFalse(stop.isEnabled());
            stop.performClick();
            drain(engine);
            assertEquals(List.of("assistant-turn"), interrupts);
            assertFalse(activity.get().isFinishing());
            completeVoiceTurn(engine, "Done");
            assertFalse(stop.isShown());
            assertEquals("Done", ReflectionHelpers.<TextView>getField(activity.get(), "words").getText().toString());
        } finally {
            activity.pause().stop().destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void rejectedAccessibilityOverlayKeepsTheAssistantCardAndSendsOnlyOnce() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        List<String> turns = new ArrayList<>();
        configureVoiceFixture(app, turns);
        Shadows.shadowOf(app).grantPermissions(app.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        var service = Robolectric.buildService(PhoneUseService.class).create();
        service.get().onServiceConnected();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        assertTrue(service.get().enableFromUi(() -> true));
        assertTrue(PhoneUseService.status(app).optBoolean("enabled"));
        WindowManager windows = service.get().getSystemService(WindowManager.class);
        List<Integer> rejectedWindows = new ArrayList<>();
        WindowManager unavailable = (WindowManager) Proxy.newProxyInstance(WindowManager.class.getClassLoader(),
            new Class<?>[]{WindowManager.class}, (proxy, method, args) -> {
                if (method.getName().equals("addView")) {
                    rejectedWindows.add(((WindowManager.LayoutParams) args[1]).type);
                    throw new WindowManager.BadTokenException("Fixture denied the accessibility overlay");
                }
                return method.invoke(windows, args);
            });
        ReflectionHelpers.setField(service.get(), "mWindowManager", unavailable);
        Intent screenOff = new Intent(Intent.ACTION_SCREEN_OFF);
        var receivers = Shadows.shadowOf(app).getReceiversForIntent(screenOff);

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            beginListening(activity, engine).triggerOnResults(recognized("Show mandarina"));
            drain(engine);
            assertEquals(List.of(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY), rejectedWindows);
            assertNull(ReflectionHelpers.getField(service.get(), "assistantResult"));
            assertEquals(receivers, Shadows.shadowOf(app).getReceiversForIntent(screenOff));
            assertFalse(activity.get().isFinishing());
            assertEquals(List.of("Show mandarina"), turns);

            Future<JSONObject> blocked = engine.io.submit(() -> PhoneUseService.execute(app, "mobile_phone_action", obj("action", "home")));
            dispatchPostedTasks(blocked);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> blocked.get(1, TimeUnit.SECONDS));
            Throwable cause = failure.getCause().getCause();
            assertTrue(cause instanceof IOException);
            assertEquals(app.getString(R.string.assistant_local_card_control_paused), cause.getMessage());
            assertTrue(Shadows.shadowOf(service.get()).getGlobalActionsPerformed().isEmpty());

            String requestId = ReflectionHelpers.getField(activity.get(), "localReplyRequest");
            assertFalse(requestId.isBlank());
            completeVoiceTurn(engine, "Mandarina en el asistente");
            TextView words = ReflectionHelpers.getField(activity.get(), "words");
            assertTrue(words.isShown());
            assertEquals("Mandarina en el asistente", words.getText().toString());

            TextView control = ReflectionHelpers.getField(activity.get(), "control");
            control.performClick();
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            drain(engine);
            assertFalse(VoiceInput.active());
            assertEquals("Mandarina en el asistente", words.getText().toString());
            assertTrue(ReflectionHelpers.<TextView>getField(activity.get(), "followUp").isShown());

            activity.pause().stop();
            drain(engine);
            assertEquals(List.of("Show mandarina"), turns);
            assertTrue(PhoneUseService.status(app).optBoolean("enabled"));
            Future<JSONObject> allowed = engine.io.submit(() -> PhoneUseService.execute(app, "mobile_phone_action", obj("action", "home")));
            dispatchPostedTasks(allowed);
            assertTrue(allowed.get(1, TimeUnit.SECONDS).getBoolean("success"));
            assertEquals(List.of(AccessibilityService.GLOBAL_ACTION_HOME), Shadows.shadowOf(service.get()).getGlobalActionsPerformed());
        } finally {
            activity.destroy();
            service.destroy();
            engine.io.shutdownNow();
        }
    }

    @Test @Config(application = MobileCodexApp.class)
    public void localApprovalWaitsForFocusAndDropsAnApprovalTheServerResolved() throws Exception {
        MobileCodexApp app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        Engine engine = app.engine();
        configureVoiceFixture(app, new ArrayList<>());
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        assertFalse(PhoneUseService.status(app).optBoolean("connected"));
        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        var shadow = Shadows.shadowOf(activity.get());
        try (RpcClient rpc = new RpcClient(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), null)) {
            ReflectionHelpers.setField(engine, "rpc", rpc);
            beginListening(activity, engine).triggerOnResults(recognized("Review a fixture command"));
            drain(engine);

            activity.windowFocusChanged(false);
            requestLocalApproval(engine, 1);
            String deferred = ReflectionHelpers.getField(activity.get(), "localApprovalId");
            assertFalse(deferred.isBlank());
            assertNull(shadow.getNextStartedActivity());

            activity.windowFocusChanged(true);
            Intent approval = shadow.getNextStartedActivity();
            assertNotNull(approval);
            assertEquals(AssistantActionActivity.class.getName(), approval.getComponent().getClassName());
            assertEquals(deferred, approval.getStringExtra("approvalId"));
            activity.windowFocusChanged(true);
            assertNull(shadow.getNextStartedActivity());

            resolveLocalApproval(engine, 1);
            activity.windowFocusChanged(false);
            requestLocalApproval(engine, 2);
            assertFalse(ReflectionHelpers.<String>getField(activity.get(), "localApprovalId").isBlank());
            assertNull(shadow.getNextStartedActivity());
            resolveLocalApproval(engine, 2);

            activity.windowFocusChanged(true);
            assertEquals("", ReflectionHelpers.<String>getField(activity.get(), "localApprovalId"));
            assertNull(shadow.getNextStartedActivity());
        } finally {
            activity.pause().stop().destroy();
            ReflectionHelpers.<ScheduledExecutorService>getField(engine, "approvalTimer").shutdownNow();
            engine.io.shutdownNow();
        }
    }

    private static void requestLocalApproval(Engine engine, int id) throws Exception {
        engine.io.submit(() -> ReflectionHelpers.callInstanceMethod(engine, "onRequest", from(Object.class, id),
            from(String.class, AssistantServerApproval.COMMAND), from(JSONObject.class, obj("threadId", "assistant-thread",
                "turnId", "assistant-turn", "itemId", "fixture-" + id, "command", "printf 'review fixture'")))).get(5, TimeUnit.SECONDS);
        drain(engine);
    }

    private static void resolveLocalApproval(Engine engine, int id) throws Exception {
        engine.io.submit(() -> ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, "serverRequest/resolved"),
            from(JSONObject.class, obj("threadId", "assistant-thread", "requestId", id)))).get(5, TimeUnit.SECONDS);
        drain(engine);
        drain(engine);
    }

    private static void configureVoiceFixture(MobileCodexApp app, List<String> turns) {
        Engine engine = app.engine();
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        ReflectionHelpers.setField(engine, "autoRestorePaused", true);
        engine.setTestTransport((method, params) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", "assistant-thread"));
            case "turn/start" -> recordAssistantTurn(params, turns);
            default -> throw new AssertionError(method);
        });
        configureRecognizer(app);
    }

    private static JSONObject recordAssistantTurn(JSONObject params, List<String> turns) throws org.json.JSONException {
        var input = params.getJSONArray("input");
        turns.add(input.getJSONObject(input.length() - 1).getString("text"));
        return obj("turn", obj("id", "assistant-turn"));
    }

    private static void configureRecognizer(MobileCodexApp app) {
        ResolveInfo speechService = new ResolveInfo();
        speechService.serviceInfo = new ServiceInfo();
        speechService.serviceInfo.packageName = "test.speech";
        speechService.serviceInfo.name = "Speech";
        Shadows.shadowOf(app.getPackageManager()).addResolveInfoForIntent(new Intent(RecognitionService.SERVICE_INTERFACE), speechService);
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO);
    }

    private static ShadowSpeechRecognizer beginListening(ActivityController<AssistantEntryActivity> activity,
            Engine engine) throws Exception {
        activity.windowFocusChanged(true);
        drain(engine);
        var speech = Shadows.shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
        speech.triggerOnReadyForSpeech(new Bundle());
        return speech;
    }

    private static Bundle recognized(String text) {
        Bundle words = new Bundle();
        words.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(List.of(text)));
        return words;
    }

    private static void emitAssistantReply(Engine engine, String requestId, String text) throws Exception {
        engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "event", from(String.class, "assistant.reply"),
                from(JSONObject.class, obj("requestId", requestId, "text", text)));
        }).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static void completeVoiceTurn(Engine engine, String text) throws Exception {
        engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, "item/completed"),
                from(JSONObject.class, obj("threadId", "assistant-thread", "turnId", "assistant-turn",
                    "item", obj("id", "answer", "type", "agentMessage", "phase", "final_answer", "text", text))));
            ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, "turn/completed"),
                from(JSONObject.class, obj("threadId", "assistant-thread", "turn", obj("id", "assistant-turn", "status", "completed"))));
        }).get(5, TimeUnit.SECONDS);
        drain(engine);
    }

    private static void drain(Engine engine) throws Exception {
        engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static void dispatchPostedTasks(Future<?> task) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!task.isDone() && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
    }
}
