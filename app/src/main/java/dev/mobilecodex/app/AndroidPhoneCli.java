package dev.mobilecodex.app;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.os.SystemClock;
import android.util.JsonReader;
import android.util.JsonToken;
import dev.mobilecodex.app.core.PhoneToolCatalog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static dev.mobilecodex.app.core.Json.obj;

final class AndroidPhoneCli implements Closeable {
    private static final int MAX_REQUEST = 128 * 1024;
    private static final int MAX_RESPONSE = 8 * 1024 * 1024;
    private static final int READ_TIMEOUT_MS = 2_000;
    static final int CALL_TIMEOUT_MS = 13_000;

    interface Dispatch {
        JSONObject call(String session, String tool, JSONObject arguments, long deadline) throws Exception;
    }

    private final String socketName = "mobile-codex-" + UUID.randomUUID();
    private final LocalServerSocket socket;
    private final File script;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), work -> daemon(work, "androidctl-client"));

    AndroidPhoneCli(Context context, Dispatch dispatch) throws IOException {
        script = new File(context.getFilesDir(), "androidctl.py");
        try (InputStream asset = context.getAssets().open("androidctl/androidctl.py")) {
            File temporary = File.createTempFile("androidctl-", ".py", context.getFilesDir());
            try {
                Files.copy(asset, temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporary.toPath(), script.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary.toPath()); }
        }
        socket = new LocalServerSocket(socketName);
        daemon(() -> accept(dispatch), "androidctl-listener").start();
    }

    JSONObject connection(String session) {
        return obj("argv", new JSONArray().put("python3").put(script.getAbsolutePath())
                .put("--socket").put(socketName).put("--session").put(session),
            "usage", "Append status, apps, screen, wait-screen, action or now-playing, then a JSON object if needed. "
                + "To open a user-requested HTTP or HTTPS link, use action with action=open_url and url only. Read the screen to verify where Android opened it. "
                + "To open a workspace file the user requested, use action with action=open_file and a relative path only. Read the screen to verify the viewer. "
                + "For the Android Sharesheet, use action with action=share_file and either one relative path or paths containing relative file paths. Android presents the files together for selection. "
                + "Read now-playing with includeState=true for media controls. Use action with action=media_control, exact package and mediaAction, then read the state again. "
                + "wait-screen requires package and accepts timeoutMs. Optional text, viewId, description, stateDescription and enabled filters all match the same visible node. It returns a fresh screen tree without a screenshot. "
                + "screen excludes screenshots unless requested. To save the same observation as a JPEG, append --screenshot-file PATH to screen. "
                + "The file must be new and local. The JSON keeps the snapshotId and gives screenshotFile instead of base64. "
                + "insert_text accepts line breaks only if focusedTextInputMultiline is true. "
                + "select_text selects an exact unique fragment on a focused node that reports canSelectText. Read and verify the selection before inserting. "
                + "For a requested editor action use action with action=editor_action, "
                + "the latest snapshotId and editorAction equal to focusedEditorAction on that screen. This connection is scoped to the current turn.");
    }

    private void accept(Dispatch dispatch) {
        try {
            while (true) {
                LocalSocket peer = socket.accept();
                try { workers.execute(() -> serve(peer, dispatch)); }
                catch (RejectedExecutionException busy) { peer.close(); }
            }
        } catch (IOException closed) { workers.shutdown(); }
    }

    private void serve(LocalSocket peer, Dispatch dispatch) {
        try (LocalSocket connection = peer) {
            if (connection.getPeerCredentials().getUid() != Process.myUid()) return;
            connection.setSoTimeout(READ_TIMEOUT_MS);
            long deadline = SystemClock.elapsedRealtime() + CALL_TIMEOUT_MS;
            JSONObject reply;
            try {
                JSONObject request = readRequest(connection.getInputStream());
                String command = request.getString("command");
                String tool = switch (command) {
                    case "status" -> "mobile_phone_status";
                    case "apps" -> "mobile_phone_apps";
                    case "screen", "wait-screen" -> "mobile_phone_screen";
                    case "action" -> "mobile_phone_action";
                    case "now-playing" -> "mobile_phone_now_playing";
                    default -> throw new IOException("Unknown Android command.");
                };
                JSONObject arguments = request.getJSONObject("arguments");
                if (command.equals("wait-screen"))
                    arguments = PhoneScreen.waitProbe(arguments);
                else if (command.equals("screen") && !arguments.has("screenshot"))
                    arguments.put("screenshot", false);
                reply = obj("result", dispatch.call(request.getString("session"), tool, arguments, deadline));
            } catch (Exception error) {
                reply = obj("error", error instanceof IOException && error.getMessage() != null
                    ? error.getMessage() : "Android command failed. Check the request and phone control status.");
            }
            byte[] encoded = (reply + "\n").getBytes(StandardCharsets.UTF_8);
            if (encoded.length > MAX_RESPONSE)
                encoded = "{\"error\":\"Android response exceeds the size limit.\"}\n".getBytes(StandardCharsets.UTF_8);
            connection.getOutputStream().write(encoded);
        } catch (IOException disconnected) { /* The client closed its connection. */ }
    }

    static JSONObject readRequest(InputStream stream) throws Exception {
        long timeout = SystemClock.elapsedRealtime() + READ_TIMEOUT_MS;
        InputStream input = new BufferedInputStream(stream);
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_REQUEST && SystemClock.elapsedRealtime() < timeout; i++) {
            int next = input.read();
            if (next == '\n') return parseRequest(StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(line.toByteArray())).toString());
            if (next == -1) break;
            line.write(next);
        }
        throw new IOException("Android request is incomplete or exceeds the input limit.");
    }

    private static JSONObject parseRequest(String line) throws Exception {
        JSONObject request = new JSONObject();
        try (JsonReader reader = new JsonReader(new StringReader(line))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (request.has(key)) throw new IOException("Duplicate Android request field.");
                if (key.equals("arguments")) {
                    JSONObject arguments = new JSONObject();
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String argument = reader.nextName();
                        if (arguments.has(argument)) throw new IOException("Duplicate Android command argument.");
                        switch (reader.peek()) {
                            case BOOLEAN -> arguments.put(argument, reader.nextBoolean());
                            case STRING -> arguments.put(argument, reader.nextString());
                            case NUMBER -> arguments.put(argument, reader.nextDouble());
                            case BEGIN_ARRAY -> {
                                if (!argument.equals("paths")) throw new IOException("Android command arguments must be strings, booleans or numbers.");
                                arguments.put(argument, readSharePaths(reader));
                            }
                            default -> throw new IOException("Android command arguments must be strings, booleans or numbers.");
                        }
                    }
                    reader.endObject();
                    request.put(key, arguments);
                } else if ((key.equals("command") || key.equals("session")) && reader.peek() == JsonToken.STRING) {
                    request.put(key, reader.nextString());
                } else {
                    throw new IOException("Invalid Android request field.");
                }
            }
            reader.endObject();
            if (request.length() != 3 || reader.peek() != JsonToken.END_DOCUMENT)
                throw new IOException("Invalid Android request.");
        }
        JSONObject arguments = request.getJSONObject("arguments");
        if (arguments.opt("paths") instanceof JSONArray && (!request.getString("command").equals("action")
                || !arguments.optString("action").equals("share_file")))
            throw new IOException("The paths list is only accepted for share_file.");
        return request;
    }

    private static JSONArray readSharePaths(JsonReader reader) throws IOException {
        JSONArray paths = new JSONArray();
        reader.beginArray();
        while (reader.hasNext()) {
            if (paths.length() >= PhoneToolCatalog.MAX_SHARE_FILES || reader.peek() != JsonToken.STRING)
                throw new IOException("Invalid list of workspace files.");
            paths.put(reader.nextString());
        }
        reader.endArray();
        if (paths.length() == 0) throw new IOException("Invalid list of workspace files.");
        return paths;
    }

    @Override public void close() throws IOException { socket.close(); }

    private static Thread daemon(Runnable work, String name) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }
}
