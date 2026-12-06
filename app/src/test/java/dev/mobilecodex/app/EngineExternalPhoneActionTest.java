package dev.mobilecodex.app;

import android.app.Application;
import android.os.PowerManager;
import dev.mobilecodex.app.core.RpcClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class EngineExternalPhoneActionTest {
    private static final String SEND = "mobile_phone_send_email";
    private static final String RECOGNIZE = "mobile_phone_recognize_music";

    private final LinkedBlockingQueue<Engine.Approval> prompts = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<JSONObject> replies = new LinkedBlockingQueue<>();
    private final AtomicBoolean foreground = new AtomicBoolean(true);
    private final AtomicInteger started = new AtomicInteger();
    private final Engine.Ui user = new Engine.Ui() {
        @Override public void event(String name, JSONObject data) { }
        @Override public void approval(Engine.Approval approval) { prompts.add(approval); }
        @Override public boolean availableForPhoneAction(boolean microphone) { return foreground.get(); }
    };
    private Application app;
    private Engine engine;
    private RpcClient rpc;
    private Method request;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        engine = new Engine(app);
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
        request = Engine.class.getDeclaredMethod("onRequest", Object.class, String.class, JSONObject.class);
        request.setAccessible(true);
        engine.attach(user);
        onIo(() -> {
            JSONObject session = obj("id", "local", "codexThreadId", "remote", "workspaceKey", "", "messages", array());
            field("rpc").set(engine, rpc);
            field("sessions").set(engine, array(session));
            field("active").set(engine, session);
            field("threadId").set(engine, "local");
            field("permissionMode").set(engine, "workspace-write");
            field("approvalMode").set(engine, "allow-all");
            turns().put("local", "turn");
            engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
                "Confirm fixture", "Synthetic content", "Confirm", tool, tool.equals(RECOGNIZE), cancelled -> {
                    assertFalse("approved action must still belong to a live turn", cancelled.getAsBoolean());
                    started.incrementAndGet();
                    return obj("status", "accepted");
                }));
            return null;
        });
    }

    @After public void tearDown() throws Exception {
        if (engine == null) return;
        engine.cancelExternalPhoneAction(null);
        rpc.close();
        ((ScheduledExecutorService) field("approvalTimer").get(engine)).shutdownNow();
        engine.io.shutdownNow();
    }

    @Test public void approvalExecutesOnceAndCannotBeTappedByTheModel() throws Exception {
        tool(1, SEND);
        Engine.Approval approval = nextApproval();
        assertEquals(0, started.get());
        assertTrue(replies.isEmpty());

        tool(2, "mobile_phone_screen");
        assertBlocked(2);
        tool(3, "mobile_phone_action");
        assertBlocked(3);
        assertFalse(approval.decision.isDone());
        assertEquals(0, started.get());

        assertTrue(approval.decision.complete(true));
        assertFalse(approval.decision.complete(true));
        assertTrue(reply(1).getBoolean("success"));
        assertEquals(1, started.get());
        tool(4, SEND);
        assertFalse(reply(4).getBoolean("success"));
        assertTrue(prompts.isEmpty());
        assertEquals(1, started.get());
    }

    @Test public void denialAndObsoleteTurnCannotStartTheTransport() throws Exception {
        tool(1, SEND);
        nextApproval().decision.complete(false);
        assertFalse(reply(1).getBoolean("success"));

        onIo(() -> { turns().put("local", "second-turn"); return null; });
        tool(2, SEND, "second-turn");
        Engine.Approval stale = nextApproval();
        onIo(() -> { turns().put("local", "third-turn"); return null; });
        stale.decision.complete(true);
        assertFalse(reply(2).getBoolean("success"));
        assertEquals(0, started.get());
    }

    @Test public void pausingTheActivityInvalidatesItsPendingMicrophoneApproval() throws Exception {
        tool(1, RECOGNIZE);
        Engine.Approval approval = nextApproval();
        foreground.set(false);
        engine.externalPhoneUiPaused(user);
        assertFalse(approval.decision.complete(true));
        assertFalse(reply(1).getBoolean("success"));
        assertEquals(0, started.get());
    }

    @Test public void pausingWhileRecordingSignalsCancellationBeforeUpload() throws Exception {
        CountDownLatch captureStarted = new CountDownLatch(1);
        CountDownLatch captureCanFinish = new CountDownLatch(1);
        AtomicBoolean uploaded = new AtomicBoolean();
        onIo(() -> {
            engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
                "Recognize fixture", "Synthetic audio", "Record", tool, true, cancelled -> {
                    captureStarted.countDown();
                    if (!captureCanFinish.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                    if (cancelled.getAsBoolean()) throw new IOException("fixture capture cancelled");
                    uploaded.set(true);
                    return obj("status", "identified");
                }));
            return null;
        });
        tool(1, RECOGNIZE);
        nextApproval().decision.complete(true);
        try {
            assertTrue(captureStarted.await(5, TimeUnit.SECONDS));
            foreground.set(false);
            engine.externalPhoneUiPaused(user);
        } finally {
            captureCanFinish.countDown();
        }
        assertFalse(reply(1).getBoolean("success"));
        assertFalse(uploaded.get());
    }

    @Test public void aRecognitionResultArrivingAfterCancellationIsDiscarded() throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch returnResult = new CountDownLatch(1);
        onIo(() -> {
            engine.setTestExternalPhonePlanFactory((context, tool, args) -> new ExternalPhoneActions.Plan(
                "Recognize fixture", "Synthetic audio", "Record", tool, true, cancelled -> {
                    JSONObject identified = obj("status", "identified", "title", "Private fixture title");
                    ready.countDown();
                    if (!returnResult.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                    return identified;
                }));
            return null;
        });
        tool(1, RECOGNIZE);
        nextApproval().decision.complete(true);
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            engine.cancelExternalPhoneAction("local");
        } finally {
            returnResult.countDown();
        }
        JSONObject response = reply(1);
        assertFalse(response.getBoolean("success"));
        assertFalse(response.toString().contains("Private fixture title"));
    }

    private void assertBlocked(int id) throws Exception {
        JSONObject response = reply(id);
        assertFalse(response.getBoolean("success"));
        assertEquals(app.getString(R.string.phone_external_in_progress),
            response.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }

    private Engine.Approval nextApproval() throws Exception {
        Engine.Approval approval = prompts.poll(5, TimeUnit.SECONDS);
        assertNotNull(approval);
        return approval;
    }

    private JSONObject reply(int id) throws Exception {
        JSONObject packet = replies.poll(5, TimeUnit.SECONDS);
        assertNotNull(packet);
        assertEquals(id, packet.getInt("id"));
        return packet.getJSONObject("result");
    }

    private void tool(int id, String name) throws Exception { tool(id, name, "turn"); }

    private void tool(int id, String name, String turn) throws Exception {
        onIo(() -> request.invoke(engine, id, "item/tool/call",
            obj("threadId", "remote", "turnId", turn, "tool", name, "arguments", obj())));
    }

    private <T> T onIo(Callable<T> action) throws Exception {
        return engine.io.submit(action).get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> turns() throws Exception {
        return (Map<String, String>) field("runningTurns").get(engine);
    }

    private static Field field(String name) throws Exception {
        Field value = Engine.class.getDeclaredField(name);
        value.setAccessible(true);
        return value;
    }
}
