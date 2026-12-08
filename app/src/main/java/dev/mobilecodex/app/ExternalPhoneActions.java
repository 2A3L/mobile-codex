package dev.mobilecodex.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import dev.mobilecodex.app.core.WorkspacePath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

final class ExternalPhoneActions {
    private ExternalPhoneActions() {}

    @FunctionalInterface
    interface Operation {
        JSONObject run(BooleanSupplier cancelled) throws Exception;
    }

    record Plan(String title, String preview, String confirmLabel, String fingerprint,
                boolean microphone, Operation operation) {}

    static JSONObject status(Context context) {
        return obj("mailConfigured", AssistantIntegrationsSettings.mailConfigured(context),
            "musicConfigured", AssistantIntegrationsSettings.musicConfigured(context),
            "microphoneGranted", microphoneGranted(context));
    }

    static boolean microphoneGranted(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static Plan prepare(Context context, String tool, JSONObject args) throws Exception {
        if (tool.equals("mobile_phone_recognize_music")) {
            if (args.length() != 0) throw new IOException(context.getString(R.string.phone_external_invalid_request));
            String token = AssistantIntegrationsSettings.musicToken(context);
            if (token.isBlank()) throw new IOException(context.getString(R.string.phone_external_music_setup));
            if (!microphoneGranted(context)) throw new IOException(context.getString(R.string.phone_external_microphone_setup));
            return new Plan(context.getString(R.string.phone_external_music_title),
                context.getString(R.string.phone_external_music_preview),
                context.getString(R.string.phone_external_music_confirm), tool, true, cancelled -> {
                    if (!token.equals(AssistantIntegrationsSettings.musicToken(context)))
                        throw new IOException(context.getString(R.string.phone_external_settings_changed));
                    return SongRecognition.recognize(context, token, cancelled);
                });
        }

        if (!tool.equals("mobile_phone_send_email") || args.length() != 3 || !(args.opt("recipient") instanceof String)
                || !(args.opt("subject") instanceof String) || !(args.opt("body") instanceof String))
            throw new IOException(context.getString(R.string.phone_external_invalid_request));
        String recipient = args.getString("recipient"), subject = args.getString("subject"), body = args.getString("body");
        SmtpMailSender.validateMessage(recipient, subject, body);
        AssistantIntegrationsSettings.Mail account = AssistantIntegrationsSettings.mail(context);
        if (account == null) throw new IOException(context.getString(R.string.phone_external_mail_setup));
        SmtpMailSender.validateAccount(account.host(), account.port(), account.username(), account.credential());
        String hash = WorkspacePath.hash(obj("recipient", recipient, "subject", subject, "body",
            body.replace("\r\n", "\n")).toString().getBytes(StandardCharsets.UTF_8));
        return new Plan(context.getString(R.string.phone_external_mail_title),
            context.getString(R.string.phone_external_mail_preview, account.username(), account.host(), account.port(), recipient,
                subject, body, context.getString(account.startTls() ? R.string.assistant_smtp_starttls : R.string.assistant_smtp_implicit_tls)),
            context.getString(R.string.phone_external_mail_confirm), tool + ":" + hash, false, cancelled -> {
                if (!account.equals(AssistantIntegrationsSettings.mail(context)))
                    throw new IOException(context.getString(R.string.phone_external_settings_changed));
                return SmtpMailSender.send(account.host(), account.port(), account.startTls(), account.username(), account.credential(),
                    recipient, subject, body, cancelled);
            });
    }
}
