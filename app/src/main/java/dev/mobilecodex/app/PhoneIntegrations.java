package dev.mobilecodex.app;

import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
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
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

final class PhoneIntegrations {
    private static final Set<String> DOCUMENT_MIME_TYPES = Set.of("application/pdf", "application/json", "application/xml",
        "application/rtf", "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation");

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

    static JSONObject nowPlaying(Context context, String targetPackage) throws IOException {
        if (!nowPlayingAccessGranted(context))
            throw new IOException(context.getString(R.string.now_playing_permission_required));
        MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
        if (manager == null) throw new IOException(context.getString(R.string.phone_media_unavailable));
        boolean filtered = targetPackage != null;
        if (filtered && targetPackage.isBlank())
            throw new IOException(context.getString(R.string.phone_external_invalid_request));
        boolean foundSession = false;
        JSONArray playing = new JSONArray();
        try {
            for (MediaController controller : manager.getActiveSessions(listener(context))) {
                String packageName = controller.getPackageName();
                if (filtered && !targetPackage.equals(packageName)) continue;
                foundSession = true;
                PlaybackState state = controller.getPlaybackState();
                if (state == null || state.getState() != PlaybackState.STATE_PLAYING) continue;
                MediaMetadata metadata = controller.getMetadata();
                String title = metadataText(metadata, MediaMetadata.METADATA_KEY_TITLE);
                if (title.isBlank()) title = metadataText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                String artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ARTIST);
                if (artist.isBlank()) artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                playing.put(obj("status", title.isBlank() ? "metadata_unavailable" : "playing",
                    "source", "media_session", "package", packageName,
                    "title", title, "artist", artist, "reportedPositionMs", state.getPosition() < 0 ? JSONObject.NULL : state.getPosition()));
            }
            if (playing.length() == 1) return playing.optJSONObject(0);
            if (playing.length() > 1) return obj("status", "multiple_playing", "sessions", playing);
            return filtered ? obj("status", foundSession ? "not_playing" : "session_unavailable", "package", targetPackage)
                : obj("status", "not_playing");
        } catch (SecurityException denied) {
            throw new IOException(context.getString(R.string.now_playing_permission_required), denied);
        }
    }

    static JSONObject composeEmail(Context context, String recipient, String subject, String body,
                                   PhoneUseService.ActionPermission permission) throws IOException {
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
        permission.check();
        launch(context, intent, R.string.phone_email_unavailable);
        return obj("status", "dispatched", "sent", false, "requiresUserSend", true);
    }

    static Intent audioIntent(Context context, String contentUri) throws IOException {
        Uri uri = Uri.parse(contentUri == null ? "" : contentUri);
        requireAudioGrant(context, uri);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri, requireAudioType(context, uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    static void requireAudioGrant(Context context, Uri uri) throws IOException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
            || uri.getAuthority() == null || uri.getAuthority().isEmpty()
            || context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                != PackageManager.PERMISSION_GRANTED)
            throw new IOException(context.getString(R.string.phone_audio_grant_required));
    }

    static String requireAudioType(Context context, Uri uri) throws IOException {
        String mime;
        try {
            mime = context.getContentResolver().getType(uri);
        } catch (SecurityException denied) {
            throw new IOException(context.getString(R.string.phone_audio_grant_required), denied);
        }
        if (mime == null || !mime.startsWith("audio/"))
            throw new IOException(context.getString(R.string.phone_audio_invalid_type));
        return mime;
    }

    static JSONObject openExternalAudioPlayer(Context context, Intent intent) throws IOException {
        launch(context, intent, R.string.phone_audio_unavailable);
        return obj("status", "dispatched");
    }

    static JSONObject openMusic(Context context, String packageName, PhoneUseService.ActionPermission permission) throws IOException {
        Intent intent = packageName == null || packageName.isBlank()
            ? Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            : context.getPackageManager().getLaunchIntentForPackage(packageName);
        permission.check();
        launch(context, intent, R.string.phone_music_unavailable);
        return obj("status", "dispatched");
    }

    static void openUrl(Context context, String raw, PhoneUseService.ActionPermission permission) throws IOException {
        URI url;
        try {
            if (raw.length() > 8192) throw new IOException(context.getString(R.string.phone_url_invalid));
            url = new URI(raw).parseServerAuthority();
        } catch (URISyntaxException invalid) {
            throw new IOException(context.getString(R.string.phone_url_invalid));
        }
        if (!("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                || url.getHost() == null || url.getRawUserInfo() != null || url.getRawAuthority().endsWith(":")
                || url.getPort() == 0 || url.getPort() > 65535)
            throw new IOException(context.getString(R.string.phone_url_invalid));
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(raw).normalizeScheme())
            .addCategory(Intent.CATEGORY_BROWSABLE);
        permission.check();
        launch(context, intent, R.string.phone_url_unavailable);
    }

    static void handoffWorkspaceFile(Context context, Uri file, String mime, boolean share,
                                     PhoneUseService.ActionPermission permission) throws IOException {
        String authority = file.getAuthority();
        if (!ContentResolver.SCHEME_CONTENT.equals(file.getScheme()) || authority == null ||
                (!authority.equals(WorkspaceFileProvider.authority(context)) &&
                    context.checkUriPermission(file, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        != PackageManager.PERMISSION_GRANTED))
            throw new IOException(context.getString(R.string.phone_file_invalid));
        if (!(DOCUMENT_MIME_TYPES.contains(mime) || mime.matches("(text|image|audio|video)/[a-z0-9][a-z0-9.+_-]*")))
            throw new IOException(context.getString(R.string.phone_file_unsupported));
        Intent intent;
        if (share) {
            Intent target = new Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, file)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            target.setClipData(ClipData.newRawUri("", file));
            intent = Intent.createChooser(target, null).putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false);
        } else {
            intent = new Intent(Intent.ACTION_VIEW).setDataAndType(file, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        permission.check();
        launch(context, intent, share ? R.string.phone_share_file_unavailable : R.string.phone_file_unavailable);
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
