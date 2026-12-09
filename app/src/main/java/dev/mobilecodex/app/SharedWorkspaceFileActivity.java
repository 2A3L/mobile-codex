package dev.mobilecodex.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Process;
import android.provider.OpenableColumns;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.content.IntentCompat;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SharedWorkspaceFileActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private CancellationSignal pending;
    private Button save;
    private TextView status, path;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        card.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(status);
        path = new TextView(this);
        path.setTextIsSelectable(true);
        path.setVisibility(View.GONE);
        card.addView(path);
        save = new Button(this);
        save.setText(R.string.phone_shared_file_save);
        save.setFilterTouchesWhenObscured(true);
        if (Build.VERSION.SDK_INT >= 34) save.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_NO);
        save.setOnTouchListener((view, event) -> (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
        card.addView(save);
        Button close = new Button(this);
        close.setText(R.string.phone_shared_audio_close);
        close.setOnClickListener(view -> finish());
        card.addView(close);
        setContentView(card);
        String saved = state == null ? null : state.getString("savedPath");
        if (saved != null) { showSaved(saved); return; }
        try {
            Uri uri = sharedUri(this, getIntent());
            status.setText(R.string.phone_shared_file_ready);
            save.setOnClickListener(view -> save(uri));
        } catch (IOException | RuntimeException invalid) {
            status.setText(R.string.phone_shared_file_invalid);
            save.setVisibility(View.GONE);
        }
    }

    static Uri sharedUri(Context context, Intent intent) throws IOException {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction()) ||
                (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0)
            throw new IOException(context.getString(R.string.phone_shared_file_invalid));
        Uri file = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class);
        ClipData clip = intent.getClipData();
        if (clip != null) {
            if (clip.getItemCount() != 1 || clip.getItemAt(0).getIntent() != null)
                throw new IOException(context.getString(R.string.phone_shared_file_invalid));
            Uri item = clip.getItemAt(0).getUri();
            if (!intent.hasExtra(Intent.EXTRA_STREAM)) file = item;
            else if (file == null || !file.equals(item)) throw new IOException(context.getString(R.string.phone_shared_file_invalid));
        }
        requireRead(context, file);
        if (intent.getData() != null && !file.equals(intent.getData()))
            throw new IOException(context.getString(R.string.phone_shared_file_invalid));
        return file;
    }

    private static void requireRead(Context context, Uri file) throws IOException {
        String authority = file == null ? null : file.getAuthority();
        String provider = authority == null ? "" : authority.substring(authority.lastIndexOf('@') + 1);
        if (provider.isEmpty() || !ContentResolver.SCHEME_CONTENT.equals(file.getScheme()) ||
                provider.equals(context.getPackageName()) || provider.startsWith(context.getPackageName() + ".") ||
                context.checkUriPermission(file, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    != PackageManager.PERMISSION_GRANTED)
            throw new IOException(context.getString(R.string.phone_shared_file_invalid));
    }

    private void save(Uri file) {
        if (pending != null || !hasWindowFocus() || isFinishing() || !save.isShown()) return;
        try { PhoneUseService.requireUnlocked(this); requireRead(this, file); }
        catch (IOException invalid) { status.setText(R.string.phone_shared_file_invalid); return; }
        CancellationSignal request = new CancellationSignal();
        pending = request;
        save.setEnabled(false);
        status.setText(R.string.phone_shared_file_saving);
        MobileCodexApp app = (MobileCodexApp) getApplication();
        io.execute(() -> {
            try {
                PhoneUseService.requireUnlocked(this);
                String name = displayName(file, request);
                requireRead(this, file);
                try (var descriptor = getContentResolver().openAssetFileDescriptor(file, "r", request)) {
                    if (descriptor == null) throw new IOException(getString(R.string.phone_shared_file_error));
                    try (var input = descriptor.createInputStream()) {
                        String result = app.engine().documents.saveSharedFile(input, name, request::isCanceled, () -> {
                            PhoneUseService.requireUnlocked(app);
                            requireRead(app, file);
                        });
                        runOnUiThread(() -> {
                            if ((pending == request || pending == null) && !isFinishing() && !isDestroyed()) showSaved(result);
                        });
                    }
                }
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (pending != request || isFinishing()) return;
                    pending = null;
                    status.setText(getString(R.string.phone_shared_file_too_large).equals(failure.getMessage())
                        ? R.string.phone_shared_file_too_large : R.string.phone_shared_file_error);
                    save.setEnabled(true);
                });
            }
        });
    }

    private String displayName(Uri file, CancellationSignal request) {
        try (Cursor cursor = getContentResolver().query(file, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null, request)) {
            return cursor != null && cursor.moveToFirst() && !cursor.isNull(0) ? cursor.getString(0) : "file";
        }
    }

    private void showSaved(String result) {
        pending = null;
        status.setText(R.string.phone_shared_file_saved);
        path.setText(result);
        path.setVisibility(View.VISIBLE);
        save.setVisibility(View.GONE);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (path.getVisibility() == View.VISIBLE) state.putString("savedPath", path.getText().toString());
        super.onSaveInstanceState(state);
    }

    @Override protected void onStop() {
        CancellationSignal request = pending;
        pending = null;
        if (request != null) {
            request.cancel();
            status.setText(R.string.phone_shared_file_ready);
            save.setEnabled(true);
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }
}
