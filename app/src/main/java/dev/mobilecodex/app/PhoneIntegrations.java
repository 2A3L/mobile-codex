package dev.mobilecodex.app;

import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;
import android.util.Patterns;
import java.io.IOException;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

final class PhoneIntegrations {
    private PhoneIntegrations() {}

    static Boolean deviceMediaActive(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return null;
        try {
            return manager.getActivePlaybackConfigurations().stream()
                .anyMatch(player -> player.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA);
        } catch (SecurityException unavailable) {
            return null;
        }
    }

    static boolean nowPlayingAccessGranted(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        return manager != null && manager.isNotificationListenerAccessGranted(listener(context));
    }

    static Intent nowPlayingSettingsIntent() {
        return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
    }

    static JSONObject nowPlaying(Context context) throws IOException {
        if (!nowPlayingAccessGranted(context))
            throw new IOException(context.getString(R.string.now_playing_permission_required));
        MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
        if (manager == null) throw new IOException(context.getString(R.string.phone_media_unavailable));
        try {
            for (MediaController controller : manager.getActiveSessions(listener(context))) {
                PlaybackState state = controller.getPlaybackState();
                if (state == null || state.getState() != PlaybackState.STATE_PLAYING) continue;
                MediaMetadata metadata = controller.getMetadata();
                String title = metadataText(metadata, MediaMetadata.METADATA_KEY_TITLE);
                if (title.isBlank()) title = metadataText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                if (title.isBlank()) return obj("status", "metadata_unavailable", "package", controller.getPackageName());
                String artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ARTIST);
                if (artist.isBlank()) artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                return obj("status", "playing", "source", "media_session", "package", controller.getPackageName(),
                    "title", title, "artist", artist);
            }
            return obj("status", "not_playing");
        } catch (SecurityException denied) {
            throw new IOException(context.getString(R.string.now_playing_permission_required), denied);
        }
    }

    static JSONObject composeEmail(Context context, String recipient, String subject, String body) throws IOException {
        if (recipient == null || recipient.length() > 254 || !Patterns.EMAIL_ADDRESS.matcher(recipient).matches())
            throw new IOException(context.getString(R.string.phone_email_invalid_recipient));
        if (subject == null || body == null || subject.length() > 998 || body.length() > 50000)
            throw new IOException(context.getString(R.string.phone_email_invalid_content));
        if (subject.indexOf('\r') >= 0 || subject.indexOf('\n') >= 0)
            throw new IOException(context.getString(R.string.phone_email_invalid_content));
        Intent intent = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            .putExtra(Intent.EXTRA_EMAIL, new String[] { recipient })
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body);
        launch(context, intent, R.string.phone_email_unavailable);
        return obj("status", "dispatched", "sent", false, "requiresUserSend", true);
    }

    static JSONObject playAudio(Context context, String contentUri) throws IOException {
        Uri uri = Uri.parse(contentUri == null ? "" : contentUri);
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null || uri.getAuthority().isEmpty()
            || context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                != PackageManager.PERMISSION_GRANTED)
            throw new IOException(context.getString(R.string.phone_audio_grant_required));
        String mime;
        try {
            mime = context.getContentResolver().getType(uri);
        } catch (SecurityException denied) {
            throw new IOException(context.getString(R.string.phone_audio_grant_required), denied);
        }
        if (mime == null || !mime.startsWith("audio/"))
            throw new IOException(context.getString(R.string.phone_audio_invalid_type));
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        launch(context, intent, R.string.phone_audio_unavailable);
        return obj("status", "dispatched");
    }

    static JSONObject openMusic(Context context, String packageName) throws IOException {
        Intent intent = packageName == null || packageName.isBlank()
            ? Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            : context.getPackageManager().getLaunchIntentForPackage(packageName);
        launch(context, intent, R.string.phone_music_unavailable);
        return obj("status", "dispatched");
    }

    private static ComponentName listener(Context context) {
        return new ComponentName(context, NowPlayingNotificationListener.class);
    }

    private static String metadataText(MediaMetadata metadata, String name) {
        String value = metadata == null ? null : metadata.getString(name);
        return value == null ? "" : value.substring(0, Math.min(value.length(), 500)).strip();
    }

    private static void launch(Context context, Intent intent, int unavailableMessage) throws IOException {
        if (intent == null) throw new IOException(context.getString(unavailableMessage));
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException blocked) {
            throw new IOException(context.getString(unavailableMessage), blocked);
        }
    }
}
