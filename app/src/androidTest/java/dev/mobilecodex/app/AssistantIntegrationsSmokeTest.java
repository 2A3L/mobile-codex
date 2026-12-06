package dev.mobilecodex.app;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class AssistantIntegrationsSmokeTest {
    @Test public void fixtureCredentialsUseAndroidKeyStoreAndStayOutsideBackups() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String binding = "fixture-" + UUID.randomUUID();
        String placeholder = "synthetic-test-value-" + UUID.randomUUID();
        Method write = operation("write", Context.class, String.class, String.class);
        Method read = operation("read", Context.class, String.class);
        Method clear = operation("clear", Context.class, String.class);
        File stored = new File(context.getNoBackupFilesDir(), "assistant-" + binding);
        try {
            write.invoke(null, context, binding, placeholder);
            assertTrue(stored.isFile());
            assertFalse(new String(Files.readAllBytes(stored.toPath()), StandardCharsets.ISO_8859_1).contains(placeholder));
            assertEquals(placeholder, read.invoke(null, context, binding));
        } finally {
            clear.invoke(null, context, binding);
        }
        assertFalse(stored.exists());
    }

    private static Method operation(String name, Class<?>... parameterTypes) throws Exception {
        Method method = AssistantIntegrationsSettings.class.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        return method;
    }
}
