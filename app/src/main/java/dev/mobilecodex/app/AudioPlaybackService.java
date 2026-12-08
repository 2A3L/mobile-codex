package dev.mobilecodex.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.core.content.ContextCompat;
import dev.mobilecodex.app.core.ToolCatalog;

import org.json.JSONObject;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static dev.mobilecodex.app.core.Json.obj;

/** Plays a single, explicitly selected Android document. All playback state belongs to the main thread. */
public final class AudioPlaybackService extends Service {
    private static final int NOTIFICATION_ID = 27;
    private static final int STOP_ICON = android.R.drawable.ic_menu_close_clear_cancel;
    private static final String CHANNEL = "assistant-audio";
    private static final String STOP = "dev.mobilecodex.app.STOP_DOCUMENT_AUDIO";
    private static final AudioAttributes AUDIO = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).build();

    @FunctionalInterface interface StartPermission { void check() throws Exception; }
    private record Request(String id, Intent source, String title, PhoneUseService.CliConsent consent,
                           boolean externalFallback, CompletableFuture<JSONObject> result, StartPermission permission) { }
    private static Request pending;
    private static AudioPlaybackService running;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor(work -> new Thread(work, "audio-document"));
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { finish(current, stopped(), startId); }
    };

    private Request current;
    private int startId;
    private MediaPlayer player;
    private MediaSession session;
    private AudioFocusRequest focus;
    private CancellationSignal opening;
    private Runnable verify;
    private boolean started;

    static boolean request(Context context, PhoneUseService.CliConsent consent, Intent source, String title,
                           boolean externalFallback, CompletableFuture<JSONObject> result, StartPermission permission) throws Exception {
        permission.check();
        Request request = new Request(UUID.randomUUID().toString(), source,
            title.isBlank() ? context.getString(R.string.phone_audio_playback_title) : title, consent,
            externalFallback, result, permission);
        Request previous = pending;
        pending = request;
        try {
            context.startForegroundService(new Intent(context, AudioPlaybackService.class).putExtra("requestId", request.id()));
        } catch (IllegalStateException | SecurityException unavailable) {
            pending = previous;
            return false;
        }
        if (previous != null) previous.result().completeExceptionally(new IOException(context.getString(R.string.phone_audio_start_cancelled)));
        result.whenComplete((value, error) -> {
            if (error != null) new Handler(Looper.getMainLooper()).post(() -> {
                if (pending == request) pending = null;
                if (running != null) running.finish(request, error, running.startId);
            });
        });
        return true;
    }

    static void stopForControl(PhoneUseService owner) {
        if (pending != null && revokedBy(pending, owner)) {
            Request request = pending;
            pending = null;
            request.result().completeExceptionally(new IOException(owner.getString(R.string.phone_audio_start_cancelled)));
        }
        AudioPlaybackService service = running;
        if (service != null && service.current != null && revokedBy(service.current, owner))
            service.finish(service.current, service.stopped(), service.startId);
    }

    private static boolean revokedBy(Request request, PhoneUseService owner) {
        var consent = request.consent();
        if (consent == null || consent.service() != owner) return false;
        try { consent.check(); return false; }
        catch (IOException | IllegalStateException revoked) { return true; }
    }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        ContextCompat.registerReceiver(this, noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        startId = id;
        String requestId = intent == null ? "" : intent.getStringExtra("requestId");
        if (intent != null && STOP.equals(intent.getAction())) {
            if (current != null && current.id().equals(requestId)) finish(current, stopped(), id);
            else if (current == null) stopSelf(id);
            return START_NOT_STICKY;
        }
        if (pending == null || !pending.id().equals(requestId)) {
            if (current == null) {
                // A foreground start can arrive after its caller has cancelled.
                try { promote(baseNotification().setContentTitle(getString(R.string.phone_audio_playback_title)).build()); }
                catch (RuntimeException unavailable) { /* The start may already have been revoked by Android. */ }
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(id);
            }
            return START_NOT_STICKY;
        }
        Request request = pending;
        pending = null;
        release(stopped());
        current = request;
        try {
            promote(notification(request));
            checkStart(request);
            CancellationSignal signal = new CancellationSignal();
            opening = signal;
            reader.execute(() -> openSource(request, signal));
        } catch (Exception failure) {
            finish(request, failure, id);
        }
        return START_NOT_STICKY;
    }

    private Notification notification(Request request) {
        session = new MediaSession(this, "MobileCodexDocument");
        session.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, request.title()).build());
        session.setCallback(new MediaSession.Callback() {
            @Override public void onStop() { finish(request, stopped(), startId); }
            @Override public void onCustomAction(String action, android.os.Bundle extras) {
                if (STOP.equals(action)) onStop();
            }
        });
        updateSession(PlaybackState.STATE_BUFFERING, 0);
        session.setActive(true);
        Intent stop = new Intent(this, AudioPlaybackService.class).setAction(STOP)
            .setData(Uri.parse("mobilecodex://document-audio/" + request.id())).putExtra("requestId", request.id());
        PendingIntent stopIntent = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        return baseNotification().setContentTitle(request.title()).setContentText(getString(R.string.phone_audio_playback_title))
            .addAction(new Notification.Action.Builder(Icon.createWithResource(this, STOP_ICON),
                getString(R.string.phone_audio_playback_stop), stopIntent).build())
            .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0))
            .build();
    }

    private Notification.Builder baseNotification() {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL,
            getString(R.string.phone_audio_playback_title), NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.notification_icon)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT);
    }

    private void promote(Notification notification) {
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    }

    private void updateSession(int state, int position) {
        session.setPlaybackState(new PlaybackState.Builder().setActions(PlaybackState.ACTION_STOP)
            .addCustomAction(STOP, getString(R.string.phone_audio_playback_stop), STOP_ICON)
            .setState(state, position, state == PlaybackState.STATE_PLAYING ? 1f : 0f).build());
    }

    private void openSource(Request request, CancellationSignal signal) {
        try {
            Uri uri = request.source().getData();
            signal.throwIfCanceled();
            if (!request.externalFallback()) {
                PhoneIntegrations.requireAudioGrant(this, uri);
                PhoneIntegrations.requireAudioType(this, uri);
                signal.throwIfCanceled();
                PhoneIntegrations.requireAudioGrant(this, uri);
            }
            AssetFileDescriptor source = getContentResolver().openAssetFileDescriptor(uri, "r", signal);
            main.post(() -> prepare(request, source));
        } catch (IOException | RuntimeException failure) {
            main.post(() -> failMedia(request));
        }
    }

    private void prepare(Request request, AssetFileDescriptor descriptor) {
        try (AssetFileDescriptor source = descriptor) {
            if (current != request) return;
            opening = null;
            checkStart(request);
            if (source == null) throw new IOException(getString(R.string.phone_audio_playback_error));
            player = new MediaPlayer();
            player.setAudioAttributes(AUDIO);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setDataSource(source);
            player.setOnPreparedListener(ready -> begin(request));
            player.setOnErrorListener((media, what, extra) -> {
                if (request.externalFallback() && !started
                    && (what == MediaPlayer.MEDIA_ERROR_UNSUPPORTED || extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED))
                    fallback(request);
                else failMedia(request);
                return true;
            });
            player.setOnCompletionListener(done -> {
                if (current != request) return;
                try {
                    if (!request.result().isDone()) {
                        checkStart(request);
                        int duration = done.getDuration();
                        if (duration <= 0) throw new IOException(getString(R.string.phone_audio_playback_error));
                        respond(request, "completed", duration);
                    }
                    finish(request, null, startId);
                } catch (Exception failure) { finish(request, failure, startId); }
            });
            player.prepareAsync();
        } catch (Exception failure) { finish(request, failure, startId); }
    }

    private void begin(Request request) {
        if (current != request) return;
        try {
            checkStart(request);
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(AUDIO)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> { if (change < 0) finish(request, stopped(), startId); }, main).build();
            if (getSystemService(AudioManager.class).requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                throw new IOException(getString(R.string.phone_audio_playback_error));
            Object startLock = request.consent() == null ? this : request.consent().service();
            synchronized (startLock) {
                checkStart(request);
                player.start();
                started = true;
            }
            verify = () -> verifyProgress(request);
            main.post(verify);
        } catch (Exception failure) { finish(request, failure, startId); }
    }

    private void verifyProgress(Request request) {
        if (current != request) return;
        try {
            checkStart(request);
            int position = player.getCurrentPosition();
            if (position > 0 && player.isPlaying()) {
                updateSession(PlaybackState.STATE_PLAYING, position);
                respond(request, "playing", position);
            } else main.postDelayed(verify, 80);
        } catch (Exception failure) { finish(request, failure, startId); }
    }

    private void respond(Request request, String status, int position) {
        request.result().complete(ToolCatalog.result(true, obj("status", status, "title", request.title(),
            "positionMs", position, "source", "device_player").toString()));
    }

    private void checkStart(Request request) throws Exception {
        if (request.result().isDone()) throw stopped();
        request.permission().check();
    }

    private IOException stopped() { return new IOException(getString(R.string.phone_audio_start_cancelled)); }

    private void failMedia(Request request) {
        finish(request, new IOException(getString(R.string.phone_audio_playback_error)), startId);
    }

    private void fallback(Request request) {
        if (current != request) return;
        try {
            synchronized (request.consent().service()) {
                checkStart(request);
                JSONObject dispatched = PhoneIntegrations.openExternalAudioPlayer(request.consent().service(), request.source());
                request.result().complete(ToolCatalog.result(true, dispatched.toString()));
            }
            finish(request, null, startId);
        } catch (Exception failure) { finish(request, failure, startId); }
    }

    private void finish(Request request, Throwable error, int id) {
        if (request == null || request != current) return;
        release(error);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(id);
    }

    private void release(Throwable error) {
        Request previous = current;
        current = null;
        started = false;
        if (opening != null) { opening.cancel(); opening = null; }
        if (verify != null) { main.removeCallbacks(verify); verify = null; }
        if (player != null) { player.release(); player = null; }
        if (focus != null) { getSystemService(AudioManager.class).abandonAudioFocusRequest(focus); focus = null; }
        if (session != null) { session.release(); session = null; }
        if (previous != null && !previous.result().isDone())
            previous.result().completeExceptionally(error == null ? stopped() : error);
    }

    @Override public void onDestroy() {
        if (running == this) running = null;
        release(stopped());
        unregisterReceiver(noisy);
        reader.shutdownNow();
        super.onDestroy();
    }
}
