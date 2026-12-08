package dev.mobilecodex.app;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class AudioPlaybackServiceTest {
    @Test public void aCancelledForegroundStartIsAcknowledgedThenStoppedWithoutOpeningAudio() {
        var controller = Robolectric.buildService(AudioPlaybackService.class).create();
        AudioPlaybackService service = controller.get();
        try {
            Intent expired = new Intent(service, AudioPlaybackService.class).putExtra("requestId", "expired-request");
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(expired, 0, 31));
            var shadow = Shadows.shadowOf(service);
            assertTrue(shadow.getLastForegroundNotificationId() > 0);
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, service.getForegroundServiceType());
            assertTrue(shadow.isForegroundStopped());
            assertNull(shadow.getLastForegroundNotification());
            assertEquals(31, shadow.getStopSelfId());
            assertNull(ReflectionHelpers.getField(service, "player"));
            assertNull(ReflectionHelpers.getField(service, "opening"));
        } finally {
            controller.destroy();
        }
    }
}
