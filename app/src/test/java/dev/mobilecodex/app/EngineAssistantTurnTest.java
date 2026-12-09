package dev.mobilecodex.app;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import dev.mobilecodex.app.core.PhoneToolCatalog;
import dev.mobilecodex.app.core.RpcClient;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class EngineAssistantTurnTest {
    @Test public void assistantRecognizesOnlyItsFinalOutputAndResumesItsOwnConversation() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Engine engine = new Engine(app);
        var activeAccount = app.getFilesDir().toPath().resolve("account-profiles/active");
        Files.write(activeAccount, "test-account".getBytes(StandardCharsets.UTF_8));
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        List<JSONObject> replies = new ArrayList<>();
        List<JSONObject> progress = new ArrayList<>();
        List<JSONObject> turns = new ArrayList<>();
        List<String> started = new ArrayList<>();
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> {
                String remote = "thread-" + (started.size() + 1);
                started.add(remote);
                yield obj("thread", obj("id", remote));
            }
            case "thread/resume" -> obj();
            case "account/read" -> obj("account", obj("type", "chatgpt", "email", "unexpected@example.test"));
            case "account/rateLimits/read" -> obj("rateLimits", obj());
            case "turn/start" -> {
                turns.add(args);
                yield obj("turn", obj("id", "turn-" + turns.size()));
            }
            default -> throw new AssertionError(method);
        });
        Engine.Ui observer = new Engine.Ui() {
            @Override public void event(String name, JSONObject data) {
                if (name.equals("assistant.reply")) replies.add(data);
                if (name.equals("assistant.progress")) progress.add(data);
            }
            @Override public void approval(Engine.Approval approval) {}
        };
        engine.observe(observer);
        try {
            JSONObject destination = destination(engine);
            String request = UUID.randomUUID().toString();
            var conversation = Engine.AssistantConversation.from(assistantSend(engine, destination, request, "Display hello"));
            assertEquals("test-account", conversation.accountKey());
            assertFalse(conversation.threadId().isBlank());
            assertThrows(ExecutionException.class, () -> destination(engine, conversation));
            var voiceInput = turns.get(0).getJSONArray("input");
            assertTrue(voiceInput.getJSONObject(0).getString("text").contains("shown in a visible card"));
            assertEquals("Display hello", voiceInput.getJSONObject(voiceInput.length() - 1).getString("text"));

            notification(engine, "item/completed", message("thread-1", "turn-1", "comment", "commentary", "Starting"));
            notification(engine, "item/completed", message("thread-1", "turn-other", "old-comment", "commentary", "Old update"));
            notification(engine, "item/agentMessage/delta", obj("threadId", "thread-1", "turnId", "turn-1",
                "itemId", "incomplete", "delta", "Incomplete text"));
            notification(engine, "item/completed", message("thread-1", "turn-other", "wrong", "final_answer", "Wrong turn"));
            notification(engine, "turn/completed", complete("another-thread", "turn-1"));
            assertEquals(1, progress.size());
            assertEquals(request, progress.get(0).getString("requestId"));
            assertEquals("Starting", progress.get(0).getString("text"));
            assertTrue(replies.isEmpty());
            notification(engine, "item/completed", message("thread-1", "turn-1", "answer", "final_answer", "hello"));
            notification(engine, "item/completed", message("thread-1", "turn-1", "late", "commentary", "Late update"));
            assertEquals(1, progress.size());
            notification(engine, "turn/completed", complete("thread-1", "turn-1"));
            notification(engine, "turn/completed", complete("thread-1", "turn-1"));
            assertEquals(1, replies.size());
            assertEquals(request, replies.get(0).getString("requestId"));
            assertEquals("hello", replies.get(0).getString("text"));

            handle(engine, "chat.new", obj());
            handle(engine, "chat.send", obj("text", "Normal chat"));
            String ordinaryThread = ReflectionHelpers.getField(engine, "threadId");
            assertEquals(1, turns.get(1).getJSONArray("input").length());
            assertThrows(ExecutionException.class, () -> destination(engine));
            notification(engine, "turn/completed", complete("thread-2", "turn-2"));

            assertEquals(conversation.threadId(), destination(engine).getString("threadId"));
            app.getSharedPreferences("assistant-threads", 0).edit().putString(conversation.accountKey(), ordinaryThread).apply();
            var followUp = destination(engine, conversation);
            handle(engine, "chat.resume", obj("id", ordinaryThread));
            assertThrows(ExecutionException.class, () ->
                assistantSend(engine, followUp, UUID.randomUUID().toString(), "Wrong thread"));
            assistantSend(engine, destination(engine, conversation), UUID.randomUUID().toString(), "Make it bigger");
            assertEquals(List.of("thread-1", "thread-2"), started);
            assertEquals("thread-1", turns.get(2).getString("threadId"));
            notification(engine, "turn/completed", complete("thread-1", "turn-3"));

            var beforeRestart = destination(engine, conversation);
            Files.write(engine.processHomeForTest().toPath().resolve("auth.json"),
                obj("tokens", obj("access_token", "fixture-token")).toString().getBytes(StandardCharsets.UTF_8));
            engine.setTestAccountValidation(true);
            assertThrows(ExecutionException.class, () ->
                assistantSend(engine, beforeRestart, UUID.randomUUID().toString(), "Do not send after the identity changes"));
            assertNotEquals("test-account", new String(Files.readAllBytes(activeAccount), StandardCharsets.UTF_8).trim());
            assertEquals(3, turns.size());
            engine.setTestAccountValidation(false);
            Files.write(activeAccount, "test-account".getBytes(StandardCharsets.UTF_8));

            JSONObject oldAccount = destination(engine);
            Files.write(activeAccount, "another-account".getBytes(StandardCharsets.UTF_8));
            assertThrows(ExecutionException.class, () ->
                assistantSend(engine, oldAccount, UUID.randomUUID().toString(), "Wrong account"));
            assertThrows(ExecutionException.class, () -> destination(engine, conversation));
            assertEquals(3, turns.size());
            assertEquals("", destination(engine).getString("threadId"));

            handle(engine, "chat.resume", obj("id", oldAccount.getString("threadId")));
            handle(engine, "chat.send", obj("text", "Using a different account"));
            notification(engine, "turn/completed", complete("thread-1", "turn-4"));
            Files.write(activeAccount, "test-account".getBytes(StandardCharsets.UTF_8));
            assertThrows(ExecutionException.class, () -> destination(engine, conversation));
            assertEquals("", destination(engine).getString("threadId"));
        } finally {
            engine.unobserve(observer);
            engine.io.shutdownNow();
        }
    }

    @Test public void voiceContinuesAnOldConversationWithCurrentAndroidTools() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Engine engine = new Engine(app);
        Files.write(app.getFilesDir().toPath().resolve("account-profiles/active"), "test-account".getBytes(StandardCharsets.UTF_8));
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        List<JSONObject> threads = new ArrayList<>();
        List<JSONObject> turns = new ArrayList<>();
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> {
                threads.add(args);
                String id = switch (threads.size()) {
                    case 2 -> "thread-1";
                    case 3 -> "";
                    default -> "thread-" + threads.size();
                };
                yield obj("thread", obj("id", id));
            }
            case "thread/resume" -> obj();
            case "turn/start" -> {
                turns.add(args);
                yield turns.size() == 2 ? obj("turn", obj()) : obj("turn", obj("id", "turn-" + turns.size()));
            }
            default -> throw new AssertionError(method);
        });
        try {
            handle(engine, "chat.send", obj("text", "Remember that my fixture is named Finch"));
            notification(engine, "turn/completed", complete("thread-1", "turn-1"));
            JSONObject original = ReflectionHelpers.getField(engine, "active");
            original.put("phoneToolsVersion", 0);
            String originalId = original.getString("id");
            String originalHistory = original.getJSONArray("messages").toString();
            JSONObject oldDestination = destination(engine);
            assertEquals(originalId, oldDestination.getString("threadId"));
            assertEquals(1, threads.size());

            for (int expectedStarts = 2; expectedStarts <= 4; expectedStarts++) {
                assertThrows(ExecutionException.class, () ->
                    assistantSend(engine, oldDestination, UUID.randomUUID().toString(), "Open Finch"));
                assertEquals(expectedStarts, threads.size());
                assertEquals(expectedStarts < 4 ? 1 : 2, turns.size());
            }
            assertEquals(originalId, destination(engine).getString("threadId"));
            JSONArray saved = ReflectionHelpers.getField(engine, "sessions");
            assertEquals(1, saved.length());

            var upgraded = Engine.AssistantConversation.from(
                assistantSend(engine, oldDestination, UUID.randomUUID().toString(), "Open Finch"));
            assertNotEquals(originalId, upgraded.threadId());
            assertEquals("thread-5", turns.get(2).getString("threadId"));
            String toolCatalog = threads.get(4).getJSONArray("dynamicTools").toString();
            assertTrue(toolCatalog.contains("\"mobile_phone_action\""));
            assertTrue(toolCatalog.contains("\"mobile_phone_screen\""));
            assertTrue(turns.get(2).getJSONArray("input").toString().contains("Remember that my fixture is named Finch"));
            assertEquals("thread-1", original.getString("codexThreadId"));
            assertEquals(originalHistory, original.getJSONArray("messages").toString());
            JSONObject copy = ReflectionHelpers.getField(engine, "active");
            assertEquals(originalId, copy.getJSONObject("forkedFrom").getString("sessionId"));
            assertEquals(PhoneToolCatalog.VERSION, copy.getInt("phoneToolsVersion"));
            assertEquals("Remember that my fixture is named Finch", copy.getJSONArray("messages").getJSONObject(0).getString("text"));

            notification(engine, "turn/completed", complete("thread-5", "turn-3"));
            assertEquals(upgraded.threadId(), destination(engine).getString("threadId"));
            var next = Engine.AssistantConversation.from(
                assistantSend(engine, destination(engine, upgraded), UUID.randomUUID().toString(), "Close it"));
            assertEquals(upgraded, next);
            assertEquals(5, threads.size());
            assertEquals("thread-5", turns.get(3).getString("threadId"));
            assertFalse(turns.get(3).getJSONArray("input").toString().contains("Remember that my fixture is named Finch"));
        } finally {
            engine.io.shutdownNow();
        }
    }

    @Test public void nativeStopRevokesQueuedActionsAndInterruptsOnlyTheAcceptedVoiceRequest() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Engine engine = new Engine(app);
        Files.write(app.getFilesDir().toPath().resolve("account-profiles/active"), "test-account".getBytes(StandardCharsets.UTF_8));
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        List<JSONObject> interrupts = new ArrayList<>();
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", "remote-voice"));
            case "turn/start" -> obj("turn", obj("id", "turn-voice"));
            case "turn/steer" -> obj();
            case "turn/interrupt" -> { interrupts.add(args); yield obj(); }
            default -> throw new AssertionError(method);
        });
        var release = new CountDownLatch(1);
        try (var connection = new RpcClient(InputStream.nullInputStream(), OutputStream.nullOutputStream(), null)) {
            ReflectionHelpers.setField(engine, "rpc", connection);
            String previous = UUID.randomUUID().toString(), current = UUID.randomUUID().toString();
            assistantSend(engine, destination(engine), previous, "Open Settings");
            assistantSend(engine, destination(engine), current, "Open the network page");
            assertFalse(engine.isForegroundAssistant(previous));
            assertTrue(engine.isForegroundAssistant(current));
            handle(engine, "chat.new", obj());
            assertFalse(engine.isForegroundAssistant(current));
            Object assistant = ReflectionHelpers.getField(engine, "assistantTurn");
            Object phoneTurn = ReflectionHelpers.getField(assistant, "phoneTurn");
            var open = Engine.class.getDeclaredMethod("phoneTurnOpen", phoneTurn.getClass());
            open.setAccessible(true);
            assertEquals(true, open.invoke(engine, phoneTurn));

            var blocked = new CountDownLatch(1);
            engine.io.submit(() -> { blocked.countDown(); return release.await(5, TimeUnit.SECONDS); });
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            assertFalse(stopAssistant(engine, previous).get(5, TimeUnit.SECONDS).getBoolean("ok"));
            assertEquals(true, open.invoke(engine, phoneTurn));
            var stopped = stopAssistant(engine, current);
            var duplicate = stopAssistant(engine, current);
            assertFalse(stopped.isDone());
            assertEquals(false, open.invoke(engine, phoneTurn));
            assertTrue(interrupts.isEmpty());
            release.countDown();

            assertTrue(stopped.get(5, TimeUnit.SECONDS).getBoolean("ok"));
            assertTrue(duplicate.get(5, TimeUnit.SECONDS).getBoolean("ok"));
            assertEquals(1, interrupts.size());
            assertEquals("remote-voice", interrupts.get(0).getString("threadId"));
            assertEquals("turn-voice", interrupts.get(0).getString("turnId"));
            notification(engine, "turn/completed", obj("threadId", "remote-voice", "turn", obj("id", "turn-voice", "status", "interrupted")));
            assertFalse(stopAssistant(engine, current).get(5, TimeUnit.SECONDS).getBoolean("ok"));
        } finally { release.countDown(); engine.io.shutdownNow(); }
    }

    private static CompletableFuture<JSONObject> stopAssistant(Engine engine, String request) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.stopAssistant(request, receive(result));
        return result;
    }

    private static JSONObject message(String thread, String turn, String id, String phase, String text) {
        return obj("threadId", thread, "turnId", turn,
            "item", obj("id", id, "type", "agentMessage", "phase", phase, "text", text));
    }

    private static JSONObject complete(String thread, String turn) {
        return obj("threadId", thread, "turn", obj("id", turn, "status", "completed"));
    }

    private static Engine.Reply receive(CompletableFuture<JSONObject> result) {
        return (value, error) -> {
            if (error == null) result.complete(value);
            else result.completeExceptionally(error);
        };
    }

    private static JSONObject destination(Engine engine) throws Exception {
        return destination(engine, null);
    }

    private static JSONObject destination(Engine engine, Engine.AssistantConversation conversation) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.assistantDestination(conversation, receive(result));
        return result.get(5, TimeUnit.SECONDS).put("assistantFollowUp", conversation != null);
    }

    private static JSONObject assistantSend(Engine engine, JSONObject destination, String request, String text) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.sendFromAssistant(obj("requestId", request, "text", text, "expectedThreadId", destination.getString("threadId"),
            "workspaceKey", destination.getJSONObject("workspace").getString("key"), "expectedTurnId", destination.getString("turnId"),
            "assistantAccountKey", destination.getString("assistantAccountKey"),
            "assistantFollowUp", destination.getBoolean("assistantFollowUp")), id -> false, receive(result));
        return result.get(5, TimeUnit.SECONDS);
    }

    private static void handle(Engine engine, String action, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, receive(result));
        result.get(5, TimeUnit.SECONDS);
    }

    private static void notification(Engine engine, String method, JSONObject params) throws Exception {
        engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "onNotification", from(String.class, method), from(JSONObject.class, params));
        }).get(5, TimeUnit.SECONDS);
    }
}
