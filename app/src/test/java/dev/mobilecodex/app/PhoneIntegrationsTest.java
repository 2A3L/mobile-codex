package dev.mobilecodex.app;

import android.app.Application;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import java.io.IOException;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 35}, application = Application.class)
public class PhoneIntegrationsTest {
    private static final Uri AUDIO = Uri.parse("content://audio-fixture/voice.ogg");
    private static final Uri TEXT = Uri.parse("content://audio-fixture/note.txt");

    @Test public void deviceMediaSignalIgnoresNotificationsAndAssistantSpeech() {
        Context context = RuntimeEnvironment.getApplication();
        var manager = Shadows.shadowOf(context.getSystemService(AudioManager.class));
        AudioAttributes assistant = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build();
        AudioAttributes notification = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build();
        AudioAttributes media = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
        try {
            manager.setActivePlaybackConfigurationsFor(List.of(assistant, notification));
            assertEquals(Boolean.FALSE, PhoneIntegrations.deviceMediaActive(context));
            manager.setActivePlaybackConfigurationsFor(List.of(assistant, notification, media));
            assertEquals(Boolean.TRUE, PhoneIntegrations.deviceMediaActive(context));
        } finally { manager.setActivePlaybackConfigurationsFor(List.of()); }
    }

    @Test public void nowPlayingRequiresAccessAndUsesOnlyThePlayingSession() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        assertThrows(IOException.class, () -> PhoneIntegrations.nowPlaying(context));
        ComponentName listener = new ComponentName(context, NowPlayingNotificationListener.class);
        Shadows.shadowOf(context.getSystemService(NotificationManager.class)).setNotificationListenerAccessGranted(listener, true);
        var manager = Shadows.shadowOf(context.getSystemService(MediaSessionManager.class));
        MediaSession paused = new MediaSession(context, "paused");
        MediaSession current = new MediaSession(context, "current");
        try {
            MediaController old = controller(context, paused, PlaybackState.STATE_PAUSED, "Old track");
            manager.addController(old);
            assertEquals("not_playing", PhoneIntegrations.nowPlaying(context).getString("status"));
            MediaController playing = controller(context, current, PlaybackState.STATE_PLAYING, "Fixture track");
            manager.addController(playing);
            JSONObject result = PhoneIntegrations.nowPlaying(context);
            assertEquals("Fixture track", result.getString("title"));
            assertEquals("Fixture artist", result.getString("artist"));
            assertEquals("media_session", result.getString("source"));
            Shadows.shadowOf(playing).setMetadata(null);
            assertEquals("metadata_unavailable", PhoneIntegrations.nowPlaying(context).getString("status"));
        } finally {
            manager.clearControllers();
            current.release();
            paused.release();
        }
    }

    @Test public void emailOpensAComposerAndRejectsRecipientsThatInjectHeaders() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        JSONObject result = PhoneIntegrations.composeEmail(context, "fixture+android@example.test", "A & B", "First\nSecond");
        assertEquals(Intent.ACTION_SENDTO, context.started.getAction());
        assertEquals("mailto", context.started.getData().getScheme());
        assertArrayEquals(new String[] { "fixture+android@example.test" }, context.started.getStringArrayExtra(Intent.EXTRA_EMAIL));
        assertEquals("A & B", context.started.getStringExtra(Intent.EXTRA_SUBJECT));
        assertEquals("First\nSecond", context.started.getStringExtra(Intent.EXTRA_TEXT));
        assertFalse(result.getBoolean("sent"));
        assertTrue(result.getBoolean("requiresUserSend"));
        context.started = null;
        assertThrows(IOException.class, () -> PhoneIntegrations.composeEmail(context, "a@example.test\nBcc:b@example.test", "", ""));
        assertThrows(IOException.class, () -> PhoneIntegrations.composeEmail(context, "a@example.test", "Subject\r\nBcc:b@example.test", ""));
        assertNull(context.started);
    }

    @Test public void audioNeedsASpecificReadGrantAndPassesOnlyReadAccessToThePlayer() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        ShadowContentResolver.registerProviderInternal("audio-fixture", new MimeFixture());
        assertThrows(IOException.class, () -> PhoneIntegrations.playAudio(context, AUDIO.toString()));
        assertThrows(IOException.class, () -> PhoneIntegrations.playAudio(context, "https://example.test/voice.ogg"));
        assertNull(context.started);
        context.granted = TEXT;
        assertThrows(IOException.class, () -> PhoneIntegrations.playAudio(context, TEXT.toString()));
        assertNull(context.started);
        context.granted = AUDIO;
        PhoneIntegrations.playAudio(context, AUDIO.toString());
        assertEquals(Intent.ACTION_VIEW, context.started.getAction());
        assertEquals(AUDIO, context.started.getData());
        assertEquals("audio/ogg", context.started.getType());
        assertTrue((context.started.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        assertFalse((context.started.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);
    }

    @Test public void musicWithoutAnAppUsesTheAndroidMusicSelector() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        PhoneIntegrations.openMusic(context, null);
        assertNull(context.started.getPackage());
        assertEquals(Intent.ACTION_MAIN, context.started.getSelector().getAction());
        assertTrue(context.started.getSelector().hasCategory(Intent.CATEGORY_APP_MUSIC));
    }

    private static MediaController controller(Context context, MediaSession session, int state, String title) {
        MediaController controller = new MediaController(context, session.getSessionToken());
        var shadow = Shadows.shadowOf(controller);
        shadow.setPlaybackState(new PlaybackState.Builder().setState(state, 0, 1).build());
        shadow.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Fixture artist").build());
        return controller;
    }

    private static final class ActivityRecorder extends ContextWrapper {
        Intent started;
        Uri granted;

        ActivityRecorder() { super(RuntimeEnvironment.getApplication()); }
        @Override public void startActivity(Intent intent) { started = intent; }
        @Override public int checkUriPermission(Uri uri, int pid, int uid, int flags) {
            return uri.equals(granted) ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
    }

    private static final class MimeFixture extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return AUDIO.equals(uri) ? "audio/ogg" : "text/plain"; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { return null; }
        @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
    }
}
