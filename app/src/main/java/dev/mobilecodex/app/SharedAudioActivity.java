package dev.mobilecodex.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.IntentCompat;

import dev.mobilecodex.app.core.Json;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/** Confirms delivery from Android's sharesheet before handing a single URI to the local player. */
public final class SharedAudioActivity extends Activity {
    private static final long START_TIMEOUT_MS = 12_000;
    private PhoneUseService.CliConsent consentAtEntry;
    private CompletableFuture<JSONObject> playback;
    private TextView status;
    private Button play;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        consentAtEntry = PhoneUseService.activeConsent();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        card.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(status);
        play = new Button(this);
        play.setText(R.string.phone_shared_audio_play);
        play.setFilterTouchesWhenObscured(true);
        // The touch filter makes this plain playback control sensitive by default on Android 14+.
        if (Build.VERSION.SDK_INT >= 34) play.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_NO);
        play.setOnTouchListener((view, event) -> (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
        card.addView(play);
        Button close = new Button(this);
        close.setText(R.string.phone_shared_audio_close);
        close.setOnClickListener(view -> finish());
        card.addView(close);
        setContentView(card);
        try {
            Uri uri = sharedUri(this, getIntent());
            status.setText(R.string.phone_shared_audio_ready);
            play.setOnClickListener(view -> play(uri));
        } catch (IOException | RuntimeException invalid) {
            status.setText(R.string.phone_shared_audio_invalid);
            play.setVisibility(View.GONE);
        }
    }

    static Uri sharedUri(Context context, Intent intent) throws IOException {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction()) || intent.getType() == null
            || !intent.getType().startsWith("audio/") || (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0)
            throw new IOException(context.getString(R.string.phone_shared_audio_invalid));
        Uri uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class);
        PhoneIntegrations.requireAudioGrant(context, uri);
        ClipData clip = intent.getClipData();
        if (clip != null && (clip.getItemCount() != 1 || !uri.equals(clip.getItemAt(0).getUri())))
            throw new IOException(context.getString(R.string.phone_shared_audio_invalid));
        return uri;
    }

    private void play(Uri uri) {
        if (playback != null || !hasWindowFocus() || isFinishing()) return;
        Context app = getApplicationContext();
        PhoneUseService.CliConsent consent = consentAtEntry == null ? PhoneUseService.activeConsent() : consentAtEntry;
        long deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS;
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        playback = result;
        play.setEnabled(false);
        status.setText(R.string.phone_shared_audio_opening);
        Runnable timeout = () -> result.cancel(false);
        status.postDelayed(timeout, START_TIMEOUT_MS);
        result.whenComplete((value, error) -> runOnUiThread(() -> {
            status.removeCallbacks(timeout);
            if (isFinishing() || isDestroyed()) return;
            if (error == null) {
                String text = value.optJSONArray("contentItems").optJSONObject(0).optString("text");
                status.setText("completed".equals(Json.parse(text).optString("status"))
                    ? R.string.phone_shared_audio_completed : R.string.phone_shared_audio_playing);
            } else {
                status.setText(R.string.phone_audio_playback_error);
            }
        }));
        AudioPlaybackService.StartPermission permission = () -> {
            if (result.isDone() || SystemClock.elapsedRealtime() >= deadline)
                throw new IOException(app.getString(R.string.phone_audio_start_cancelled));
            if (consent != null) consent.check();
            PhoneUseService.requireUnlocked(app);
            PhoneIntegrations.requireAudioGrant(app, uri);
        };
        try {
            if (!AudioPlaybackService.request(app, consent, new Intent().setData(uri), "", false, result, permission))
                throw new IOException(getString(R.string.phone_audio_unavailable));
        } catch (Exception blocked) { result.completeExceptionally(blocked); }
    }

    @Override protected void onPause() {
        if (playback != null) playback.cancel(false);
        super.onPause();
    }
}
