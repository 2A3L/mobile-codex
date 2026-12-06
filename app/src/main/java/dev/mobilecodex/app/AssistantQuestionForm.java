package dev.mobilecodex.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.mobilecodex.app.core.Json.array;
import static dev.mobilecodex.app.core.Json.obj;

/** Untrusted request_user_input data as validated choices and text. */
record AssistantQuestionForm(List<Question> questions) {
    static final String METHOD = "item/tool/requestUserInput";
    static final int ANSWER_LIMIT = 4096;

    record Option(String label, String description) {}
    record Question(String id, String header, String text, List<Option> options, boolean other) {
        boolean allowsText() { return other || options.isEmpty(); }

        boolean valid(String answer) {
            if (answer == null || answer.isBlank() || answer.length() > ANSWER_LIMIT) return false;
            return allowsText() || options.stream().anyMatch(option -> option.label.equals(answer));
        }
    }

    static AssistantQuestionForm parse(JSONObject params) throws JSONException {
        JSONArray input = params.getJSONArray("questions");
        if (input.length() < 1 || input.length() > 3) throw new JSONException("Invalid question count");
        List<Question> questions = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < input.length(); i++) {
            JSONObject question = input.getJSONObject(i);
            // App Server forwards these answers to the model. Credentials belong in the destination app.
            if (flag(question, "isSecret")) throw new JSONException("Secret questions are not accepted");
            String id = read(question, "id", 200, true);
            if (!ids.add(id)) throw new JSONException("Duplicate question id");
            questions.add(new Question(id, read(question, "header", 160, false), read(question, "question", 4000, true),
                parseOptions(question), flag(question, "isOther")));
        }
        return new AssistantQuestionForm(List.copyOf(questions));
    }

    private static List<Option> parseOptions(JSONObject question) throws JSONException {
        if (question.isNull("options")) return List.of();
        JSONArray input = question.getJSONArray("options");
        if (input.length() > 8) throw new JSONException("Too many options");
        List<Option> options = new ArrayList<>();
        Set<String> labels = new HashSet<>();
        for (int i = 0; i < input.length(); i++) {
            JSONObject option = input.getJSONObject(i);
            String label = read(option, "label", 512, true);
            if (!labels.add(label)) throw new JSONException("Duplicate option label");
            options.add(new Option(label, read(option, "description", 800, false)));
        }
        return List.copyOf(options);
    }

    private static boolean flag(JSONObject input, String key) throws JSONException {
        if (!input.has(key)) return false;
        if (input.opt(key) instanceof Boolean flag) return flag;
        throw new JSONException("Invalid question flag");
    }

    private static String read(JSONObject input, String key, int limit, boolean required) throws JSONException {
        if (!input.has(key) && !required) return "";
        if (input.opt(key) instanceof String text && text.length() <= limit && (!required || !text.isBlank())) return text;
        throw new JSONException("Invalid question text");
    }

    JSONObject response(List<String> answers) throws JSONException {
        if (answers.size() != questions.size()) throw new JSONException("Missing answers");
        JSONObject response = new JSONObject();
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            String answer = answers.get(i);
            if (!question.valid(answer)) throw new JSONException("Invalid answer");
            response.put(question.id, obj("answers", array(answer)));
        }
        return obj("answers", response);
    }
}
