package dev.mobilecodex.app;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import java.io.IOException;

public final class AssistantEntryActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            if (!Intent.ACTION_ASSIST.equals(getIntent().getAction())) return;
            KeyguardManager keyguard = getSystemService(KeyguardManager.class);
            if (keyguard != null && keyguard.isKeyguardLocked()) return;
            try {
                PhoneUseService.requireUnlocked(this);
            } catch (IOException locked) {
                return;
            }
            try {
                PhoneUseService.showFloatingChat(true);
            } catch (Exception unavailable) {
                Toast.makeText(this, unavailable.getMessage(), Toast.LENGTH_LONG).show();
                startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } finally {
            // The request must target the app the user was using before invoking Assist.
            finish();
        }
    }
}
