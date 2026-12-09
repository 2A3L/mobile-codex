package dev.mobilecodex.app;

import android.app.Application;
import android.app.NotificationManager;
import android.content.ClipData;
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
import android.os.PowerManager;
import android.widget.Button;
import dev.mobilecodex.app.PhoneIntegrations.WorkspaceFile;
import java.io.IOException;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static dev.mobilecodex.app.core.Json.obj;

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
        assertThrows(IOException.class, () -> PhoneIntegrations.nowPlaying(context, null, false));
        ComponentName listener = new ComponentName(context, NowPlayingNotificationListener.class);
        Shadows.shadowOf(context.getSystemService(NotificationManager.class)).setNotificationListenerAccessGranted(listener, true);
        var manager = Shadows.shadowOf(context.getSystemService(MediaSessionManager.class));
        MediaSession paused = new MediaSession(context, "paused");
        MediaSession current = new MediaSession(context, "current");
        try {
            MediaController old = controller(context, paused, PlaybackState.STATE_PAUSED, "Old track");
            manager.addController(old);
            assertEquals("not_playing", PhoneIntegrations.nowPlaying(context, null, false).getString("status"));
            MediaController playing = controller(context, current, PlaybackState.STATE_PLAYING, "Fixture track");
            manager.addController(playing);
            JSONObject result = PhoneIntegrations.nowPlaying(context, null, false);
            assertEquals("Fixture track", result.getString("title"));
            assertEquals("Fixture artist", result.getString("artist"));
            assertEquals("media_session", result.getString("source"));
            Shadows.shadowOf(playing).setMetadata(null);
            assertEquals("metadata_unavailable", PhoneIntegrations.nowPlaying(context, null, false).getString("status"));
        } finally {
            manager.clearControllers();
            current.release();
            paused.release();
        }
    }

    @Test public void nowPlayingReportsAllCandidatesAndNeverUsesAnotherAppsSessionForATarget() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context.getSystemService(PowerManager.class)).setIsInteractive(true);
        ComponentName listener = new ComponentName(context, NowPlayingNotificationListener.class);
        Shadows.shadowOf(context.getSystemService(NotificationManager.class)).setNotificationListenerAccessGranted(listener, true);
        var manager = Shadows.shadowOf(context.getSystemService(MediaSessionManager.class));
        MediaSession unrelated = new MediaSession(context, "unrelated");
        MediaSession target = new MediaSession(context, "target");
        try {
            MediaController other = controller(context, unrelated, PlaybackState.STATE_PLAYING, "Other song");
            Shadows.shadowOf(other).setPackageName("test.unrelated");
            manager.addController(other);
            MediaController voice = controller(context, target, PlaybackState.STATE_PLAYING, "Nota de voz");
            Shadows.shadowOf(voice).setPackageName("test.requested");
            Shadows.shadowOf(voice).setPlaybackState(new PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 2600, 1).build());
            manager.addController(voice);

            JSONObject both = PhoneIntegrations.nowPlaying(context, null, false);
            assertEquals("multiple_playing", both.getString("status"));
            assertEquals(2, both.getJSONArray("sessions").length());
            assertFalse(both.has("title"));
            JSONObject requested = PhoneIntegrations.nowPlaying(context, "test.requested", false);
            assertEquals("test.requested", requested.getString("package"));
            assertEquals("Nota de voz", requested.getString("title"));
            assertEquals(2600, requested.getLong("reportedPositionMs"));
            assertThrows(IOException.class, () -> PhoneIntegrations.nowPlaying(context, "", false));
            JSONObject tool = PhoneUseService.execute(context, "mobile_phone_now_playing", obj("package", "test.requested"));
            assertEquals("Nota de voz", new JSONObject(tool.getJSONArray("contentItems").getJSONObject(0).getString("text")).getString("title"));
            assertThrows(IOException.class, () -> PhoneUseService.execute(context, "mobile_phone_now_playing", obj("package", JSONObject.NULL)));

            Shadows.shadowOf(voice).setPlaybackState(new PlaybackState.Builder().setState(PlaybackState.STATE_PAUSED, 2600, 0).build());
            assertEquals("not_playing", PhoneIntegrations.nowPlaying(context, "test.requested", false).getString("status"));
            assertEquals("session_unavailable", PhoneIntegrations.nowPlaying(context, "test.missing", false).getString("status"));
            assertEquals("Other song", PhoneIntegrations.nowPlaying(context, null, false).getString("title"));
        } finally {
            manager.clearControllers();
            target.release();
            unrelated.release();
        }
    }

    @Test public void pausedSessionReportsOnlyAdvertisedControlsAndChecksPermissionBeforeDispatch() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context.getSystemService(PowerManager.class)).setIsInteractive(true);
        ComponentName listener = new ComponentName(context, NowPlayingNotificationListener.class);
        Shadows.shadowOf(context.getSystemService(NotificationManager.class)).setNotificationListenerAccessGranted(listener, true);
        var manager = Shadows.shadowOf(context.getSystemService(MediaSessionManager.class));
        MediaSession session = new MediaSession(context, "paused");
        MediaSession duplicate = new MediaSession(context, "duplicate");
        String target = "test.requested";
        try {
            MediaController paused = controller(context, session, PlaybackState.STATE_PAUSED, "Paused track");
            Shadows.shadowOf(paused).setPackageName(target);
            Shadows.shadowOf(paused).setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_PAUSED, 2600, 0).build());
            manager.addController(paused);

            JSONObject tool = PhoneUseService.execute(context, "mobile_phone_now_playing", obj("package", target, "includeState", true));
            JSONObject state = new JSONObject(tool.getJSONArray("contentItems").getJSONObject(0).getString("text"));
            assertEquals("paused", state.getString("playbackState"));
            assertEquals("Paused track", state.getString("title"));
            assertEquals("[\"play\",\"next\"]", state.getJSONArray("controls").toString());
            assertFalse(PhoneIntegrations.nowPlaying(context, target, false).has("playbackState"));
            assertThrows(IOException.class, () -> PhoneUseService.execute(context, "mobile_phone_now_playing",
                obj("includeState", "true")));

            IOException expired = assertThrows(IOException.class, () -> PhoneIntegrations.controlMedia(context, target, "play",
                () -> { throw new IOException("Turn ended"); }));
            assertEquals("Turn ended", expired.getMessage());
            IOException unsupported = assertThrows(IOException.class, () -> PhoneIntegrations.controlMedia(context, target, "pause",
                () -> fail("An unsupported command must not reach dispatch")));
            assertEquals(context.getString(R.string.phone_media_control_unavailable), unsupported.getMessage());

            MediaController second = controller(context, duplicate, PlaybackState.STATE_PAUSED, "Other track");
            Shadows.shadowOf(second).setPackageName(target);
            manager.addController(second);
            IOException ambiguous = assertThrows(IOException.class, () -> PhoneIntegrations.controlMedia(context, target, "play",
                () -> fail("An ambiguous command must not reach dispatch")));
            assertEquals(context.getString(R.string.phone_media_sessions_ambiguous), ambiguous.getMessage());
        } finally {
            manager.clearControllers();
            duplicate.release();
            session.release();
        }
    }

    @Test public void emailOpensAComposerAndRejectsRecipientsThatInjectHeaders() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        JSONObject result = PhoneIntegrations.composeEmail(context, "fixture+android@example.test", "A & B", "First\nSecond", () -> {});
        assertEquals(Intent.ACTION_SENDTO, context.started.getAction());
        assertEquals("mailto", context.started.getData().getScheme());
        assertArrayEquals(new String[] { "fixture+android@example.test" }, context.started.getStringArrayExtra(Intent.EXTRA_EMAIL));
        assertEquals("A & B", context.started.getStringExtra(Intent.EXTRA_SUBJECT));
        assertEquals("First\nSecond", context.started.getStringExtra(Intent.EXTRA_TEXT));
        assertFalse(result.getBoolean("sent"));
        assertTrue(result.getBoolean("requiresUserSend"));
        context.started = null;
        assertThrows(IOException.class, () -> PhoneIntegrations.composeEmail(context, "a@example.test\nBcc:b@example.test", "", "", () -> {}));
        assertThrows(IOException.class, () -> PhoneIntegrations.composeEmail(context, "a@example.test", "Subject\r\nBcc:b@example.test", "", () -> {}));
        assertNull(context.started);
    }

    @Test public void audioNeedsASpecificReadGrantAndPassesOnlyReadAccessToThePlayer() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        ShadowContentResolver.registerProviderInternal("audio-fixture", new MimeFixture());
        assertThrows(IOException.class, () -> PhoneIntegrations.audioIntent(context, AUDIO.toString()));
        assertThrows(IOException.class, () -> PhoneIntegrations.audioIntent(context, "https://example.test/voice.ogg"));
        assertNull(context.started);
        context.granted = TEXT;
        assertThrows(IOException.class, () -> PhoneIntegrations.audioIntent(context, TEXT.toString()));
        assertNull(context.started);
        context.granted = AUDIO;
        Intent validated = PhoneIntegrations.audioIntent(context, AUDIO.toString());
        assertNull(context.started);
        assertEquals("dispatched", PhoneIntegrations.openExternalAudioPlayer(context, validated).getString("status"));
        assertEquals(Intent.ACTION_VIEW, context.started.getAction());
        assertEquals(AUDIO, context.started.getData());
        assertEquals("audio/ogg", context.started.getType());
        assertTrue((context.started.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        assertFalse((context.started.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);
    }

    @Test public void sharedAudioRequiresOneStreamWithAMatchingReadGrant() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        Intent share = new Intent(Intent.ACTION_SEND).setType("audio/ogg").putExtra(Intent.EXTRA_STREAM, AUDIO);
        assertThrows(IOException.class, () -> SharedAudioActivity.sharedUri(context, share));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        assertThrows(IOException.class, () -> SharedAudioActivity.sharedUri(context, share));
        context.granted = AUDIO;
        assertEquals(AUDIO, SharedAudioActivity.sharedUri(context, share));
        ClipData clip = ClipData.newRawUri("shared sound", AUDIO);
        share.setClipData(clip);
        assertEquals(AUDIO, SharedAudioActivity.sharedUri(context, share));
        clip.addItem(new ClipData.Item(TEXT));
        assertThrows(IOException.class, () -> SharedAudioActivity.sharedUri(context, share));
        share.setClipData(ClipData.newRawUri("different stream", TEXT));
        assertThrows(IOException.class, () -> SharedAudioActivity.sharedUri(context, share));
    }

    @Test @Config(sdk = 35)
    public void sharedAudioPlayProtectsTouchesAndStaysAccessibleToPhoneControl() {
        var controller = Robolectric.buildActivity(SharedAudioActivity.class).create();
        try {
            Button play = ReflectionHelpers.getField(controller.get(), "play");
            assertTrue(play.getFilterTouchesWhenObscured());
            assertFalse(play.isAccessibilityDataSensitive());
        } finally {
            controller.destroy();
        }
    }

    @Test public void musicWithoutAnAppUsesTheAndroidMusicSelector() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        PhoneIntegrations.openMusic(context, null, () -> {});
        assertNull(context.started.getPackage());
        assertEquals(Intent.ACTION_MAIN, context.started.getSelector().getAction());
        assertTrue(context.started.getSelector().hasCategory(Intent.CATEGORY_APP_MUSIC));
        context.started = null;
        assertThrows(IOException.class, () -> PhoneIntegrations.openMusic(context, null, () -> {
            throw new IOException("Turn ended before launch");
        }));
        assertNull(context.started);
    }

    @Test public void urlLaunchKeepsEncodedDataAndResolvesOnlyBrowsableHandlers() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        String url = "HTTPS://example.test/cafe\u0301?state=a%2Fb%26c#section";
        PhoneIntegrations.openUrl(context, url, () -> {});
        Intent intent = context.started;
        assertEquals(Intent.ACTION_VIEW, intent.getAction());
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE));
        assertEquals("https://example.test/cafe\u0301?state=a%2Fb%26c#section", intent.getDataString());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.getFlags());
        assertNull(intent.getPackage());
        assertNull(intent.getComponent());
        assertNull(intent.getSelector());
        assertNull(intent.getExtras());
        assertNull(intent.getClipData());

        context.started = null;
        String message = "Turn ended before launch";
        assertEquals(message, assertThrows(IOException.class,
            () -> PhoneIntegrations.openUrl(context, url, () -> { throw new IOException(message); })).getMessage());
        assertNull(context.started);
    }

    @Test public void ambiguousOrNonWebLinksFailBeforeDispatchWithoutEchoingInput() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        for (String url : List.of("", "//example.test", "https:example.test", "https://a@b.test/secret",
                "https://a%40b.test/secret", "https://example.test:/", "http://example.test:0/",
                "https://example.test:65536/", "https://example.test/bad%", "javascript:alert(1)",
                "file:///tmp/secret", "content://example.test/something", "intent://example.test/#Intent;scheme=https;end",
                "https://example.test/" + "x".repeat(8192))) {
            IOException failure = assertThrows(IOException.class, () -> PhoneIntegrations.openUrl(context, url,
                () -> fail("Invalid URL must not reach the dispatch gate")));
            assertEquals(context.getString(R.string.phone_url_invalid), failure.getMessage());
            assertNull(context.started);
        }
    }

    @Test public void fileViewerReceivesOnlyAReadGrantForTheSelectedDocument() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        Uri own = Uri.parse("content://" + WorkspaceFileProvider.authority(context) + "/workspace/report.txt");
        PhoneIntegrations.handoffWorkspaceFiles(context, List.of(new WorkspaceFile(own, "text/plain")), false, () -> {});
        Intent intent = context.started;
        assertEquals(Intent.ACTION_VIEW, intent.getAction());
        assertEquals(own, intent.getData());
        assertEquals("text/plain", intent.getType());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.getFlags());
        assertNull(intent.getComponent());
        assertNull(intent.getPackage());
        assertNull(intent.getClipData());

        context.started = null;
        assertThrows(IOException.class, () -> PhoneIntegrations.handoffWorkspaceFiles(context,
            List.of(new WorkspaceFile(own, "application/vnd.android.package-archive")), false,
            () -> fail("An installer must not reach the launch gate")));
        Uri saf = Uri.parse("content://test.documents/tree/parent/document/report");
        List<WorkspaceFile> file = List.of(new WorkspaceFile(saf, "application/pdf"));
        assertThrows(IOException.class, () -> PhoneIntegrations.handoffWorkspaceFiles(context, file, false, () -> {}));
        context.granted = saf;
        assertThrows(IOException.class, () -> PhoneIntegrations.handoffWorkspaceFiles(context, file, false,
            () -> { throw new IOException("Turn ended before launch"); }));
        assertNull(context.started);
        PhoneIntegrations.handoffWorkspaceFiles(context, file, false, () -> {});
        assertEquals(saf, context.started.getData());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION, context.started.getFlags());
    }

    @Test public void sharesheetReceivesOneReadOnlyFileAndNoDestination() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        Uri file = Uri.parse("content://" + WorkspaceFileProvider.authority(context) + "/workspace/report.txt");
        List<WorkspaceFile> selection = List.of(new WorkspaceFile(file, "text/plain"));
        PhoneIntegrations.handoffWorkspaceFiles(context, selection, true, () -> {});
        Intent chooser = context.started;
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        assertFalse(chooser.getBooleanExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, true));
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION, chooser.getFlags());
        assertEquals(1, chooser.getClipData().getItemCount());
        assertEquals(file, chooser.getClipData().getItemAt(0).getUri());

        Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals(Intent.ACTION_SEND, target.getAction());
        assertEquals("text/plain", target.getType());
        assertEquals(file, target.getParcelableExtra(Intent.EXTRA_STREAM));
        assertEquals(1, target.getExtras().size());
        assertEquals(1, target.getClipData().getItemCount());
        assertEquals(file, target.getClipData().getItemAt(0).getUri());
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, target.getFlags());
        assertNull(target.getPackage());
        assertNull(target.getComponent());
        assertNull(target.getData());

        context.started = null;
        assertThrows(IOException.class, () -> PhoneIntegrations.handoffWorkspaceFiles(context, selection, true,
            () -> { throw new IOException("Turn ended before launch"); }));
        assertNull(context.started);
    }

    @Test public void sharesheetReceivesTheWholeSelectionWithOnlyReadAccess() throws Exception {
        ActivityRecorder context = new ActivityRecorder();
        String root = "content://" + WorkspaceFileProvider.authority(context) + "/workspace/";
        Uri first = Uri.parse(root + "chart.png"), second = Uri.parse(root + "notes.txt");
        var chart = new WorkspaceFile(first, "image/png");
        for (String type : List.of("image/png", "image/jpeg", "text/plain")) {
            PhoneIntegrations.handoffWorkspaceFiles(context, List.of(chart, new WorkspaceFile(second, type)), true, () -> {});
            Intent chooser = context.started;
            assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
            assertFalse(chooser.getBooleanExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, true));
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION, chooser.getFlags());
            assertEquals(2, chooser.getClipData().getItemCount());
            assertEquals(first, chooser.getClipData().getItemAt(0).getUri());
            assertEquals(second, chooser.getClipData().getItemAt(1).getUri());
            Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            assertEquals(Intent.ACTION_SEND_MULTIPLE, target.getAction());
            assertEquals(List.of(first, second), target.getParcelableArrayListExtra(Intent.EXTRA_STREAM));
            assertEquals(type.equals("image/png") ? type : type.equals("image/jpeg") ? "image/*" : "*/*", target.getType());
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, target.getFlags());
            assertNull(target.getComponent());
            assertNull(target.getPackage());
        }

        context.started = null;
        Uri ungranted = Uri.parse("content://outside.documents/report");
        for (WorkspaceFile invalid : List.of(new WorkspaceFile(ungranted, "text/plain"),
                new WorkspaceFile(second, "application/vnd.android.package-archive"))) {
            assertThrows(IOException.class, () -> PhoneIntegrations.handoffWorkspaceFiles(context, List.of(chart, invalid), true,
                () -> fail("An invalid file must prevent the entire selection from launching")));
            assertNull(context.started);
        }
    }

    @Test public void inboundShareRequiresAnExplicitGrantForOneExternalFile() throws Exception {
        ActivityRecorder app = new ActivityRecorder();
        Uri external = Uri.parse("content://test.sender/report");
        Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, external);
        app.granted = external;
        assertThrows(IOException.class, () -> SharedWorkspaceFileActivity.sharedUri(app, share));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        assertEquals(external, SharedWorkspaceFileActivity.sharedUri(app, share));
        Uri other = Uri.parse("content://test.sender/other");
        share.setClipData(ClipData.newRawUri("", other));
        assertThrows(IOException.class, () -> SharedWorkspaceFileActivity.sharedUri(app, share));
        share.setClipData(ClipData.newRawUri("", external));
        share.removeExtra(Intent.EXTRA_STREAM);
        assertEquals(external, SharedWorkspaceFileActivity.sharedUri(app, share));
        share.putExtra(Intent.EXTRA_STREAM, external);
        share.getClipData().addItem(new ClipData.Item(other));
        assertThrows(IOException.class, () -> SharedWorkspaceFileActivity.sharedUri(app, share));
        share.setClipData(null);
        app.granted = null;
        assertThrows(IOException.class, () -> SharedWorkspaceFileActivity.sharedUri(app, share));
        Uri own = Uri.parse("content://0@" + WorkspaceFileProvider.authority(app) + "/workspace/report.txt");
        app.granted = own;
        share.putExtra(Intent.EXTRA_STREAM, own);
        assertThrows(IOException.class, () -> SharedWorkspaceFileActivity.sharedUri(app, share));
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
