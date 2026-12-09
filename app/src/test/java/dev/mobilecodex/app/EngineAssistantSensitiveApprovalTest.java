package dev.mobilecodex.app;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;

import dev.mobilecodex.app.core.PhoneControlGate;
import dev.mobilecodex.app.core.RpcClient;
import dev.mobilecodex.app.core.Texts;
import dev.mobilecodex.app.core.Utf8Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static dev.mobilecodex.app.core.Json.obj;
import static dev.mobilecodex.app.core.Json.parse;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = MobileCodexApp.class)
public class EngineAssistantSensitiveApprovalTest {
    private static final String MAIL = "mobile_phone_send_email";
    private static final String MUSIC = "mobile_phone_recognize_music";
    private static final String DELETE = "mobile_delete";
    private static final String PREVIEW = "Fixture inbox / assigned subject / body";
    private static final String REMOTE = "voice-remote";
    private static final String TURN = "voice-turn";
    private final LinkedBlockingQueue<JSONObject> replies = new LinkedBlockingQueue<>();
    private MobileCodexApp app;
    private Engine engine;
    private RpcClient rpc;
    private ActivityController<AssistantActionActivity> prompt;
    private File disposable;

    @Before public void setUp() throws Exception {
        app = (MobileCodexApp) RuntimeEnvironment.getApplication();
        engine = app.engine();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        ReflectionHelpers.setField(engine, "permissionMode", "workspace-write");
        ReflectionHelpers.setField(engine, "approvalMode", "allow-all");
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", REMOTE));
            case "turn/start" -> obj("turn", obj("id", TURN));
            default -> throw new AssertionError(method);
        });
        rpc = new RpcClient(new ByteArrayInputStream(new byte[0]), new OutputStream() {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            @Override public void write(int value) {
                if (value == '\n') {
                    replies.add(parse(line.toString(StandardCharsets.UTF_8)));
                    line.reset();
                } else {
                    line.write(value);
                }
            }
        }, null);
        ReflectionHelpers.setField(engine, "rpc", rpc);
        assertNull(ReflectionHelpers.getField(engine, "ui"));
        CompletableFuture<JSONObject> sent = new CompletableFuture<>();
        engine.sendFromAssistant(obj("requestId", UUID.randomUUID().toString(), "text", "Do the test action",
            "expectedThreadId", "", "workspaceKey", "", "assistantAccountKey", ""), approvalId -> {
                AssistantActionActivity.open(app, approvalId);
                return true;
            }, (value, error) -> {
                if (error != null) sent.completeExceptionally(error);
                else sent.complete(value);
            });
        assertTrue(sent.get(5, TimeUnit.SECONDS).getBoolean("ok"));
    }

    @After public void tearDown() throws Exception {
        Texts.configure(true, Map.of());
        if (prompt != null) prompt.pause().stop().destroy();
        if (engine != null) {
            engine.cancelAssistantApproval();
            engine.cancelExternalPhoneAction(null);
            engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            ((ScheduledExecutorService) ReflectionHelpers.getField(engine, "approvalTimer")).shutdownNow();
            engine.io.shutdownNow();
        }
        if (rpc != null) rpc.close();
        if (disposable != null) Files.deleteIfExists(disposable.toPath());
    }

    @Test public void nativeMailPromptShowsExactDetailsAndStartsTheFixtureOnlyOnOneTap() throws Exception {
        AtomicInteger started = new AtomicInteger();
        engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
            "Fixture mail", PREVIEW, "Send fixture", MAIL, false, cancelled -> {
                if (cancelled.getAsBoolean()) throw new IOException("Unexpected cancellation");
                started.incrementAndGet();
                return obj("status", "accepted");
            }));
        tool(1, MAIL, obj()).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertNotNull(findText(PREVIEW));
        assertFalse(app.getPackageManager().getActivityInfo(prompt.get().getComponentName(), 0).exported);
        assertEquals(0, started.get());
        assertTrue(replies.isEmpty());

        Button confirm = (Button) findText("Send fixture");
        assertTrue(confirm.performClick());
        assertFalse(confirm.isEnabled());
        stopPromptBeforeReply();
        assertTrue(reply(1).getBoolean("success"));
        assertEquals(1, started.get());
    }

    @Test public void acceptedMailIsStillReportedIfTheTurnIsRevokedWhileThePromptCloses() throws Exception {
        engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
            "Fixture mail", PREVIEW, "Send fixture", MAIL, false, cancelled -> obj("status", "accepted")));
        tool(1, MAIL, obj()).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertTrue(findText("Send fixture").performClick());
        awaitPromptFinishing();
        engine.revokeAssistantApprovals();
        stopPromptBeforeReply();
        JSONObject result = reply(1);
        assertTrue(result.getBoolean("success"));
        assertEquals("accepted", new JSONObject(result.getJSONArray("contentItems").getJSONObject(0).getString("text"))
            .getString("status"));
    }

    @Test public void losingNativeFocusDuringRecordingPreventsUpload() throws Exception {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO);
        CountDownLatch recordStarted = new CountDownLatch(1);
        CountDownLatch recordCanFinish = new CountDownLatch(1);
        AtomicBoolean uploaded = new AtomicBoolean();
        engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
            "Fixture music", "Capture a synthetic sample", "Record fixture", MUSIC, true, cancelled -> {
                recordStarted.countDown();
                if (!recordCanFinish.await(5, TimeUnit.SECONDS) || cancelled.getAsBoolean())
                    throw new IOException("Fixture capture cancelled");
                uploaded.set(true);
                return obj("status", "identified");
            }));
        tool(1, MUSIC, obj()).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertTrue(findText("Record fixture").performClick());
        try {
            assertTrue(recordStarted.await(5, TimeUnit.SECONDS));
            prompt.windowFocusChanged(false);
        } finally {
            recordCanFinish.countDown();
        }
        stopPromptBeforeReply();
        assertFalse(reply(1).getBoolean("success"));
        assertFalse(uploaded.get());
    }

    @Test public void deletionRemainsUnchangedWhenKeyguardAppearsAfterTap() throws Exception {
        disposable = new File(new File(app.getFilesDir(), "workspace"), "sensitive-fixture.txt");
        Utf8Files.write(disposable.toPath(), "keep these bytes");
        tool(1, DELETE, obj("path", disposable.getName())).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertTrue(disposable.isFile());
        assertTrue(replies.isEmpty());

        CountDownLatch checkAfterTap = new CountDownLatch(1);
        Future<?> blockedCheck = engine.io.submit(() -> checkAfterTap.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(findText(dev.mobilecodex.app.core.Texts.t("적용")).performClick());
            Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        } finally {
            checkAfterTap.countDown();
        }
        blockedCheck.get(5, TimeUnit.SECONDS);
        stopPromptBeforeReply();
        assertFalse(reply(1).getBoolean("success"));
        assertEquals("keep these bytes", Utf8Files.read(disposable.toPath()));

        Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        tool(2, DELETE, obj("path", disposable.getName())).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertTrue(findText(dev.mobilecodex.app.core.Texts.t("적용")).performClick());
        awaitEngine();
        assertFalse(disposable.exists());
        stopPromptBeforeReply();
        assertTrue(reply(2).getBoolean("success"));
    }

    @Test public void nativeApprovalRejectsADirectoryThatGainedAFileWhileDisplayed() throws Exception {
        var folder = Files.createTempDirectory(new File(app.getFilesDir(), "workspace").toPath(), "approval-delete-");
        var nested = folder.resolve("nested");
        var original = nested.resolve("original.txt");
        var added = nested.resolve("added.txt");
        try {
            Files.createDirectory(nested);
            Utf8Files.write(original, "original");
            tool(1, DELETE, obj("path", folder.getFileName().toString())).get(5, TimeUnit.SECONDS);
            openPrompt();
            var reviewedTime = Files.getLastModifiedTime(folder);
            Utf8Files.write(added, "added during review");
            assertEquals(reviewedTime, Files.getLastModifiedTime(folder));

            assertTrue(findText(Texts.t("적용")).performClick());
            stopPromptBeforeReply();
            assertFalse(reply(1).getBoolean("success"));
            assertEquals("original", Utf8Files.read(original));
            assertEquals("added during review", Utf8Files.read(added));
        } finally {
            Files.deleteIfExists(added);
            Files.deleteIfExists(original);
            Files.deleteIfExists(nested);
            Files.deleteIfExists(folder);
        }
    }

    @Test public void activeCliLeaseCannotOperateTheNativeDeletionPrompt() throws Exception {
        var service = Robolectric.buildService(PhoneUseService.class).create();
        service.get().onServiceConnected();
        try {
            PhoneControlGate gate = ReflectionHelpers.getField(service.get(), "gate");
            gate.enable();
            String token = UUID.randomUUID().toString();
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            engine.io.submit(() -> {
                String localThread = ReflectionHelpers.getField(engine, "threadId");
                AccountProfiles profiles = ReflectionHelpers.getField(engine, "accountProfiles");
                ReflectionHelpers.setField(engine, "phoneCliLease", new Engine.PhoneCliLease(token, rpc, localThread,
                    REMOTE, TURN, "", profiles.activeKey(), PhoneUseService.cliConsent(), deadline));
                assertTrue(engine.runPhoneCli(token, "mobile_phone_status", obj(), deadline).getBoolean("success"));
                return null;
            }).get(5, TimeUnit.SECONDS);

            disposable = new File(new File(app.getFilesDir(), "workspace"), "sensitive-cli-fixture.txt");
            Utf8Files.write(disposable.toPath(), "untouched");
            tool(1, DELETE, obj("path", disposable.getName())).get(5, TimeUnit.SECONDS);
            openPrompt();
            engine.io.submit(() -> {
                assertThrows(IOException.class, () -> engine.runPhoneCli(token, "mobile_phone_action",
                    obj("action", "tap", "x", 0, "y", 0), deadline));
                return null;
            }).get(5, TimeUnit.SECONDS);
            Future<?> direct = tool(2, "mobile_phone_action", obj("action", "tap", "x", 0, "y", 0));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!direct.isDone() && System.nanoTime() < end) {
                idleMain();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            direct.get(1, TimeUnit.SECONDS);
            JSONObject denied = reply(2);
            assertFalse(denied.getBoolean("success"));
            assertEquals(app.getString(R.string.phone_external_in_progress),
                denied.getJSONArray("contentItems").getJSONObject(0).getString("text"));
            assertTrue(replies.isEmpty());
            assertEquals("untouched", Utf8Files.read(disposable.toPath()));
            prompt.windowFocusChanged(false);
            stopPromptBeforeReply();
            assertFalse(reply(1).getBoolean("success"));
        } finally {
            service.destroy();
        }
    }

    @Test public void nativeCommandAndQueuedNetworkApprovalEachUseTheirOwnRequestId() throws Exception {
        String command = "printf 'Arm test' > /tmp/mobile-codex-fixture\nprintf 'Done'";
        request(11, AssistantServerApproval.COMMAND, obj("threadId", REMOTE, "turnId", TURN, "itemId", "shell-a",
            "kind", "command", "cwd", "/tmp", "command", command, "availableDecisions", new JSONArray().put("accept").put("cancel")));
        openPrompt();
        assertNotNull(findVisibleText(command));
        assertTrue(requests().isEmpty());
        assertTrue(replies.isEmpty());

        String host = "codex.example.test:2222";
        request(12, AssistantServerApproval.COMMAND, obj("threadId", REMOTE, "turnId", TURN, "itemId", "shell-b",
            "kind", "command", "networkApprovalContext", obj("host", host, "protocol", "socks5Tcp"),
            "availableDecisions", new JSONArray().put("accept").put("decline")));
        idleMain();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());

        Button confirm = (Button) findText(app.getString(R.string.assistant_approval_allow_once));
        assertTrue(confirm.performClick());
        assertFalse(confirm.isEnabled());
        stopPromptBeforeReply();
        assertEquals("accept", reply(11).getString("decision"));
        awaitEngine();
        openPrompt();
        assertNotNull(findText(app.getString(R.string.assistant_approval_network)));
        assertNotNull(findVisibleText("socks5Tcp · " + host));
        assertTrue(replies.isEmpty());
        assertTrue(findText(app.getString(R.string.assistant_approval_allow_once)).performClick());
        stopPromptBeforeReply();
        assertEquals("accept", reply(12).getString("decision"));
        awaitEngine();
        assertTrue(replies.isEmpty());
    }

    @Test public void nativeCommandDeclinesWhenOnlySessionApprovalIsOffered() throws Exception {
        request(13, AssistantServerApproval.COMMAND, obj("threadId", REMOTE, "turnId", TURN, "itemId", "shell-session",
            "kind", "command", "command", "printf 'fixture'", "availableDecisions", new JSONArray().put("acceptForSession").put("cancel")));
        assertEquals("cancel", reply(13).getString("decision"));
        idleMain();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertTrue(requests().isEmpty());
    }

    @Test public void permissionGrantUsesThePresentedProfileForThisTurn() throws Exception {
        String path = "/tmp/assistant-review";
        JSONArray writes = new JSONArray().put(path);
        JSONObject permissions = obj("fileSystem", obj("read", new JSONArray().put("/tmp/assistant-input"), "write", writes),
            "network", obj("enabled", true));
        String requested = permissions.toString();
        request(14, AssistantServerApproval.PERMISSIONS, obj("threadId", REMOTE, "turnId", TURN, "itemId", "permissions-a",
            "cwd", "/tmp", "permissions", permissions));
        openPrompt();
        assertEquals(requested, permissions.toString());
        String preview = findVisibleText("\"fileSystem\"").getText().toString();
        JSONObject shown = new JSONObject(preview.substring(preview.indexOf('{')));
        assertEquals(path, shown.getJSONObject("fileSystem").getJSONArray("write").getString(0));
        assertEquals("/tmp/assistant-input", shown.getJSONObject("fileSystem").getJSONArray("read").getString(0));

        writes.put("/tmp/never-presented");
        assertTrue(findText(app.getString(R.string.assistant_approval_allow_turn)).performClick());
        stopPromptBeforeReply();
        JSONObject result = reply(14);
        assertEquals("turn", result.getString("scope"));
        JSONObject granted = result.getJSONObject("permissions");
        assertTrue(granted.getJSONObject("network").getBoolean("enabled"));
        assertEquals(path, granted.getJSONObject("fileSystem").getJSONArray("write").getString(0));
        assertEquals(1, granted.getJSONObject("fileSystem").getJSONArray("write").length());
    }

    @Test public void serverResolutionClosesNativePromptWithoutALateResponse() throws Exception {
        request(15, AssistantServerApproval.COMMAND, obj("threadId", REMOTE, "turnId", TURN, "itemId", "resolved-shell",
            "command", "printf 'resolved fixture'"));
        openPrompt();
        Button confirm = (Button) findText(app.getString(R.string.assistant_approval_allow_once));
        notifyServer("serverRequest/resolved", obj("threadId", REMOTE, "requestId", "15"));
        idleMain();
        assertFalse(prompt.get().isFinishing());
        notifyServer("serverRequest/resolved", obj("threadId", REMOTE, "requestId", 15));
        awaitEngine();
        idleMain();
        assertTrue(prompt.get().isFinishing());
        confirm.performClick();
        awaitEngine();
        assertTrue(replies.isEmpty());
    }

    @Test public void phoneLockAfterTappingStopsCommandApprovalBeforeTheRpcReply() throws Exception {
        request(16, AssistantServerApproval.COMMAND, obj("threadId", REMOTE, "turnId", TURN, "itemId", "locked-shell",
            "kind", "command", "command", "printf 'locked fixture'"));
        openPrompt();
        CountDownLatch checkAfterTap = new CountDownLatch(1);
        Future<?> blockedCheck = engine.io.submit(() -> checkAfterTap.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(findText(app.getString(R.string.assistant_approval_allow_once)).performClick());
            Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        } finally {
            checkAfterTap.countDown();
        }
        blockedCheck.get(5, TimeUnit.SECONDS);
        stopPromptBeforeReply();
        assertEquals("decline", reply(16).getString("decision"));
    }

    @Test public void fileChangesArePresentedOnlyForTheMatchingPendingItem() throws Exception {
        String path = "/tmp/assistant-patch";
        String diff = "@@ -1 +1 @@\n-before\n+after\n";
        notifyServer("item/started", obj("threadId", REMOTE, "turnId", TURN, "item", obj("id", "edit-a", "type", "fileChange",
            "status", "inProgress", "changes", new JSONArray().put(obj("path", path, "kind", obj("type", "update"), "diff", diff)))));
        request(17, AssistantServerApproval.FILE_CHANGE, obj("threadId", REMOTE, "turnId", TURN, "itemId", "different-edit"));
        assertEquals("decline", reply(17).getString("decision"));
        request(18, AssistantServerApproval.FILE_CHANGE, obj("threadId", REMOTE, "turnId", TURN, "itemId", "edit-a"));
        openPrompt();
        assertNotNull(findVisibleText(path));
        assertNotNull(findVisibleText("-before\n+after"));
        assertTrue(findText(app.getString(R.string.assistant_approval_allow_once)).performClick());
        stopPromptBeforeReply();
        assertEquals("accept", reply(18).getString("decision"));
    }

    @Test public void voiceQuestionAllowsReadOnlyTurnToAnswerMultipleQuestionsAfterClose() throws Exception {
        ReflectionHelpers.setField(engine, "permissionMode", "read-only");
        String offered = "Teléfono";
        String header = "Nombre";
        String question = "¿Cómo lo llamamos?";
        JSONArray questions = new JSONArray()
            .put(obj("id", "device", "header", "Dispositivo", "question", "¿Qué dispositivo usamos?",
                "isOther", false, "isSecret", false, "options", new JSONArray()
                    .put(obj("label", offered, "description", "Este dispositivo"))
                    .put(obj("label", "PC", "description", "El equipo conectado"))))
            .put(obj("id", "name", "header", header, "question", question,
                "isOther", true, "isSecret", false, "options", new JSONArray()
                    .put(obj("label", "Nota nueva", "description", ""))));
        questionRequest(19, TURN, questions);
        openPrompt();
        assertTrue((prompt.get().getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        assertNotNull(findText(app.getString(R.string.assistant_question_title)));
        assertTrue(requests().isEmpty());

        Button send = (Button) findText(app.getString(R.string.assistant_question_send));
        assertTrue(send.performClick());
        assertTrue(send.isEnabled());
        assertNotNull(findText(app.getString(R.string.assistant_question_incomplete)));
        awaitEngine();
        assertTrue(replies.isEmpty());

        EditText answer = prompt.get().findViewById(findText(header + "\n" + question).getLabelFor());
        assertEquals(View.GONE, answer.getVisibility());
        RadioButton option = (RadioButton) findText(offered + "\nEste dispositivo");
        option.performClick();
        assertTrue(option.isChecked());
        findText(app.getString(R.string.assistant_question_other)).performClick();
        assertEquals(View.VISIBLE, answer.getVisibility());
        answer.setText("   ");
        assertTrue(send.performClick());
        assertTrue(send.isEnabled());
        awaitEngine();
        assertTrue(replies.isEmpty());

        String typed = "  Nota del martes — revisada  ";
        answer.setText(typed);
        assertTrue(send.performClick());
        assertFalse(send.isEnabled());
        stopPromptBeforeReply();

        JSONObject answers = reply(19).getJSONObject("answers");
        assertEquals(2, answers.length());
        assertEquals(offered, answers.getJSONObject("device").getJSONArray("answers").getString(0));
        assertEquals(typed, answers.getJSONObject("name").getJSONArray("answers").getString(0));
        awaitEngine();
        assertTrue(replies.isEmpty());
    }

    @Test public void voiceQuestionsForAnotherTurnAndSecretQuestionsAreDeclinedWithoutUi() throws Exception {
        questionRequest(20, "previous-turn", textQuestion(false));
        assertEquals(0, reply(20).getJSONObject("answers").length());
        questionRequest(21, TURN, textQuestion(true));
        assertEquals(0, reply(21).getJSONObject("answers").length());
        idleMain();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertTrue(requests().isEmpty());
    }

    @Test public void cancellingVoiceQuestionDiscardsTheUnsubmittedAnswer() throws Exception {
        questionRequest(22, TURN, textQuestion(false));
        openPrompt();
        EditText answer = prompt.get().findViewById(findText("¿Qué nombre quieres usar?").getLabelFor());
        answer.setText("Borrador sin confirmar");
        assertTrue(findText(app.getString(android.R.string.cancel)).performClick());
        stopPromptBeforeReply();
        assertEquals(0, reply(22).getJSONObject("answers").length());
        awaitEngine();
        assertTrue(replies.isEmpty());
    }

    @Test public void phoneLockBetweenQuestionTapAndCloseDiscardsTheAnswer() throws Exception {
        questionRequest(23, TURN, textQuestion(false));
        openPrompt();
        EditText answer = prompt.get().findViewById(findText("¿Qué nombre quieres usar?").getLabelFor());
        answer.setText("Respuesta que no debe salir al bloquear");
        assertTrue(findText(app.getString(R.string.assistant_question_send)).performClick());
        awaitEngine();
        idleMain();
        assertTrue(prompt.get().isFinishing());
        assertTrue(replies.isEmpty());
        Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        stopPromptBeforeReply();
        assertEquals(0, reply(23).getJSONObject("answers").length());
        awaitEngine();
        assertTrue(replies.isEmpty());
    }

    private void questionRequest(int id, String turn, JSONArray questions) throws Exception {
        request(id, "item/tool/requestUserInput", obj("threadId", REMOTE, "turnId", turn, "itemId", "question-" + id,
            "questions", questions, "isBlocking", false, "autoResolutionMs", JSONObject.NULL));
    }

    private static JSONArray textQuestion(boolean secret) {
        return new JSONArray().put(obj("id", "name", "header", "", "question", "¿Qué nombre quieres usar?",
            "isSecret", secret, "isOther", false, "options", JSONObject.NULL));
    }

    private Future<?> tool(int id, String name, JSONObject arguments) {
        return engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "onRequest", from(Object.class, id),
                from(String.class, "item/tool/call"), from(JSONObject.class,
                    obj("threadId", REMOTE, "turnId", TURN, "tool", name, "arguments", arguments)));
        });
    }

    private void request(int id, String method, JSONObject params) throws Exception {
        engine.io.submit(() -> ReflectionHelpers.callInstanceMethod(engine, "onRequest", from(Object.class, id),
            from(String.class, method), from(JSONObject.class, params))).get(5, TimeUnit.SECONDS);
    }

    private void notifyServer(String method, JSONObject params) throws Exception {
        engine.io.submit(() -> ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, method),
            from(JSONObject.class, params))).get(5, TimeUnit.SECONDS);
    }

    private void awaitEngine() throws Exception {
        engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    private Map<String, ?> requests() {
        return ReflectionHelpers.getField(engine, "requests");
    }

    private void openPrompt() {
        idleMain();
        Intent intent = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(intent);
        assertEquals(AssistantActionActivity.class.getName(), intent.getComponent().getClassName());
        prompt = Robolectric.buildActivity(AssistantActionActivity.class, intent).setup().windowFocusChanged(true);
        assertTrue(prompt.get().available(false));
    }

    private void stopPromptBeforeReply() throws Exception {
        awaitPromptFinishing();
        prompt.pause();
        assertTrue(replies.isEmpty());
        prompt.stop().destroy();
        prompt = null;
    }

    private void awaitPromptFinishing() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            awaitEngine();
            idleMain();
            if (prompt.get().isFinishing()) break;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        } while (System.nanoTime() < deadline);
        assertTrue(prompt.get().isFinishing());
        assertTrue("The tool must not reply while the approval window is active", replies.isEmpty());
    }

    private TextView findText(String label) {
        ArrayList<View> matching = new ArrayList<>();
        prompt.get().getWindow().getDecorView().findViewsWithText(matching, label, View.FIND_VIEWS_WITH_TEXT);
        return matching.stream().filter(TextView.class::isInstance).map(TextView.class::cast)
            .filter(view -> label.contentEquals(view.getText())).findFirst().orElseThrow();
    }

    private TextView findVisibleText(String text) {
        ArrayList<View> matching = new ArrayList<>();
        prompt.get().getWindow().getDecorView().findViewsWithText(matching, text, View.FIND_VIEWS_WITH_TEXT);
        return matching.stream().filter(TextView.class::isInstance).map(TextView.class::cast)
            .filter(view -> view.getText().toString().contains(text)).findFirst().orElseThrow();
    }

    private JSONObject reply(int id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        JSONObject packet;
        do {
            idleMain();
            packet = replies.poll(10, TimeUnit.MILLISECONDS);
        } while (packet == null && System.nanoTime() < deadline);
        assertNotNull(packet);
        assertEquals(id, packet.getInt("id"));
        return packet.getJSONObject("result");
    }

    private static void idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
