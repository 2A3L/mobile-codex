package dev.mobilecodex.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import androidx.annotation.RequiresPermission;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

final class SongRecognition {
    private static final String ENDPOINT = "https://api.audd.io/";
    private static final int SAMPLE_RATE = 44_100;
    private static final int MAX_SAMPLES = 8 * SAMPLE_RATE;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;

    private SongRecognition() {}

    static JSONObject recognize(Context context, String token, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        requireToken(token);
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw new IOException("Microphone permission is required to recognize ambient music.");
        short[] samples = new short[MAX_SAMPLES];
        byte[] clip = null;
        try {
            int count = record(samples, cancelled);
            checkCancelled(cancelled);
            clip = wav(samples, count);
            HttpsURLConnection connection = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
            return recognizeClip(connection, clip, token, cancelled);
        } finally {
            Arrays.fill(samples, (short) 0);
            if (clip != null) Arrays.fill(clip, (byte) 0);
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private static int record(short[] samples, BooleanSupplier cancelled) throws IOException {
        int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("The microphone could not be opened for song recognition.");
        AudioRecord recorder = null;
        int count = 0;
        try {
            recorder = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(minimum, SAMPLE_RATE * 2 / 5)).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IOException("The microphone could not be opened for song recognition.");
            checkCancelled(cancelled);
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IOException("The microphone is unavailable for song recognition.");
            while (count < samples.length && SystemClock.elapsedRealtime() < deadline) {
                checkCancelled(cancelled);
                int read = recorder.read(samples, count, Math.min(2048, samples.length - count), AudioRecord.READ_NON_BLOCKING);
                if (read < 0) throw new IOException("The microphone stopped recording.");
                if (read == 0) Thread.sleep(15);
                else count += read;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Song recognition was cancelled.");
        } catch (SecurityException | IllegalStateException | IllegalArgumentException unavailable) {
            throw new IOException("The microphone is unavailable for song recognition.");
        } finally {
            if (recorder != null) {
                try { if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop(); }
                catch (IllegalStateException ignored) { }
                recorder.release();
            }
        }
        checkCancelled(cancelled);
        if (count >= 3 * SAMPLE_RATE) {
            for (int i = 0; i < count; i++) if (samples[i] != 0) return count;
        }
        throw new IOException("The microphone did not capture enough audio to identify a song.");
    }

    static byte[] wav(short[] samples, int count) {
        if (count < 0 || count > samples.length || count > MAX_SAMPLES)
            throw new IllegalArgumentException("Invalid audio length");
        int dataBytes = count * Short.BYTES;
        ByteBuffer wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.put(ascii("RIFF")).putInt(36 + dataBytes).put(ascii("WAVEfmt ")).putInt(16);
        wav.putShort((short) 1).putShort((short) 1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * Short.BYTES);
        wav.putShort((short) Short.BYTES).putShort((short) 16).put(ascii("data")).putInt(dataBytes);
        for (int i = 0; i < count; i++) wav.putShort(samples[i]);
        return wav.array();
    }

    static JSONObject recognizeClip(HttpsURLConnection connection, byte[] wav, String token, BooleanSupplier cancelled) throws IOException {
        requireToken(token);
        checkCancelled(cancelled);
        if (!ENDPOINT.equals(connection.getURL().toExternalForm())) throw new IOException("Invalid AudD endpoint.");
        if (wav.length > 44 + MAX_SAMPLES * Short.BYTES) throw new IOException("The recording is too long for song recognition.");
        String boundary = "MobileCodex-" + UUID.randomUUID();
        byte[] tokenHeader = ascii("--" + boundary + "\r\nContent-Disposition: form-data; name=\"api_token\"\r\n\r\n");
        byte[] tokenBytes = ascii(token);
        byte[] audioHeader = ascii("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.wav\""
            + "\r\nContent-Type: audio/wav\r\n\r\n");
        byte[] end = ascii("\r\n--" + boundary + "--\r\n");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        Thread watchdog = new Thread(() -> disconnectWhenCancelled(connection, cancelled, deadline), "song-recognition-timeout");
        watchdog.setDaemon(true);
        int status;
        String body = "";
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(12_000);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "MobileCodex-SongRecognition/1");
            connection.setRequestProperty("Connection", "close");
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(tokenHeader.length + tokenBytes.length + audioHeader.length + wav.length + end.length);
            watchdog.start();
            checkCancelled(cancelled);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(tokenHeader);
                checkCancelled(cancelled);
                output.write(tokenBytes);
                output.write(audioHeader);
                for (int pos = 0; pos < wav.length; pos += 8192) {
                    checkCancelled(cancelled);
                    output.write(wav, pos, Math.min(8192, wav.length - pos));
                }
                checkCancelled(cancelled);
                output.write(end);
            }
            checkCancelled(cancelled);
            status = connection.getResponseCode();
            if (status == 200) body = readResponse(connection, cancelled);
        } catch (IOException | RuntimeException failure) {
            checkCancelled(cancelled);
            throw new IOException(expired(deadline) ? "The AudD request timed out." : "The AudD request could not be completed.");
        } finally {
            watchdog.interrupt();
            Arrays.fill(tokenBytes, (byte) 0);
            connection.disconnect();
        }
        checkCancelled(cancelled);
        if (expired(deadline)) throw new IOException("The AudD request timed out.");
        if (status == 401 || status == 403) throw new IOException("Check the AudD token in Mobile Codex settings.");
        if (status == 429) throw new IOException("AudD is limiting requests. Try again later.");
        if (status != 200) throw new IOException("AudD returned an unexpected response.");
        return parseResponse(body);
    }

    private static String readResponse(HttpsURLConnection connection, BooleanSupplier cancelled) throws IOException {
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] block = new byte[4096];
            for (;;) {
                checkCancelled(cancelled);
                int count = input.read(block);
                if (count < 0) return output.toString(StandardCharsets.UTF_8.name());
                if (output.size() + count > MAX_RESPONSE_BYTES) throw new IOException("Oversized response");
                output.write(block, 0, count);
            }
        }
    }

    private static void disconnectWhenCancelled(HttpsURLConnection connection, BooleanSupplier cancelled, long deadline) {
        try {
            while (!cancelled.getAsBoolean() && !expired(deadline)) Thread.sleep(100);
            connection.disconnect();
        } catch (InterruptedException finished) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // Disconnect can race with the request's cleanup.
        }
    }

    static JSONObject parseResponse(String body) throws IOException {
        try {
            JSONObject response = new JSONObject(body);
            if ("error".equals(response.optString("status"))) {
                JSONObject error = response.optJSONObject("error");
                int code = error == null ? -1 : error.optInt("error_code", -1);
                if (code == 900 || code == 901) throw new IOException("Check the AudD token in Mobile Codex settings.");
                throw new IOException("AudD could not recognize this recording.");
            }
            if ("success".equals(response.optString("status")) && response.has("result")) {
                Object result = response.get("result");
                if (result == JSONObject.NULL || (result instanceof JSONArray matches && matches.length() == 0))
                    return obj("status", "no_match");
                if (result instanceof JSONObject song) {
                    String title = metadata(song, "title"), artist = metadata(song, "artist"), album = metadata(song, "album");
                    if (!title.isEmpty() && !artist.isEmpty()) {
                        JSONObject identified = obj("status", "identified", "title", title, "artist", artist);
                        if (!album.isEmpty()) identified.put("album", album);
                        return identified;
                    }
                }
            }
        } catch (JSONException invalid) {
            throw new IOException("AudD returned an unexpected response.");
        }
        throw new IOException("AudD returned an unexpected response.");
    }

    private static String metadata(JSONObject song, String field) {
        if (!(song.opt(field) instanceof String value) || value.length() > 500) return "";
        return value.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
    }

    private static void requireToken(String token) throws IOException {
        if (token == null || token.isEmpty() || token.length() > 512 || token.chars().anyMatch(value -> value < 33 || value > 126))
            throw new IOException("Set a valid AudD token in Mobile Codex settings.");
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new IOException("Song recognition was cancelled.");
    }

    private static boolean expired(long deadline) { return System.nanoTime() - deadline >= 0; }
    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
}
