package dev.mobilecodex.app;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSpeechRecognizer;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import dev.mobilecodex.app.core.Texts;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
        ReflectionHelpers.setField(engine, "account", obj("type", "chatgpt"));
        ReflectionHelpers.setField(engine, "autoRestorePaused", true);
        engine.setTestTransport((method, params) -> switch (method) {
            case "thread/start" -> obj("thread", obj("id", "assistant-thread"));
            case "turn/start" -> {
                var input = params.getJSONArray("input");
                turns.add(input.getJSONObject(input.length() - 1).getString("text"));
                yield obj("turn", obj("id", "assistant-turn"));
            }
            default -> throw new AssertionError(method);
        });
        ResolveInfo speechService = new ResolveInfo();
        speechService.serviceInfo = new ServiceInfo();
        speechService.serviceInfo.packageName = "test.speech";
        speechService.serviceInfo.name = "Speech";
        Shadows.shadowOf(app.getPackageManager()).addResolveInfoForIntent(new Intent(RecognitionService.SERVICE_INTERFACE), speechService);
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO);

        var activity = Robolectric.buildActivity(AssistantEntryActivity.class, new Intent(Intent.ACTION_ASSIST)).setup();
        try {
            activity.windowFocusChanged(true);
            engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            var speech = Shadows.shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            speech.triggerOnReadyForSpeech(new Bundle());
            Bundle words = new Bundle();
            words.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(List.of("Open settings")));
            speech.triggerOnPartialResults(words);
            assertTrue(turns.isEmpty());
            speech.triggerOnResults(words);
            assertTrue(activity.get().isFinishing());
            assertTrue(turns.isEmpty());

            activity.pause().stop();
            engine.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("Open settings"), turns);
        } finally {
            activity.destroy();
            engine.io.shutdownNow();
        }
    }
}
