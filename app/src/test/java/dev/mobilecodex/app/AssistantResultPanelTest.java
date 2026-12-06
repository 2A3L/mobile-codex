package dev.mobilecodex.app;

import android.app.Application;
import android.content.DialogInterface;
import android.os.Looper;
import android.view.WindowManager;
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
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantResultPanelTest {
    private Engine engine;
    private AssistantResultPanel panel;
    private PhoneUseService service;

    @Before public void setup() {
        service = Robolectric.buildService(PhoneUseService.class).create().get();
        engine = new Engine(RuntimeEnvironment.getApplication());
        panel = new AssistantResultPanel(service, engine);
    }

    @After public void cleanup() {
        panel.close();
        service.onDestroy();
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

    @Test public void authorizesControlOnlyFromTheVisibleCurrentRequest() throws Exception {
        service.onServiceConnected();
        panel.begin("current");
        List<Boolean> results = new ArrayList<>();
        panel.requestControl("other", () -> { throw new AssertionError("Wrong request"); }, results::add);
        assertEquals(List.of(false), results);

        panel.requestControl("current", () -> true, results::add);
        var dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, dialog.getWindow().getAttributes().type);
        assertTrue(dialog.isShowing());
        assertFalse(PhoneUseService.status(service).getBoolean("enabled"));
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(PhoneUseService.status(service).getBoolean("enabled"));
        assertEquals(List.of(false, true), results);
    }

    @Test public void anExpiredConsentDoesNotEnableControlEvenIfItsButtonIsInvoked() throws Exception {
        service.onServiceConnected();
        panel.begin("current");
        List<Boolean> results = new ArrayList<>();
        panel.requestControl("current", () -> { throw new AssertionError("Expired prompt"); }, results::add);
        var dialog = ShadowAlertDialog.getLatestAlertDialog();
        var obsolete = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.SECONDS);
        assertFalse(dialog.isShowing());
        obsolete.performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(false), results);
        assertFalse(PhoneUseService.status(service).getBoolean("enabled"));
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
