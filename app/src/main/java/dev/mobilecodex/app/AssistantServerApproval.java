package dev.mobilecodex.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.Set;

import static dev.mobilecodex.app.core.Json.obj;

final class AssistantServerApproval {
    static final String COMMAND = "item/commandExecution/requestApproval";
    static final String PERMISSIONS = "item/permissions/requestApproval";
    static final String FILE_CHANGE = "item/fileChange/requestApproval";
    static final int PREVIEW_LIMIT = 24_000;

    record Prompt(Engine.Approval approval, JSONObject accepted) {}

    private AssistantServerApproval() {}

    static boolean handles(String method) {
        return COMMAND.equals(method) || PERMISSIONS.equals(method) || FILE_CHANGE.equals(method) || AssistantQuestionForm.METHOD.equals(method);
    }

    static JSONObject declined(String method, JSONObject params) {
        if (AssistantQuestionForm.METHOD.equals(method)) return obj("answers", obj());
        if (PERMISSIONS.equals(method)) return obj("permissions", obj(), "scope", "turn");
        JSONArray decisions = params.optJSONArray("availableDecisions");
        if (COMMAND.equals(method) && decisions != null && !offers(decisions, "decline")) return obj("decision", "cancel");
        return obj("decision", "decline");
    }

    static Prompt prepare(Context context, String method, JSONObject params, JSONArray changes) throws JSONException {
        if (text(params, "itemId").isBlank()) return null;
        if (AssistantQuestionForm.METHOD.equals(method)) {
            AssistantQuestionForm form = AssistantQuestionForm.parse(params);
            return new Prompt(new Engine.Approval(context.getString(R.string.assistant_question_title),
                context.getString(R.string.assistant_question_sharing), context.getString(R.string.assistant_question_send),
                context.getString(android.R.string.cancel), form), null);
        }
        StringBuilder preview = new StringBuilder();
        String cwd = text(params, "cwd");
        if (!cwd.isBlank()) preview.append(context.getString(R.string.assistant_approval_directory, cwd)).append("\n\n");
        String environment = text(params, "environmentId");
        if (!environment.isBlank()) preview.append(context.getString(R.string.assistant_approval_environment, environment)).append("\n\n");

        int title;
        int button = R.string.assistant_approval_allow_once;
        JSONObject accepted = obj("decision", "accept");
        switch (method) {
            case COMMAND -> {
                if ((!params.has("kind") || "command".equals(params.opt("kind"))) && allowsCommandOnce(params)) {
                    JSONObject destination = params.optJSONObject("networkApprovalContext");
                    String command = text(params, "command");
                    if (destination != null) {
                        String host = text(destination, "host"), protocol = text(destination, "protocol");
                        if (host.isBlank() || !Set.of("http", "https", "socks5Tcp", "socks5Udp").contains(protocol)) return null;
                        title = R.string.assistant_approval_network;
                        preview.append(protocol).append(" · ").append(host).append("\n\n");
                    } else {
                        if (!params.isNull("networkApprovalContext") || command.isBlank()) return null;
                        title = R.string.assistant_approval_command;
                    }
                    if (!command.isBlank()) preview.append(command).append("\n\n");
                    if (!params.isNull("additionalPermissions")) {
                        JSONObject permissions = permissionProfile(params.optJSONObject("additionalPermissions"));
                        if (permissions == null) return null;
                        if (permissions.length() > 0) preview.append(context.getString(R.string.assistant_approval_permissions))
                            .append('\n').append(permissions.toString(2)).append("\n\n");
                    }
                } else return null;
            }
            case PERMISSIONS -> {
                JSONObject permissions = permissionProfile(params.optJSONObject("permissions"));
                if (permissions == null || permissions.length() == 0) return null;
                title = R.string.assistant_approval_permissions;
                button = R.string.assistant_approval_allow_turn;
                preview.append(permissions.toString(2)).append("\n\n");
                accepted = obj("permissions", permissions, "scope", "turn");
            }
            case FILE_CHANGE -> {
                if (changes == null || changes.length() == 0 || !params.isNull("grantRoot")) return null;
                title = R.string.assistant_approval_files;
                for (int i = 0; i < changes.length(); i++) {
                    JSONObject change = changes.optJSONObject(i);
                    if (change == null || text(change, "path").isBlank() || !(change.opt("diff") instanceof String) ||
                            change.optJSONObject("kind") == null) return null;
                    String kind = text(change.getJSONObject("kind"), "type");
                    if (!Set.of("add", "update", "delete").contains(kind)) return null;
                    preview.append(change.getJSONObject("kind")).append('\n').append(change.getString("path"))
                        .append('\n').append(change.getString("diff")).append("\n\n");
                    if (preview.length() > PREVIEW_LIMIT) return null;
                }
            }
            default -> { return null; }
        }

        String reason = text(params, "reason");
        if (!reason.isBlank()) preview.append(context.getString(R.string.assistant_approval_reason, reason));
        if (preview.length() > PREVIEW_LIMIT) return null;
        String displayed = visibleText(preview.toString());
        if (displayed.length() > PREVIEW_LIMIT) return null;
        String negative = "cancel".equals(declined(method, params).optString("decision"))
            ? context.getString(android.R.string.cancel) : context.getString(R.string.assistant_approval_decline);
        return new Prompt(new Engine.Approval(context.getString(title), displayed, context.getString(button), negative), accepted);
    }

    private static boolean allowsCommandOnce(JSONObject params) {
        if (params.isNull("availableDecisions")) return true;
        return offers(params.optJSONArray("availableDecisions"), "accept");
    }

    private static boolean offers(JSONArray decisions, String value) {
        if (decisions == null) return false;
        for (int i = 0; i < decisions.length(); i++) if (value.equals(decisions.opt(i))) return true;
        return false;
    }

    private static JSONObject permissionProfile(JSONObject profile) throws JSONException {
        if (profile == null) return null;
        JSONObject result = new JSONObject();
        for (var keys = profile.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!Set.of("network", "fileSystem").contains(key)) return null;
            if (profile.isNull(key)) continue;
            JSONObject permission = profile.optJSONObject(key);
            if (permission == null) return null;
            result.put(key, new JSONObject(permission.toString()));
        }
        return result;
    }

    private static String text(JSONObject value, String key) {
        return value.opt(key) instanceof String text ? text : "";
    }

    static String visibleText(String text) {
        StringBuilder visible = new StringBuilder(text.length());
        text.codePoints().forEach(code -> {
            if ((Character.isISOControl(code) && code != '\n' && code != '\t') || Character.getType(code) == Character.FORMAT)
                visible.append(String.format(Locale.ROOT, "\\u{%04X}", code));
            else visible.appendCodePoint(code);
        });
        return visible.toString();
    }
}
