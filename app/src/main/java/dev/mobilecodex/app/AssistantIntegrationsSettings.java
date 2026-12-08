package dev.mobilecodex.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.util.AtomicFile;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

final class AssistantIntegrationsSettings {
    private static final String MAIL = "smtp";
    private static final String MUSIC = "audd";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int MAX_BYTES = 8192;
    private static final byte VERSION = 1;
    private static volatile WeakReference<AlertDialog> editor = new WeakReference<>(null);

    private AssistantIntegrationsSettings() {}

    record Mail(String host, int port, boolean startTls, String username, String credential) {
        @Override public String toString() { return "Mail settings"; }
    }

    static Mail mail(Context context) {
        try {
            JSONObject saved = new JSONObject(read(context, MAIL));
            Mail account = new Mail(saved.getString("host"), saved.getInt("port"), saved.optBoolean("startTls"),
                saved.getString("username"), saved.getString("credential"));
            SmtpMailSender.validateAccount(account.host(), account.port(), account.username(), account.credential());
            return account;
        } catch (Exception unavailable) { return null; }
    }

    static String musicToken(Context context) {
        try { return checkedMusicToken(read(context, MUSIC)); }
        catch (Exception unavailable) { return ""; }
    }

    static boolean mailConfigured(Context context) { return mail(context) != null; }
    static boolean musicConfigured(Context context) { return !musicToken(context).isEmpty(); }
    static boolean editing() {
        AlertDialog dialog = editor.get();
        Activity owner = dialog == null ? null : dialog.getOwnerActivity();
        return owner != null && !owner.isFinishing() && !owner.isDestroyed() && dialog.isShowing();
    }

    static void showMail(Activity activity, Runnable changed) {
        Mail existing = mail(activity);
        Form form = new Form(activity, R.string.assistant_smtp_description);
        EditText host = form.field(R.string.assistant_smtp_host, InputType.TYPE_TEXT_VARIATION_URI,
            existing == null ? "" : existing.host());
        CheckBox startTls = new CheckBox(activity);
        startTls.setText(R.string.assistant_smtp_starttls);
        startTls.setChecked(existing != null && existing.startTls());
        form.content.addView(startTls);
        EditText port = form.field(R.string.assistant_smtp_port, InputType.TYPE_CLASS_NUMBER,
            existing == null ? "465" : Integer.toString(existing.port()));
        startTls.setOnCheckedChangeListener((view, checked) -> {
            if (port.getText().toString().strip().equals(checked ? "465" : "587"))
                port.setText(checked ? "587" : "465");
        });
        EditText username = form.field(R.string.assistant_smtp_username, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            existing == null ? "" : existing.username());
        EditText credential = form.secret(R.string.assistant_smtp_credential, existing != null);
        form.show(R.string.assistant_smtp_title, MAIL, changed, () -> {
            Mail account;
            try {
                account = updatedMail(host.getText().toString().strip(), Integer.parseInt(port.getText().toString().strip()),
                    startTls.isChecked(), username.getText().toString().strip(), credential.getText().toString(), existing);
            } catch (IOException | NumberFormatException invalid) {
                form.error(R.string.assistant_smtp_invalid);
                return false;
            }
            write(activity, MAIL, obj("host", account.host(), "port", account.port(), "startTls", account.startTls(),
                "username", account.username(), "credential", account.credential()).toString());
            return true;
        });
    }

    static void showMusic(Activity activity, Runnable changed) {
        Form form = new Form(activity, R.string.assistant_audd_description);
        boolean configured = musicConfigured(activity);
        EditText token = form.secret(R.string.assistant_audd_token, configured);
        form.show(R.string.assistant_audd_title, MUSIC, changed, () -> {
            if (configured && token.length() == 0) return true;
            String value;
            try { value = checkedMusicToken(token.getText().toString().strip()); }
            catch (IOException invalid) { form.error(R.string.assistant_audd_invalid); return false; }
            write(activity, MUSIC, value);
            return true;
        });
    }

    static Mail updatedMail(String host, int port, boolean startTls, String username, String credential, Mail existing) throws IOException {
        if (credential.isEmpty() && existing != null && existing.host().equalsIgnoreCase(host)
                && existing.port() == port && existing.startTls() == startTls && existing.username().equals(username))
            credential = existing.credential();
        SmtpMailSender.validateAccount(host, port, username, credential);
        return new Mail(host, port, startTls, username, credential);
    }

    static String checkedMusicToken(String token) throws IOException {
        if (!token.matches("[!-~]{1,512}")) throw new IOException("Invalid music recognition token.");
        return token;
    }

    private static AtomicFile file(Context context, String binding) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "assistant-" + binding));
    }

    private static KeyStore keyStore() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    private static String alias(String binding) { return "mobile-codex.assistant." + binding; }

    private static SecretKey encryptionKey(String binding, boolean create) throws GeneralSecurityException, IOException {
        SecretKey current = (SecretKey) keyStore().getKey(alias(binding), null);
        if (current != null) return current;
        if (!create) throw new GeneralSecurityException("Integration key unavailable.");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias(binding),
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }

    private static synchronized String read(Context context, String binding) throws GeneralSecurityException, IOException {
        byte[] sealed = readSealed(file(context, binding));
        byte[] clear = decrypt(encryptionKey(binding, false), binding, sealed);
        try { return new String(clear, StandardCharsets.UTF_8); }
        finally { Arrays.fill(clear, (byte) 0); }
    }

    private static synchronized void write(Context context, String binding, String value) throws GeneralSecurityException, IOException {
        byte[] clear = value.getBytes(StandardCharsets.UTF_8);
        byte[] sealed;
        try { sealed = encrypt(encryptionKey(binding, true), binding, clear); }
        finally { Arrays.fill(clear, (byte) 0); }
        AtomicFile target = file(context, binding);
        FileOutputStream output = target.startWrite();
        try { output.write(sealed); }
        catch (IOException e) { target.failWrite(output); throw e; }
        target.finishWrite(output);
        if (!Arrays.equals(sealed, readSealed(target))) throw new IOException("Integration settings were not saved.");
    }

    private static byte[] readSealed(AtomicFile target) throws IOException {
        try (FileInputStream input = target.openRead()) {
            ByteArrayOutputStream sealed = new ByteArrayOutputStream();
            byte[] block = new byte[1024];
            for (int size; (size = input.read(block)) != -1;) {
                if (sealed.size() + size > MAX_BYTES) throw new IOException("Invalid credential format.");
                sealed.write(block, 0, size);
            }
            return sealed.toByteArray();
        }
    }

    private static synchronized void clear(Context context, String binding) throws GeneralSecurityException, IOException {
        keyStore().deleteEntry(alias(binding));
        file(context, binding).delete();
    }

    static byte[] encrypt(SecretKey key, String binding, byte[] clear) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(binding.getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        byte[] body = cipher.doFinal(clear);
        if (iv.length != IV_BYTES || 1 + iv.length + body.length > MAX_BYTES)
            throw new GeneralSecurityException("Invalid credential size.");
        byte[] sealed = new byte[1 + iv.length + body.length];
        sealed[0] = VERSION;
        System.arraycopy(iv, 0, sealed, 1, iv.length);
        System.arraycopy(body, 0, sealed, 1 + iv.length, body.length);
        return sealed;
    }

    static byte[] decrypt(SecretKey key, String binding, byte[] sealed) throws GeneralSecurityException {
        if (sealed.length < 1 + IV_BYTES + 16 || sealed.length > MAX_BYTES || sealed[0] != VERSION)
            throw new GeneralSecurityException("Invalid credential format.");
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, sealed, 1, IV_BYTES));
        cipher.updateAAD(binding.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(sealed, 1 + IV_BYTES, sealed.length - 1 - IV_BYTES);
    }

    @FunctionalInterface
    private interface Save { boolean apply() throws GeneralSecurityException, IOException; }

    private static final class Form {
        final Activity activity;
        final ScrollView scroll;
        final LinearLayout content;
        final TextView error;
        EditText secret;

        Form(Activity activity, int description) {
            this.activity = activity;
            scroll = new ScrollView(activity);
            content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
            content.setPadding(pad, pad / 2, pad, 0);
            content.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            scroll.addView(content);
            TextView info = new TextView(activity);
            info.setText(description);
            content.addView(info);
            error = new TextView(activity);
            error.setVisibility(View.GONE);
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }

        EditText field(int name, int type, String value) {
            TextView label = new TextView(activity);
            label.setText(name);
            int margin = Math.round(10 * activity.getResources().getDisplayMetrics().density);
            label.setPadding(0, margin, 0, 0);
            content.addView(label);
            EditText input = new EditText(activity);
            input.setId(View.generateViewId());
            input.setSingleLine(true);
            input.setInputType((type & InputType.TYPE_MASK_CLASS) == 0 ? InputType.TYPE_CLASS_TEXT | type : type);
            input.setText(value);
            input.setSaveEnabled(false);
            label.setLabelFor(input.getId());
            content.addView(input);
            return input;
        }

        EditText secret(int label, boolean configured) {
            secret = field(label, InputType.TYPE_TEXT_VARIATION_PASSWORD, "");
            if (configured) secret.setHint(R.string.assistant_credential_saved);
            return secret;
        }

        void error(int message) {
            error.setText(message);
            error.setVisibility(View.VISIBLE);
            scroll.smoothScrollTo(0, content.getHeight());
        }

        void show(int title, String binding, Runnable changed, Save save) {
            if (editing()) return;
            content.addView(error);
            var builder = new AlertDialog.Builder(activity).setTitle(title).setView(scroll)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.assistant_config_save, null);
            if (file(activity, binding).getBaseFile().exists()) builder.setNeutralButton(R.string.assistant_config_clear, null);
            AlertDialog dialog = builder.create();
            dialog.setOwnerActivity(activity);
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.setOnDismissListener(ignored -> {
                secret.getText().clear();
                if (editor.get() == dialog) editor.clear();
            });
            editor = new WeakReference<>(dialog);
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(ignored -> {
                try { if (!save.apply()) return; }
                catch (Exception failure) { error(R.string.assistant_config_write_failed); return; }
                dialog.dismiss();
                changed.run();
            });
            View remove = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            if (remove != null) remove.setOnClickListener(ignored -> {
                try { clear(activity, binding); }
                catch (Exception failure) { error(R.string.assistant_config_clear_failed); return; }
                dialog.dismiss();
                changed.run();
            });
        }
    }
}
