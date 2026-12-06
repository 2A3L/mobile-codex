package dev.mobilecodex.app;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import dev.mobilecodex.app.core.PhoneControlGate;
import dev.mobilecodex.app.core.RpcClient;
import dev.mobilecodex.app.core.Texts;
import dev.mobilecodex.app.core.Utf8Files;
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
        assertTrue(reply(1).getBoolean("success"));
        assertEquals(1, started.get());
        idleMain();
        assertTrue(prompt.get().isFinishing());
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
        assertFalse(reply(1).getBoolean("success"));
        assertFalse(uploaded.get());
        idleMain();
        assertTrue(prompt.get().isFinishing());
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
        assertFalse(reply(1).getBoolean("success"));
        assertEquals("keep these bytes", Utf8Files.read(disposable.toPath()));

        idleMain();
        prompt.pause().stop().destroy();
        prompt = null;
        Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        tool(2, DELETE, obj("path", disposable.getName())).get(5, TimeUnit.SECONDS);
        openPrompt();
        assertTrue(findText(dev.mobilecodex.app.core.Texts.t("적용")).performClick());
        assertTrue(reply(2).getBoolean("success"));
        assertFalse(disposable.exists());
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
            assertFalse(reply(1).getBoolean("success"));
        } finally {
            service.destroy();
        }
    }

    private Future<?> tool(int id, String name, JSONObject arguments) {
        return engine.io.submit(() -> {
            ReflectionHelpers.callInstanceMethod(engine, "onRequest", from(Object.class, id),
                from(String.class, "item/tool/call"), from(JSONObject.class,
                    obj("threadId", REMOTE, "turnId", TURN, "tool", name, "arguments", arguments)));
        });
    }

    private void openPrompt() {
        idleMain();
        Intent intent = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(intent);
        assertEquals(AssistantActionActivity.class.getName(), intent.getComponent().getClassName());
        prompt = Robolectric.buildActivity(AssistantActionActivity.class, intent).setup().windowFocusChanged(true);
        assertTrue(prompt.get().available(false));
    }

    private TextView findText(String label) {
        ArrayList<View> matching = new ArrayList<>();
        prompt.get().getWindow().getDecorView().findViewsWithText(matching, label, View.FIND_VIEWS_WITH_TEXT);
        return matching.stream().filter(TextView.class::isInstance).map(TextView.class::cast)
            .filter(view -> label.contentEquals(view.getText())).findFirst().orElseThrow();
    }

    private JSONObject reply(int id) throws Exception {
        JSONObject packet = replies.poll(5, TimeUnit.SECONDS);
        assertNotNull(packet);
        assertEquals(id, packet.getInt("id"));
        return packet.getJSONObject("result");
    }

    private static void idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
