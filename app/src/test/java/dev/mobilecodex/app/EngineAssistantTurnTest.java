package dev.mobilecodex.app;

import android.app.Application;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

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
        List<JSONObject> turns = new ArrayList<>();
        List<String> started = new ArrayList<>();
        engine.setTestTransport((method, args) -> switch (method) {
            case "thread/start" -> {
                String remote = "thread-" + (started.size() + 1);
                started.add(remote);
                yield obj("thread", obj("id", remote));
            }
            case "thread/resume" -> obj();
            case "turn/start" -> {
                turns.add(args);
                yield obj("turn", obj("id", "turn-" + turns.size()));
            }
            default -> throw new AssertionError(method);
        });
        Engine.Ui observer = new Engine.Ui() {
            @Override public void event(String name, JSONObject data) {
                if (name.equals("assistant.reply")) replies.add(data);
            }
            @Override public void approval(Engine.Approval approval) {}
        };
        engine.observe(observer);
        try {
            JSONObject destination = destination(engine);
            String request = UUID.randomUUID().toString();
            assistantSend(engine, destination, request, "Display hello");
            var voiceInput = turns.get(0).getJSONArray("input");
            assertTrue(voiceInput.getJSONObject(0).getString("text").contains("shown in a visible card"));
            assertEquals("Display hello", voiceInput.getJSONObject(voiceInput.length() - 1).getString("text"));

            notification(engine, "item/completed", message("thread-1", "turn-1", "comment", "commentary", "Starting"));
            notification(engine, "item/completed", message("thread-1", "turn-other", "wrong", "final_answer", "Wrong turn"));
            notification(engine, "turn/completed", complete("another-thread", "turn-1"));
            assertTrue(replies.isEmpty());
            notification(engine, "item/completed", message("thread-1", "turn-1", "answer", "final_answer", "hello"));
            notification(engine, "turn/completed", complete("thread-1", "turn-1"));
            notification(engine, "turn/completed", complete("thread-1", "turn-1"));
            assertEquals(1, replies.size());
            assertEquals(request, replies.get(0).getString("requestId"));
            assertEquals("hello", replies.get(0).getString("text"));

            handle(engine, "chat.new", obj());
            handle(engine, "chat.send", obj("text", "Normal chat"));
            assertEquals(1, turns.get(1).getJSONArray("input").length());
            assertThrows(ExecutionException.class, () -> destination(engine));
            notification(engine, "turn/completed", complete("thread-2", "turn-2"));

            assistantSend(engine, destination(engine), UUID.randomUUID().toString(), "Make it bigger");
            assertEquals(List.of("thread-1", "thread-2"), started);
            assertEquals("thread-1", turns.get(2).getString("threadId"));
            notification(engine, "turn/completed", complete("thread-1", "turn-3"));

            JSONObject oldAccount = destination(engine);
            Files.write(activeAccount, "another-account".getBytes(StandardCharsets.UTF_8));
            assertThrows(ExecutionException.class, () ->
                assistantSend(engine, oldAccount, UUID.randomUUID().toString(), "Wrong account"));
            assertEquals(3, turns.size());
            assertEquals("", destination(engine).getString("threadId"));

            handle(engine, "chat.resume", obj("id", oldAccount.getString("threadId")));
            handle(engine, "chat.send", obj("text", "Using a different account"));
            notification(engine, "turn/completed", complete("thread-1", "turn-4"));
            Files.write(activeAccount, "test-account".getBytes(StandardCharsets.UTF_8));
            assertEquals("", destination(engine).getString("threadId"));
        } finally {
            engine.unobserve(observer);
            engine.io.shutdownNow();
        }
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
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.assistantDestination(receive(result));
        return result.get(5, TimeUnit.SECONDS);
    }

    private static void assistantSend(Engine engine, JSONObject destination, String request, String text) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.sendFromAssistant(obj("requestId", request, "text", text, "expectedThreadId", destination.getString("threadId"),
            "workspaceKey", destination.getJSONObject("workspace").getString("key"), "expectedTurnId", destination.getString("turnId"),
            "assistantAccountKey", destination.getString("assistantAccountKey")), id -> false, receive(result));
        result.get(5, TimeUnit.SECONDS);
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
