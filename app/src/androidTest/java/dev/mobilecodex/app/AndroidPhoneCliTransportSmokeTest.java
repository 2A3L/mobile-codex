package dev.mobilecodex.app;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import dev.mobilecodex.app.core.RpcClient;
import dev.mobilecodex.app.core.ToolCatalog;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class AndroidPhoneCliTransportSmokeTest {
    @Test public void bundledAppServerCommandExecRunsPackagedPythonAndRevokesFixtureToken() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File isolatedHome = new File(context.getCacheDir(), "androidctl-smoke-" + System.nanoTime());
        assertTrue(isolatedHome.mkdir());
        File nativeDir = new File(context.getApplicationInfo().nativeLibraryDir);
        File codex = new File(nativeDir, "libcodex.so");
        ProcessBuilder builder = new ProcessBuilder(codex.getAbsolutePath(), "app-server", "--listen", "stdio://")
            .directory(isolatedHome);
        new DevTools(context).configure(builder, isolatedHome, isolatedHome);
        builder.environment().put("CODEX_SELF_EXE", codex.getAbsolutePath());
        builder.redirectError(new File("/dev/null"));

        String token = UUID.randomUUID().toString();
        AtomicReference<String> current = new AtomicReference<>(token);
        AtomicInteger dispatched = new AtomicInteger();
        try (AndroidPhoneCli bridge = new AndroidPhoneCli(context, (session, tool, args, deadline) -> {
            if (!session.equals(current.get())) throw new IOException("Fixture control expired.");
            assertEquals("mobile_phone_screen", tool);
            assertFalse(args.getBoolean("screenshot"));
            dispatched.incrementAndGet();
            return ToolCatalog.result(true, obj("screenMarker", "Árbol de prueba").toString());
        })) {
            Process process = builder.start();
            try (RpcClient rpc = new RpcClient(process.getInputStream(), process.getOutputStream(), new RpcClient.Listener() {
                @Override public void notification(String method, JSONObject params) {}
                @Override public void request(Object id, String method, JSONObject params) {}
                @Override public void disconnected(Throwable error) {}
            })) {
                rpc.start();
                rpc.request("initialize", obj("clientInfo", obj("name", "mobile_codex_test",
                    "title", "Mobile Codex Transport Smoke", "version", "1"),
                    "capabilities", obj("experimentalApi", true))).get(30, TimeUnit.SECONDS);
                rpc.notify("initialized", obj());

                JSONArray command = bridge.connection(token).getJSONArray("argv").put("screen");
                JSONObject params = obj("command", command, "cwd", isolatedHome.getAbsolutePath(),
                    "sandboxPolicy", obj("type", "workspaceWrite"), "timeoutMs", 20_000);
                JSONObject allowed = rpc.request("command/exec", params).get(25, TimeUnit.SECONDS);
                assertEquals(allowed.optString("stderr"), 0, allowed.getInt("exitCode"));
                assertEquals("Árbol de prueba", new JSONObject(allowed.getString("stdout")).getString("screenMarker"));
                assertEquals(1, dispatched.get());

                current.set(UUID.randomUUID().toString());
                JSONObject revoked = rpc.request("command/exec", params).get(25, TimeUnit.SECONDS);
                assertEquals(1, revoked.getInt("exitCode"));
                assertEquals("", revoked.getString("stdout"));
                assertEquals("Fixture control expired.", new JSONObject(revoked.getString("stderr")).getString("error"));
                assertEquals(1, dispatched.get());
            } finally { process.destroyForcibly(); }
        }
    }
}
