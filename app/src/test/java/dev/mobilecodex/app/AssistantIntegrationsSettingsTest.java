package dev.mobilecodex.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.view.WindowManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantIntegrationsSettingsTest {
    @Test public void credentialDialogMarksAutomationBlockedAndUsesASecureWindow() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            assertFalse(AssistantIntegrationsSettings.mailConfigured(activity));
            assertFalse(AssistantIntegrationsSettings.musicConfigured(activity));
            AssistantIntegrationsSettings.showMusic(activity, () -> fail("Cancel must not change settings"));
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(AssistantIntegrationsSettings.editing());
            assertNotEquals(0, dialog.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);
            dialog.dismiss();
            assertFalse(AssistantIntegrationsSettings.editing());
        }
    }

    @Test public void credentialCiphertextRejectsTamperingAndTransferBetweenIntegrations() throws Exception {
        SecretKey key = new SecretKeySpec(new byte[32], "AES");
        byte[] credential = "fixture-token".getBytes(StandardCharsets.UTF_8);
        byte[] sealed = AssistantIntegrationsSettings.encrypt(key, "audd", credential);
        assertArrayEquals(credential, AssistantIntegrationsSettings.decrypt(key, "audd", sealed));
        assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("fixture-token"));
        assertFalse(Arrays.equals(sealed, AssistantIntegrationsSettings.encrypt(key, "audd", credential)));
        assertThrows(GeneralSecurityException.class, () -> AssistantIntegrationsSettings.decrypt(key, "smtp", sealed));
        sealed[sealed.length - 1] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> AssistantIntegrationsSettings.decrypt(key, "audd", sealed));
    }

    @Test public void anEmptyPasswordCanOnlyReuseTheCredentialForTheSameAccount() throws Exception {
        var original = AssistantIntegrationsSettings.updatedMail("smtp.example.test", 465, false,
            "owner@example.test", "fixture-password", null);
        assertEquals(original.credential(), AssistantIntegrationsSettings.updatedMail(
            original.host(), original.port(), false, original.username(), "", original).credential());
        assertFalse(original.toString().contains(original.credential()));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.updatedMail(
            "other.example.test", 465, false, original.username(), "", original));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.updatedMail(
            original.host(), 1465, false, original.username(), "", original));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.updatedMail(
            original.host(), original.port(), false, "someone@example.test", "", original));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.updatedMail(
            original.host(), original.port(), true, original.username(), "", original));
    }

    @Test public void recognitionTokenRejectsHeaderInjectionAndEmptyValues() throws Exception {
        assertEquals("fixture-token/=+", AssistantIntegrationsSettings.checkedMusicToken("fixture-token/=+"));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.checkedMusicToken(""));
        assertThrows(IOException.class, () -> AssistantIntegrationsSettings.checkedMusicToken("fixture\r\nvalue"));
    }
}
