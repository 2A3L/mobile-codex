package dev.mobilecodex.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;

import androidx.annotation.MainThread;
import java.util.function.BooleanSupplier;

/** Reads assistant replies with the system speech engine. Owned by the assistant panel. */
@MainThread
final class AssistantSpeech implements AutoCloseable {
    private final Context context;
    private final BooleanSupplier canSpeak;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech engine;
    private String pending = "";
    private boolean ready;
    private boolean closed;

    AssistantSpeech(Context context, BooleanSupplier canSpeak) {
        this.context = context.getApplicationContext();
        this.canSpeak = canSpeak;
    }

    void speak(String reply) {
        if (closed) return;
        String spoken = reply.replaceAll("!?\\[([^\\[\\]\\r\\n]+)\\]\\([^()\\r\\n]*\\)", "$1")
            .replaceAll("(?m)^[\\t ]*[`]{3}[^\\r\\n]*", "")
            .replaceAll("(?m)^[\\t ]*(?:#{1,6}|>|[-*])[\\t ]+", "")
            .replace("**", "").replace("__", "").replace("`", "").strip();
        if (spoken.isEmpty()) return;
        int limit = TextToSpeech.getMaxSpeechInputLength();
        if (spoken.length() > limit) {
            int end = Character.isHighSurrogate(spoken.charAt(limit - 1)) ? limit - 1 : limit;
            spoken = spoken.substring(0, end).stripTrailing();
        }
        pending = spoken;
        if (engine == null) {
            // Some engines call back from the constructor before the field is assigned.
            engine = new TextToSpeech(context, result -> main.post(() -> initialized(result)));
        } else if (ready) {
            playPending();
        }
    }

    private void initialized(int result) {
        if (engine == null) return;
        if (result != TextToSpeech.SUCCESS) {
            engine.shutdown();
            engine = null;
            pending = "";
            return;
        }
        engine.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build());
        engine.setLanguage(context.getResources().getConfiguration().getLocales().get(0));
        ready = true;
        playPending();
    }

    private void playPending() {
        if (pending.isEmpty()) return;
        String spoken = pending;
        pending = "";
        if (!canSpeak.getAsBoolean()) return;
        engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "assistant-reply");
    }

    void stop() {
        pending = "";
        if (ready) engine.stop();
    }

    @Override public void close() {
        stop();
        closed = true;
        ready = false;
        if (engine != null) {
            engine.shutdown();
            engine = null;
        }
    }
}
