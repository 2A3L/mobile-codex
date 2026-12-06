package dev.mobilecodex.app;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = android.app.Application.class)
public class AndroidPhoneCliTest {
    @Test public void readsOneLineWithUtf8AndTypedArguments() throws Exception {
        JSONObject request = read("{\"command\":\"action\",\"session\":\"fixture\",\"arguments\":{"
            + "\"text\":\"Árbol\",\"screenshot\":false,\"x\":12.5}}\n");
        assertEquals("action", request.getString("command"));
        JSONObject arguments = request.getJSONObject("arguments");
        assertEquals("Árbol", arguments.getString("text"));
        assertFalse(arguments.getBoolean("screenshot"));
        assertEquals(12.5, arguments.getDouble("x"), 0.0);
    }

    @Test public void rejectsMalformedNestedAndOversizedInputBeforeDispatch() {
        assertThrows(IOException.class, () -> read("{'command':'screen','session':'fixture','arguments':{}}\n"));
        assertThrows(IOException.class, () -> read("{\"command\":\"screen\",\"session\":\"fixture\",\"arguments\":{"
            + "\"ignored\":" + "[".repeat(10_000) + "]".repeat(10_000) + "}}\n"));
        assertThrows(IOException.class, () -> read(" ".repeat(128 * 1024) + "\n"));
    }

    private static JSONObject read(String line) throws Exception {
        return AndroidPhoneCli.readRequest(new ByteArrayInputStream(line.getBytes(StandardCharsets.UTF_8)));
    }
}
