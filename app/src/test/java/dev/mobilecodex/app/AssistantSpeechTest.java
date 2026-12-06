package dev.mobilecodex.app;

import android.app.Application;
import android.os.Looper;
import android.speech.tts.TextToSpeech;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowTextToSpeech;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantSpeechTest {
    @Test public void speaksOnlyTheLatestReplyAfterTheEngineInitializes() {
        try (AssistantSpeech speech = new AssistantSpeech(RuntimeEnvironment.getApplication(), () -> true)) {
            speech.speak("Respuesta antigua.");
            speech.speak("## **Listo**\n- Abrí [Ajustes](https://example.test) y escribí `hola`.");
            ShadowTextToSpeech engine = initializeEngine();
            assertEquals("Listo\nAbrí Ajustes y escribí hola.", engine.getLastSpokenText());
            assertEquals(1, engine.getSpokenTextList().size());
            assertEquals(TextToSpeech.QUEUE_FLUSH, engine.getQueueMode());
            speech.stop();
            assertTrue(engine.isStopped());
        }
    }

    @Test public void newListeningCancelsAReplyThatIsStillInitializing() {
        try (AssistantSpeech speech = new AssistantSpeech(RuntimeEnvironment.getApplication(), () -> true)) {
            speech.speak("No debe entrar al micrófono.");
            speech.stop();
            ShadowTextToSpeech engine = initializeEngine();
            assertTrue(engine.getSpokenTextList().isEmpty());
        }
    }

    @Test public void boundsSpeechWithoutSplittingASupplementaryCharacter() {
        try (AssistantSpeech speech = new AssistantSpeech(RuntimeEnvironment.getApplication(), () -> true)) {
            String prefix = "a".repeat(TextToSpeech.getMaxSpeechInputLength() - 1);
            speech.speak(prefix + "😀");
            ShadowTextToSpeech engine = initializeEngine();
            assertEquals(prefix, engine.getLastSpokenText());
        }
    }

    private static ShadowTextToSpeech initializeEngine() {
        ShadowTextToSpeech engine = Shadows.shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance());
        engine.getOnInitListener().onInit(TextToSpeech.SUCCESS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return engine;
    }
}
