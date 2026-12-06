package dev.mobilecodex.app;

import android.Manifest;
import android.app.Application;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class SongRecognitionTest {
    private static final String TOKEN = "fixture-secret";
    private static final String IDENTIFIED = "{\"status\":\"success\",\"result\":{\"artist\":\"Artista\",\"title\":\"Canción\",\"album\":\"Álbum\",\"unexpected\":\"untrusted\"}}";

    @Test public void waveformContainsOnlySelectedLittleEndianPcmSamples() {
        byte[] data = SongRecognition.wav(new short[]{0x1234, -2, 15}, 2);
        ByteBuffer wav = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(48, data.length);
        assertEquals("RIFF", new String(data, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(40, wav.getInt(4));
        assertEquals("WAVEfmt ", new String(data, 8, 8, StandardCharsets.US_ASCII));
        assertEquals(1, wav.getShort(20));
        assertEquals(1, wav.getShort(22));
        assertEquals(44_100, wav.getInt(24));
        assertEquals(88_200, wav.getInt(28));
        assertEquals(2, wav.getShort(32));
        assertEquals(16, wav.getShort(34));
        assertEquals("data", new String(data, 36, 4, StandardCharsets.US_ASCII));
        assertEquals(4, wav.getInt(40));
        assertEquals(0x1234, wav.getShort(44));
        assertEquals(-2, wav.getShort(46));
    }

    @Test public void missingMicrophonePermissionStopsBeforeCapture() {
        Application context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        IOException failure = assertThrows(IOException.class, () -> SongRecognition.recognize(context, TOKEN, () -> false));
        assertTrue(failure.getMessage().contains("Microphone permission"));
    }

    @Test public void multipartUploadsOneWavAndReturnsOnlySongMetadata() throws Exception {
        FakeAudD fixture = new FakeAudD(200, IDENTIFIED);
        byte[] wav = SongRecognition.wav(new short[]{1, -1}, 2);
        JSONObject song = SongRecognition.recognizeClip(fixture, wav, TOKEN, () -> false);
        assertEquals("identified", song.getString("status"));
        assertEquals("Artista", song.getString("artist"));
        assertEquals("Canción", song.getString("title"));
        assertEquals("Álbum", song.getString("album"));
        assertFalse(song.has("unexpected"));
        assertEquals(8_000, fixture.getConnectTimeout());
        assertEquals(12_000, fixture.getReadTimeout());
        assertEquals("POST", fixture.getRequestMethod());
        assertFalse(fixture.getInstanceFollowRedirects());
        assertEquals(1, fixture.requests);
        assertTrue(fixture.disconnected);
        String boundary = fixture.getRequestProperty("Content-Type").split("boundary=")[1];
        byte[] request = fixture.written.toByteArray();
        String body = new String(request, StandardCharsets.ISO_8859_1);
        int sampleStart = body.indexOf("\r\n\r\n", body.indexOf("Content-Type: audio/wav")) + 4;
        assertTrue(body.startsWith("--" + boundary + "\r\nContent-Disposition: form-data; name=\"api_token\"\r\n\r\n" + TOKEN + "\r\n"));
        assertTrue(body.contains("name=\"file\"; filename=\"clip.wav\""));
        assertArrayEquals(wav, java.util.Arrays.copyOfRange(request, sampleStart, sampleStart + wav.length));
        assertTrue(body.endsWith("\r\n--" + boundary + "--\r\n"));
    }

    @Test public void noMatchIsDistinctFromServiceErrorAndMalformedSuccess() throws Exception {
        assertEquals("no_match", SongRecognition.parseResponse("{\"status\":\"success\",\"result\":null}").getString("status"));
        assertEquals("no_match", SongRecognition.parseResponse("{\"status\":\"success\",\"result\":[]}").getString("status"));
        assertThrows(IOException.class, () -> SongRecognition.parseResponse("{\"status\":\"success\"}"));
        assertThrows(IOException.class, () -> SongRecognition.parseResponse("{\"status\":\"success\",\"result\":{\"title\":true}}"));
        IOException failure = assertThrows(IOException.class, () -> SongRecognition.parseResponse(
            "{\"status\":\"error\",\"error\":{\"error_code\":900,\"error_message\":\"" + TOKEN + "\"}}"));
        assertTrue(failure.getMessage().contains("AudD token"));
        assertFalse(failure.getMessage().contains(TOKEN));
        assertNull(failure.getCause());
    }

    @Test public void rejectedRedirectUnauthorizedHostAndOversizedResponseDoNotLeakData() throws Exception {
        FakeAudD redirect = new FakeAudD(307, TOKEN);
        FakeAudD wrongHost = new FakeAudD(200, IDENTIFIED, "https://example.test/");
        FakeAudD oversized = new FakeAudD(200, "a".repeat(64 * 1024 + 1));
        for (FakeAudD fixture : new FakeAudD[]{redirect, wrongHost, oversized}) {
            IOException failure = assertThrows(IOException.class, () -> SongRecognition.recognizeClip(fixture, new byte[0], TOKEN, () -> false));
            assertFalse(failure.getMessage().contains(TOKEN));
        }
        assertEquals(1, redirect.requests);
        assertEquals(0, redirect.responseReads);
        assertEquals(0, wrongHost.written.size());
        assertTrue(oversized.disconnected);

        FakeAudD unused = new FakeAudD(200, IDENTIFIED);
        assertThrows(IOException.class, () -> SongRecognition.recognizeClip(unused, new byte[1_000_000], TOKEN, () -> false));
        assertThrows(IOException.class, () -> SongRecognition.recognizeClip(unused, new byte[0], "token\r\ninjection", () -> false));
        assertEquals(0, unused.requests);
        assertEquals(0, unused.written.size());
    }

    @Test public void cancellationBeforeRequestSkipsUploadAndCancellationDuringWriteDisconnects() throws Exception {
        FakeAudD unused = new FakeAudD(200, IDENTIFIED);
        assertThrows(IOException.class, () -> SongRecognition.recognizeClip(unused, new byte[0], TOKEN, () -> true));
        assertEquals(0, unused.written.size());

        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch disconnectSignal = new CountDownLatch(1);
        FakeAudD blocked = new FakeAudD(200, IDENTIFIED) {
            @Override public void disconnect() {
                super.disconnect();
                disconnectSignal.countDown();
            }
            @Override public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override public void write(int value) throws IOException {
                        assertEquals(1, disconnectSignal.getCount());
                        cancelled.set(true);
                        try {
                            if (!disconnectSignal.await(3, TimeUnit.SECONDS)) throw new AssertionError("Cancellation did not close the connection");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IOException(TOKEN);
                    }
                };
            }
        };
        IOException failure = assertThrows(IOException.class, () -> SongRecognition.recognizeClip(blocked, new byte[0], TOKEN, cancelled::get));
        assertEquals("Song recognition was cancelled.", failure.getMessage());
        assertEquals(0, blocked.requests);
    }

    private static class FakeAudD extends HttpsURLConnection {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final int status;
        final String body;
        int requests, responseReads;
        volatile boolean disconnected;

        FakeAudD(int status, String body) throws Exception { this(status, body, "https://api.audd.io/"); }
        FakeAudD(int status, String body, String endpoint) throws Exception {
            super(new URL(endpoint));
            this.status = status;
            this.body = body;
        }
        @Override public OutputStream getOutputStream() { return written; }
        @Override public int getResponseCode() { requests++; return status; }
        @Override public InputStream getInputStream() {
            responseReads++;
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() { }
        @Override public String getCipherSuite() { return "fixture"; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
    }
}
