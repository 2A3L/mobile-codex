package dev.mobilecodex.app;

import android.app.Application;
import android.os.Looper;
import android.widget.TextView;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantResultPanelTest {
    private Engine engine;
    private AssistantResultPanel panel;

    @Before public void setup() {
        PhoneUseService service = Robolectric.buildService(PhoneUseService.class).create().get();
        engine = new Engine(RuntimeEnvironment.getApplication());
        panel = new AssistantResultPanel(service, engine);
    }

    @After public void cleanup() {
        panel.close();
        engine.io.shutdownNow();
    }

    @Test public void onlyCurrentResultIsShownAndDismissalIsNotReversedByLateEvents() {
        panel.begin("previous");
        panel.begin("current");
        reply("previous", "An old reply");
        assertEquals("", visibleText());
        panel.hideWhileActing();
        assertNull(ReflectionHelpers.getField(panel, "card"));
        reply("current", "AZUL 472\nSegunda línea");
        assertEquals("AZUL 472\nSegunda línea", visibleText());
        reply("current", "Duplicate result");
        assertEquals("AZUL 472\nSegunda línea", visibleText());
        panel.lock();
        reply("current", "Late result");
        assertNull(ReflectionHelpers.getField(panel, "card"));
    }

    @Test public void newListeningHidesPreviousCardAndCanReturnToTheSameContext() {
        panel.begin("current");
        reply("current", "Keep this response");
        panel.listening(true);
        assertNull(ReflectionHelpers.getField(panel, "card"));
        panel.listening(false);
        assertEquals("Keep this response", visibleText());
    }

    private void reply(String requestId, String text) {
        panel.event("assistant.reply", obj("requestId", requestId, "text", text));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private String visibleText() {
        assertNotNull(ReflectionHelpers.getField(panel, "card"));
        TextView body = ReflectionHelpers.getField(panel, "body");
        return body.getText().toString();
    }
}
