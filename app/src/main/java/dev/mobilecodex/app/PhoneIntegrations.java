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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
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

    private enum MediaCommand {
        PLAY("play", PlaybackState.ACTION_PLAY, MediaController.TransportControls::play),
        PAUSE("pause", PlaybackState.ACTION_PAUSE, MediaController.TransportControls::pause),
        NEXT("next", PlaybackState.ACTION_SKIP_TO_NEXT, MediaController.TransportControls::skipToNext),
        PREVIOUS("previous", PlaybackState.ACTION_SKIP_TO_PREVIOUS, MediaController.TransportControls::skipToPrevious);

        final String name;
        final long flag;
        final Consumer<MediaController.TransportControls> dispatch;

        MediaCommand(String name, long flag, Consumer<MediaController.TransportControls> dispatch) {
            this.name = name;
            this.flag = flag;
            this.dispatch = dispatch;
        }

        boolean available(PlaybackState state) {
            return state != null && (state.getActions() & flag) != 0;
        }
    }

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

    private static void requireMediaAccess(Context context) throws IOException {
        if (!nowPlayingAccessGranted(context))
            throw new IOException(context.getString(R.string.now_playing_permission_required));
    }

    private static List<MediaController> mediaSessions(Context context) throws IOException {
        requireMediaAccess(context);
        MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
        if (manager == null) throw new IOException(context.getString(R.string.phone_media_unavailable));
        try { return manager.getActiveSessions(listener(context)); }
        catch (SecurityException denied) { throw new IOException(context.getString(R.string.now_playing_permission_required), denied); }
    }

    static JSONObject nowPlaying(Context context, String targetPackage, boolean includeState) throws IOException, JSONException {
        boolean filtered = targetPackage != null;
        if (filtered && targetPackage.isBlank())
            throw new IOException(context.getString(R.string.phone_external_invalid_request));
        boolean foundSession = false;
        JSONArray sessions = new JSONArray();
        try {
            for (MediaController controller : mediaSessions(context)) {
                String packageName = controller.getPackageName();
                if (filtered && !targetPackage.equals(packageName)) continue;
                foundSession = true;
                PlaybackState state = controller.getPlaybackState();
                boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
                if (!includeState && !playing) continue;
                MediaMetadata metadata = controller.getMetadata();
                String title = metadataText(metadata, MediaMetadata.METADATA_KEY_TITLE);
                if (title.isBlank()) title = metadataText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                String artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ARTIST);
                if (artist.isBlank()) artist = metadataText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                JSONObject entry = obj("status", !playing ? "not_playing" : title.isBlank() ? "metadata_unavailable" : "playing",
                    "source", "media_session", "package", packageName,
                    "title", title, "artist", artist,
                    "reportedPositionMs", state == null || state.getPosition() < 0 ? JSONObject.NULL : state.getPosition());
                if (includeState) {
                    JSONArray controls = new JSONArray();
                    for (MediaCommand command : MediaCommand.values()) if (command.available(state)) controls.put(command.name);
                    entry.put("playbackState", playbackStateName(state));
                    entry.put("controls", controls);
                }
                sessions.put(entry);
            }
            if (sessions.length() == 1) return sessions.optJSONObject(0);
            if (sessions.length() > 1) return obj("status", includeState ? "multiple_sessions" : "multiple_playing", "sessions", sessions);
            return filtered ? obj("status", foundSession ? "not_playing" : "session_unavailable", "package", targetPackage)
                : obj("status", "not_playing");
        } catch (SecurityException denied) {
            throw new IOException(context.getString(R.string.now_playing_permission_required), denied);
        }
    }

    private static String playbackStateName(PlaybackState state) {
        if (state == null) return "unknown";
        return switch (state.getState()) {
            case PlaybackState.STATE_PLAYING -> "playing";
            case PlaybackState.STATE_PAUSED -> "paused";
            case PlaybackState.STATE_STOPPED -> "stopped";
            case PlaybackState.STATE_NONE -> "none";
            case PlaybackState.STATE_BUFFERING -> "buffering";
            case PlaybackState.STATE_CONNECTING -> "connecting";
            case PlaybackState.STATE_ERROR -> "error";
            default -> "other";
        };
    }

    static void controlMedia(Context context, String packageName, String operation,
                             PhoneUseService.ActionPermission permission) throws IOException {
        if (packageName.isBlank()) throw new IOException(context.getString(R.string.phone_external_invalid_request));
        MediaCommand command = Arrays.stream(MediaCommand.values()).filter(candidate -> candidate.name.equals(operation)).findFirst()
            .orElseThrow(() -> new IOException(context.getString(R.string.phone_external_invalid_request)));
        MediaController target = null;
        for (MediaController session : mediaSessions(context)) {
            if (!packageName.equals(session.getPackageName())) continue;
            if (target != null) throw new IOException(context.getString(R.string.phone_media_sessions_ambiguous));
            target = session;
        }
        if (target == null || !command.available(target.getPlaybackState()))
            throw new IOException(context.getString(R.string.phone_media_control_unavailable));
        MediaController.TransportControls controls = target.getTransportControls();
        requireMediaAccess(context);
        permission.check();
        command.dispatch.accept(controls);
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

    record WorkspaceFile(Uri uri, String mime) {}

    private static void validateWorkspaceFile(Context context, WorkspaceFile item) throws IOException {
        Uri file = item.uri();
        String authority = file.getAuthority();
        if (!ContentResolver.SCHEME_CONTENT.equals(file.getScheme()) || authority == null ||
                (!authority.equals(WorkspaceFileProvider.authority(context)) &&
                    context.checkUriPermission(file, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        != PackageManager.PERMISSION_GRANTED))
            throw new IOException(context.getString(R.string.phone_file_invalid));
        String mime = item.mime();
        if (!(DOCUMENT_MIME_TYPES.contains(mime) || mime.matches("(text|image|audio|video)/[a-z0-9][a-z0-9.+_-]*")))
            throw new IOException(context.getString(R.string.phone_file_unsupported));
    }

    static void handoffWorkspaceFiles(Context context, List<WorkspaceFile> files, boolean share,
                                      PhoneUseService.ActionPermission permission) throws IOException {
        if (files.isEmpty() || (!share && files.size() != 1)) throw new IOException(context.getString(R.string.phone_file_invalid));
        for (WorkspaceFile item : files) validateWorkspaceFile(context, item);
        WorkspaceFile first = files.get(0);
        Intent intent;
        if (share) {
            ClipData clips = ClipData.newRawUri("", first.uri());
            Intent target;
            if (files.size() == 1) {
                target = new Intent(Intent.ACTION_SEND).setType(first.mime()).putExtra(Intent.EXTRA_STREAM, first.uri());
            } else {
                ArrayList<Uri> uris = new ArrayList<>(files.size());
                uris.add(first.uri());
                for (WorkspaceFile item : files.subList(1, files.size())) {
                    uris.add(item.uri());
                    clips.addItem(new ClipData.Item(item.uri()));
                }
                target = new Intent(Intent.ACTION_SEND_MULTIPLE).setType(commonShareMime(files))
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            }
            target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).setClipData(clips);
            intent = Intent.createChooser(target, null).putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false);
        } else {
            intent = new Intent(Intent.ACTION_VIEW).setDataAndType(first.uri(), first.mime()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        permission.check();
        launch(context, intent, share ? R.string.phone_share_file_unavailable : R.string.phone_file_unavailable);
    }

    private static String commonShareMime(List<WorkspaceFile> files) {
        String mime = files.get(0).mime();
        if (files.stream().allMatch(file -> file.mime().equals(mime))) return mime;
        String family = mime.substring(0, mime.indexOf('/') + 1);
        return files.stream().allMatch(file -> file.mime().startsWith(family)) ? family + "*" : "*/*";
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
