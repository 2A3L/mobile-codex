package dev.mobilecodex.app;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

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
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import dev.mobilecodex.app.Engine.AssistantControlResult;

import dev.mobilecodex.app.core.PhoneControlGate;
import dev.mobilecodex.app.core.RpcClient;

import static dev.mobilecodex.app.core.Json.obj;
import static dev.mobilecodex.app.core.Json.parse;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class EngineAssistantControlTest {
    private record Prompt(BooleanSupplier claim, Consumer<AssistantControlResult> answer) {}
    private final LinkedBlockingQueue<Prompt> prompts = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<JSONObject> replies = new LinkedBlockingQueue<>();
    private Engine engine;
    private RpcClient rpc;
    private PhoneUseService service;
    private PhoneControlGate gate;

    @Before public void setUp() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        service = Robolectric.buildService(PhoneUseService.class).create().get();
        service.onServiceConnected();
        gate = ReflectionHelpers.getField(service, "gate");
        engine = new Engine(app);
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", "remote"));
            case "turn/start" -> obj("turn", obj("id", "turn"));
            case "turn/steer" -> obj();
            default -> throw new AssertionError(method);
        });
        engine.setTestAssistantControlPrompt((requestId, binding, claim, answer) -> prompts.add(new Prompt(claim, answer)));
        rpc = new RpcClient(new ByteArrayInputStream(new byte[0]), new OutputStream() {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            @Override public void write(int value) {
                if (value == '\n') {
                    replies.add(parse(new String(line.toByteArray(), StandardCharsets.UTF_8)));
                    line.reset();
                } else line.write(value);
            }
        }, null);
        ReflectionHelpers.setField(engine, "rpc", rpc);
    }

    @After public void tearDown() throws Exception {
        if (engine != null) {
            engine.cancelAssistantControl();
            ((ScheduledExecutorService) ReflectionHelpers.getField(engine, "approvalTimer")).shutdownNow();
            engine.io.shutdownNow();
        }
        if (rpc != null) rpc.close();
        ReflectionHelpers.setStaticField(PhoneUseService.class, "instance", null);
    }

    @Test public void voiceStatusWaitsForConsentThenRefreshesOnlyOnce() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt prompt = nextPrompt();
        assertTrue(replies.isEmpty());
        assertTrue(prompt.claim().getAsBoolean());
        gate.enable();
        prompt.answer().accept(AssistantControlResult.GRANTED);
        assertTrue(readStatus(1).getBoolean("enabled"));

        gate.stop();
        status(2);
        assertFalse(readStatus(2).getBoolean("enabled"));
        assertTrue(prompts.isEmpty());
    }

    @Test public void aReconnectedServiceCanAskAgainAfterAnApprovedPrompt() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt initial = nextPrompt();
        assertTrue(initial.claim().getAsBoolean());
        gate.enable();
        initial.answer().accept(AssistantControlResult.GRANTED);
        assertTrue(readStatus(1).getBoolean("enabled"));

        service.onUnbind(new Intent());
        status(2);
        assertFalse(readStatus(2).getBoolean("connected"));
        service.onServiceConnected();
        status(3);
        Prompt recovery = nextPrompt();
        assertFalse(gate.enabled());
        assertTrue(replies.isEmpty());
        recovery.answer().accept(AssistantControlResult.NOT_GRANTED);
        assertFalse(readStatus(3).getBoolean("enabled"));

        service.onUnbind(new Intent());
        service.onServiceConnected();
        status(4);
        assertFalse(readStatus(4).getBoolean("enabled"));
        assertTrue(prompts.isEmpty());
    }

    @Test public void stoppingInvalidatesAStaleConfirmAndAnswersOnlyOnce() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt prompt = nextPrompt();
        CompletableFuture<JSONObject> stopped = new CompletableFuture<>();
        engine.handle("phone.stop", obj(), reply(stopped));
        assertFalse(prompt.claim().getAsBoolean());
        prompt.answer().accept(AssistantControlResult.GRANTED);
        assertFalse(readStatus(1).getBoolean("enabled"));
        stopped.get(5, TimeUnit.SECONDS);
        engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(replies.isEmpty());
    }

    @Test public void aDisconnectedUnansweredPromptNeedsFreshConsentOnTheReplacementBinding() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt prompt = nextPrompt();
        service.onUnbind(new Intent());
        prompt.answer().accept(AssistantControlResult.DISCONNECTED);
        JSONObject interrupted = readStatus(1);
        assertTrue(interrupted.getBoolean("consentInterrupted"));
        assertFalse(interrupted.getBoolean("enabled"));
        assertFalse(interrupted.has("androidctl"));

        status(2);
        assertTrue(readStatus(2).getBoolean("consentInterrupted"));
        assertTrue(prompts.isEmpty());

        service.onServiceConnected();
        assertFalse(prompt.claim().getAsBoolean());
        status(3);
        Prompt replacement = nextPrompt();
        assertFalse(gate.enabled());
        prompt.answer().accept(AssistantControlResult.GRANTED);
        assertTrue(replacement.claim().getAsBoolean());
        gate.enable();
        replacement.answer().accept(AssistantControlResult.GRANTED);
        assertTrue(readStatus(3).getBoolean("enabled"));
        assertTrue(replies.isEmpty());
    }

    @Test public void aRebindDoesNotTurnAnExplicitRejectionIntoAnInterruptedPrompt() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt prompt = nextPrompt();
        service.onUnbind(new Intent());
        service.onServiceConnected();
        prompt.answer().accept(AssistantControlResult.NOT_GRANTED);
        assertFalse(readStatus(1).optBoolean("consentInterrupted"));
        status(2);
        assertFalse(readStatus(2).getBoolean("enabled"));
        assertTrue(prompts.isEmpty());
    }

    @Test public void anExplicitStopRemainsRevokedAcrossReconnectionAndSteering() throws Exception {
        startVoiceTurn();
        status(1);
        Prompt prompt = nextPrompt();
        assertTrue(prompt.claim().getAsBoolean());
        gate.enable();
        prompt.answer().accept(AssistantControlResult.GRANTED);
        assertTrue(readStatus(1).getBoolean("enabled"));

        CompletableFuture<JSONObject> stopped = new CompletableFuture<>();
        engine.handle("phone.stop", obj(), reply(stopped));
        stopped.get(5, TimeUnit.SECONDS);
        service.onUnbind(new Intent());
        service.onServiceConnected();

        CompletableFuture<JSONObject> steered = new CompletableFuture<>();
        String thread = ReflectionHelpers.getField(engine, "threadId");
        engine.sendFromAssistant(obj("requestId", UUID.randomUUID().toString(), "text", "Continue",
            "expectedThreadId", thread, "expectedTurnId", "turn", "workspaceKey", "", "assistantAccountKey", ""),
            id -> false, reply(steered));
        assertTrue(steered.get(5, TimeUnit.SECONDS).getBoolean("ok"));
        status(2);
        assertFalse(readStatus(2).getBoolean("enabled"));
        assertTrue(prompts.isEmpty());
    }

    @Test public void ordinaryChatStatusNeverPrompts() throws Exception {
        CompletableFuture<JSONObject> sent = new CompletableFuture<>();
        engine.handle("chat.send", obj("text", "Open settings"), reply(sent));
        sent.get(5, TimeUnit.SECONDS);
        status(1);
        assertFalse(readStatus(1).getBoolean("enabled"));
        assertTrue(prompts.isEmpty());
    }

    @Test public void aTerminalNotificationCancelsAnActionAlreadyWaitingForAndroid() throws Exception {
        startVoiceTurn();
        gate.enable();
        JSONObject action = obj("threadId", "remote", "turnId", "turn", "tool", "mobile_phone_action",
            "arguments", obj("action", "home"));
        engine.receiveCodexRequest(null, rpc, 1, "item/tool/call", action);
        java.util.Set<?> pending = ReflectionHelpers.getField(service, "pending");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (pending.isEmpty() && System.nanoTime() < deadline) Thread.sleep(2);
        assertFalse(pending.isEmpty());

        engine.receiveCodexNotification(null, rpc, "turn/completed",
            obj("threadId", "remote", "turn", obj("id", "turn", "status", "completed")));
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (replies.isEmpty() && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
        JSONObject queued = replies.poll(5, TimeUnit.SECONDS);
        assertNotNull(queued);
        assertEquals(1, queued.getInt("id"));
        assertFalse(queued.getJSONObject("result").getBoolean("success"));
        assertTrue(Shadows.shadowOf(service).getGlobalActionsPerformed().isEmpty());

        engine.receiveCodexRequest(null, rpc, 2, "item/tool/call", action);
        JSONObject late = replies.poll(5, TimeUnit.SECONDS);
        assertNotNull(late);
        assertEquals(2, late.getInt("id"));
        assertFalse(late.getJSONObject("result").getBoolean("success"));
        assertTrue(Shadows.shadowOf(service).getGlobalActionsPerformed().isEmpty());
    }

    @Test public void cliStatusRequiresTheActiveTurnAndOriginalConsent() throws Exception {
        startVoiceTurn();
        engine.io.submit(() -> {
            gate.enable();
            String local = ReflectionHelpers.getField(engine, "threadId");
            AccountProfiles profiles = ReflectionHelpers.getField(engine, "accountProfiles");
            String token = UUID.randomUUID().toString();
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            ReflectionHelpers.setField(engine, "phoneCliLease", new Engine.PhoneCliLease(token, rpc, local, "remote", "turn", "",
                profiles.activeKey(), PhoneUseService.cliConsent(), deadline));

            assertTrue(engine.runPhoneCli(token, "mobile_phone_status", obj(), deadline).getBoolean("success"));
            assertThrows(IOException.class, () -> engine.runPhoneCli("foreign", "mobile_phone_status", obj(), deadline));
            assertThrows(IOException.class, () -> engine.runPhoneCli(token, "mobile_phone_status", obj(), 0));
            Map<String, String> turns = ReflectionHelpers.getField(engine, "runningTurns");
            turns.put(local, "next-turn");
            assertThrows(IOException.class, () -> engine.runPhoneCli(token, "mobile_phone_status", obj(), deadline));
            turns.put(local, "turn");
            gate.stop();
            gate.enable();
            IOException stopped = assertThrows(IOException.class,
                () -> engine.runPhoneCli(token, "mobile_phone_status", obj(), deadline));
            assertTrue(stopped.getMessage().contains("stopped"));
            return null;
        }).get(5, TimeUnit.SECONDS);
    }

    private void startVoiceTurn() throws Exception {
        CompletableFuture<JSONObject> sent = new CompletableFuture<>();
        engine.sendFromAssistant(obj("requestId", UUID.randomUUID().toString(), "text", "Open settings",
            "expectedThreadId", "", "workspaceKey", "", "assistantAccountKey", ""), id -> false, reply(sent));
        sent.get(5, TimeUnit.SECONDS);
    }

    private void status(int id) throws Exception {
        engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "onRequest", from(Object.class, id),
                from(String.class, "item/tool/call"), from(JSONObject.class,
                    obj("threadId", "remote", "turnId", "turn", "tool", "mobile_phone_status", "arguments", obj())));
        }).get(5, TimeUnit.SECONDS);
    }

    private Prompt nextPrompt() throws InterruptedException {
        Prompt prompt = prompts.poll(5, TimeUnit.SECONDS);
        assertNotNull(prompt);
        return prompt;
    }

    private JSONObject readStatus(int id) throws Exception {
        JSONObject packet = replies.poll(5, TimeUnit.SECONDS);
        assertNotNull(packet);
        assertEquals(id, packet.getInt("id"));
        JSONObject result = packet.getJSONObject("result");
        assertTrue(result.getBoolean("success"));
        return new JSONObject(result.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }

    private static Engine.Reply reply(CompletableFuture<JSONObject> result) {
        return (value, error) -> {
            if (error == null) result.complete(value);
            else result.completeExceptionally(error);
        };
    }
}
