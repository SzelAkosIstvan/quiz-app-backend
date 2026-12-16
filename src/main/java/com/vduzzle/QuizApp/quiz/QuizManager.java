package com.vduzzle.QuizApp.quiz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vduzzle.QuizApp.config.DatabaseConfig;
import lombok.Getter;
import org.springframework.stereotype.Service;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

@Service
public class QuizManager {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern BLANK_PATTERN = Pattern.compile("_{3,}");

    public record MatchPair(String left, String right) {}
    private record AnswerRow(String answer, boolean correct) {}

    private static final Map<String, QuizSession> activeQuizzes = new ConcurrentHashMap<>();

    public void setNextQuestionID(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            session.NextQuestionIndex();
        }
    }

    public int getNextQuestionID(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            return session.getCurrentQuestionIndex();
        }
        return 0;
    }

    public static void startNewQuiz(String quizCode, String quizId, String teacherId, File storage) {
        QuizSession session = new QuizSession(quizId, teacherId, storage);
        activeQuizzes.put(quizCode, session);
    }

    public void pauseQuiz(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            session.pause();
        }
    }

    // when teacher hits [space] for the first time it is used 100!!4!
    public void resumeQuiz(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            session.resume();
        }
    }

    public void endQuiz(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            session.end();
            activeQuizzes.remove(quizCode);
        }
    }

    public QuizSession getQuizSession(String quizCode) {
        return activeQuizzes.get(quizCode);
    }

    public String[] getQuizQuestions(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            return session.getQuizquestions().toArray(new String[0]);
        }
        return new String[0];
    }

    public String[][] getQuizAnswers(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            List<List<String>> answers = session.getQuizanswers();
            String[][] result = new String[answers.size()][];
            for (int i = 0; i < answers.size(); i++) {
                List<String> innerList = answers.get(i);
                result[i] = innerList.toArray(new String[0]);
            }
            return result;
        }
        return new String[0][];
    }

    public String[] getCorrectAnswers(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            return session.getQuizcorrectanswers().toArray(new String[0]);
        }
        return new String[0];
    }

    public String[] getQuestionTypes(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            return session.getQuizQuestionTypes().toArray(new String[0]);
        }
        return new String[0];
    }

    public String[] getQuizImages(String quizCode) {
        QuizSession session = activeQuizzes.get(quizCode);
        if (session != null) {
            return session.getQuizimageskeys().toArray(new String[0]);
        }
        return new String[0];
    }

    // --- Multi-type detection, formatting, shuffling & grading helpers ---

    private static String normalizeOpenText(String text) {
        if (text == null) {
            return "";
        }
        return text.trim().replaceAll("\\s+", " ");
    }

    private static List<String> parseOpenAnswers(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(QuizManager::normalizeOpenText)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String detectQuestionType(String questionText, List<AnswerRow> rows) {
        if (questionText != null && BLANK_PATTERN.matcher(questionText).find()) {
            return "filltheblanks";
        }
        if (rows.size() >= 2 && rows.stream().allMatch(r -> r.answer() != null && r.answer().contains(" -> "))) {
            return "matching";
        }
        if (rows.size() == 2 && rows.stream().allMatch(r -> {
            if (r.answer() == null) return false;
            String lower = r.answer().trim().toLowerCase();
            return lower.equals("true") || lower.equals("false");
        })) {
            return "truefalse";
        }
        if (rows.size() == 1) {
            return "open";
        }
        boolean noneMarkedCorrect = rows.stream().noneMatch(AnswerRow::correct);
        if (rows.size() >= 3 && noneMarkedCorrect) {
            return "ordered";
        }
        return "closed";
    }

    private static String buildCorrectAnswer(String questionType, List<AnswerRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return "";
        }
        try {
            return switch (questionType) {
                case "open" -> {
                    String raw = rows.stream()
                            .filter(r -> r.correct() && r.answer() != null)
                            .map(AnswerRow::answer)
                            .findFirst()
                            .orElse(rows.get(0).answer() != null ? rows.get(0).answer() : "");
                    List<String> cleaned = parseOpenAnswers(raw);
                    yield cleaned.isEmpty() ? normalizeOpenText(raw) : String.join(", ", cleaned);
                }
                case "ordered", "filltheblanks" -> {
                    List<String> values = rows.stream()
                            .map(r -> r.answer() != null ? r.answer() : "")
                            .toList();
                    yield MAPPER.writeValueAsString(values);
                }
                case "matching" -> {
                    List<MatchPair> pairs = new ArrayList<>();
                    for (AnswerRow row : rows) {
                        if (row.answer() == null) {
                            continue;
                        }
                        String[] parts = row.answer().split(" -> ", 2);
                        if (parts.length == 2) {
                            String left = parts[0].trim();
                            String right = parts[1].trim();
                            if (!left.isEmpty() && !right.isEmpty()) {
                                pairs.add(new MatchPair(left, right));
                            }
                        }
                    }
                    yield MAPPER.writeValueAsString(pairs);
                }
                default -> rows.stream()
                        .filter(r -> r.correct() && r.answer() != null)
                        .map(AnswerRow::answer)
                        .findFirst()
                        .orElse(rows.get(0).answer() != null ? rows.get(0).answer() : "");
            };
        } catch (Exception e) {
            e.printStackTrace();
            return "";
        }
    }

    private static List<String> prepareBroadcastAnswers(String questionType, List<String> rawAnswers) {
        List<String> copy = new ArrayList<>();
        for (String ans : rawAnswers) {
            copy.add(ans != null ? ans : "");
        }
        if ("ordered".equals(questionType) && copy.size() > 1) {
            List<String> original = new ArrayList<>(copy);
            for (int attempt = 0; attempt < 5 && copy.equals(original); attempt++) {
                Collections.shuffle(copy);
            }
        }
        return copy;
    }

    public static boolean isAnswerCorrect(String questionType, String correctAnswer, String studentAnswer) {
        if (correctAnswer == null || studentAnswer == null) {
            return false;
        }
        String type = (questionType == null) ? "closed" : questionType;
        return switch (type) {
            case "open" -> {
                String submitted = normalizeOpenText(studentAnswer);
                if (submitted.isEmpty()) {
                    yield false;
                }
                List<String> acceptedAnswers = parseOpenAnswers(correctAnswer);
                yield acceptedAnswers.stream()
                        .anyMatch(accepted -> accepted.equalsIgnoreCase(submitted));
            }
            case "ordered" -> {
                List<String> expected = parseStringList(correctAnswer);
                List<String> submitted = parseStringList(studentAnswer);
                if (expected == null || submitted == null || expected.size() != submitted.size()) {
                    yield false;
                }
                for (int i = 0; i < expected.size(); i++) {
                    if (!expected.get(i).trim().equalsIgnoreCase(submitted.get(i).trim())) {
                        yield false;
                    }
                }
                yield true;
            }
            case "filltheblanks" -> {
                List<String> expected = parseStringList(correctAnswer);
                List<String> submitted = parseStringList(studentAnswer);
                if (expected == null) expected = List.of(correctAnswer);
                if (submitted == null) submitted = List.of(studentAnswer);
                if (expected.size() != submitted.size()) {
                    yield false;
                }
                for (int i = 0; i < expected.size(); i++) {
                    if (!expected.get(i).trim().equalsIgnoreCase(submitted.get(i).trim())) {
                        yield false;
                    }
                }
                yield true;
            }
            case "matching" -> {
                Map<String, String> expected = parsePairMap(correctAnswer);
                Map<String, String> submitted = parsePairMap(studentAnswer);
                yield expected != null && submitted != null && expected.equals(submitted);
            }
            default -> studentAnswer.trim().equalsIgnoreCase(correctAnswer.trim());
        };
    }

    private static String formatVoteLabel(String questionType, String rawAnswer) {
        if (rawAnswer == null) {
            return "";
        }
        String trimmed = rawAnswer.trim();
        return switch (questionType == null ? "closed" : questionType) {
            case "ordered" -> {
                List<String> list = parseStringList(trimmed);
                yield (list != null) ? String.join(" → ", list) : trimmed;
            }
            case "filltheblanks" -> {
                List<String> list = parseStringList(trimmed);
                yield (list != null) ? String.join(", ", list) : trimmed;
            }
            case "matching" -> {
                try {
                    JsonNode node = MAPPER.readTree(trimmed);
                    if (node.isArray() && !node.isEmpty()) {
                        List<String> labels = new ArrayList<>();
                        for (JsonNode entry : node) {
                            if (entry.hasNonNull("left") && entry.hasNonNull("right")) {
                                labels.add(entry.get("left").asText().trim() + " ↔ " + entry.get("right").asText().trim());
                            }
                        }
                        if (!labels.isEmpty()) {
                            yield String.join(" | ", labels);
                        }
                    }
                } catch (Exception ignored) {
                }
                yield trimmed;
            }
            default -> trimmed;
        };
    }

    private static List<String> parseStringList(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (!node.isArray() || node.isEmpty()) {
                return null;
            }
            List<String> list = new ArrayList<>();
            for (JsonNode item : node) {
                list.add(item.asText());
            }
            return list;
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> parsePairMap(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (!node.isArray() || node.isEmpty()) {
                return null;
            }
            Map<String, String> map = new HashMap<>();
            for (JsonNode entry : node) {
                if (!entry.hasNonNull("left") || !entry.hasNonNull("right")) {
                    return null;
                }
                String left = entry.get("left").asText().trim().toLowerCase();
                String right = entry.get("right").asText().trim().toLowerCase();
                if (left.isEmpty() || right.isEmpty() || map.containsKey(left)) {
                    return null;
                }
                map.put(left, right);
            }
            return map;
        } catch (Exception e) {
            return null;
        }
    }

    public static class QuizSession {
        private final String quizId;
        private final String teacherId;
        private boolean isActive = true;
        private boolean isPaused = false;
        private final List<String> quizquestions;
        private final List<List<String>> quizanswers;
        private final List<String> quizcorrectanswers;
        private final List<String> quizQuestionTypes;
        private final List<String> quizimageskeys = new LinkedList<>();
        private final Set<String> answeredStudentIds;
        private final File storage;
        private final boolean pdfExportEnabled;
        @Getter
        private int currentQuestionIndex = 0;

        private final ExecutorService fileWriterExecutor = Executors.newSingleThreadExecutor();
        private final ConcurrentHashMap<String, Integer> votes = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Integer> studentScores = new ConcurrentHashMap<>();

        private volatile long questionStartTimeMillis = 0L;

        public void startQuestionTimer() {
            this.questionStartTimeMillis = System.currentTimeMillis();
        }

        public void NextQuestionIndex() {
            currentQuestionIndex++;
        }

        public QuizSession(String quizId, String teacherId, File storage) {
            this.quizId = quizId;
            this.teacherId = teacherId;
            this.quizquestions = new ArrayList<>();
            this.quizanswers = new ArrayList<>();
            this.quizcorrectanswers = new ArrayList<>();
            this.quizQuestionTypes = new ArrayList<>();
            this.answeredStudentIds = ConcurrentHashMap.newKeySet();
            this.storage = storage;
            this.pdfExportEnabled = (storage != null);

            // Add ORDER BY <your_pk_column> to both queries once you confirm the PK names
            // so questions, ordered steps, and filltheblanks rows always keep insertion order.
            String query = "SELECT Question, AnswerGroupID, ImageKey FROM questions WHERE QuizID::varchar = ?";
            String query2 = "SELECT Answer, Correct FROM answers WHERE AnswerGroupID = ?";

            try (Connection conn = DatabaseConfig.getStaticDataSource().getConnection();
                 PreparedStatement stmt = conn.prepareStatement(query)) {
                stmt.setString(1, quizId);

                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String questionText = rs.getString("Question");
                        String questionImageKey = rs.getString("ImageKey");
                        String answerGroupId = rs.getString("AnswerGroupID");

                        List<AnswerRow> answerRows = new ArrayList<>();
                        try (PreparedStatement stmt2 = conn.prepareStatement(query2)) {
                            stmt2.setString(1, answerGroupId);
                            try (ResultSet rs2 = stmt2.executeQuery()) {
                                while (rs2.next()) {
                                    String answerText = rs2.getString("Answer");
                                    boolean isCorrectAns = rs2.getBoolean("Correct");
                                    answerRows.add(new AnswerRow(answerText, isCorrectAns));
                                }
                            }
                        } catch (SQLException e) {
                            throw new RuntimeException("Failed to fetch answers for group " + answerGroupId, e);
                        }

                        String questionType = detectQuestionType(questionText, answerRows);
                        String correctAnswer = buildCorrectAnswer(questionType, answerRows);
                        List<String> rawAnswers = answerRows.stream()
                                .map(r -> r.answer() != null ? r.answer() : "")
                                .toList();
                        List<String> broadcastAnswers = prepareBroadcastAnswers(questionType, rawAnswers);

                        quizquestions.add(questionText);
                        quizimageskeys.add(questionImageKey);
                        quizQuestionTypes.add(questionType);
                        quizanswers.add(broadcastAnswers);
                        quizcorrectanswers.add(correctAnswer);
                    }
                }

                System.out.println("Loaded quiz " + quizId
                        + ": questions=" + quizquestions.size()
                        + ", answers=" + quizanswers.size()
                        + ", correct=" + quizcorrectanswers.size()
                        + ", types=" + quizQuestionTypes);

            } catch (SQLException e) {
                throw new RuntimeException("Failed to fetch questions for quiz " + quizId, e);
            }
        }

        public void pause() {
            isPaused = true;
        }

        public void resume() {
            isPaused = false;
        }

        public void end() {
            isActive = false;
        }

        public boolean isActive() {
            return isActive;
        }

        public boolean isPaused() {
            return isPaused;
        }

        public String getQuizId() {
            return quizId;
        }

        public String getTeacherId() {
            return teacherId;
        }

        public List<String> getQuizquestions() {
            return quizquestions;
        }

        public List<List<String>> getQuizanswers() {
            return quizanswers;
        }

        public List<String> getQuizcorrectanswers() {
            return quizcorrectanswers;
        }

        public List<String> getQuizQuestionTypes() {
            return quizQuestionTypes;
        }

        public List<String> getQuizimageskeys() {
            return quizimageskeys;
        }

        public boolean isPdfExportEnabled() {
            return pdfExportEnabled;
        }

        public File getStorage() {
            return storage;
        }

        public void submitFileTask(Runnable task) {
            if (!fileWriterExecutor.isShutdown()) {
                fileWriterExecutor.submit(task);
            }
        }

        public void shutdownFileWriter() {
            fileWriterExecutor.shutdown();
        }

        public void resetVotesForQuestion(String[] possibleAnswers) {
            resetVotesForQuestion(possibleAnswers, "closed");
        }

        public void resetVotesForQuestion(String[] possibleAnswers, String questionType) {
            votes.clear();
            answeredStudentIds.clear();
            boolean isChoiceType = "closed".equals(questionType) || "truefalse".equals(questionType);
            if (isChoiceType && possibleAnswers != null) {
                Arrays.stream(possibleAnswers)
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .map(String::toLowerCase)
                        .filter(s -> !s.isEmpty())
                        .forEach(answer -> votes.put(answer, 0));
            }
        }

        private int calculatePoints(boolean isCorrect) {
            if (!isCorrect) {
                return 0;
            }
            long elapsedMillis = System.currentTimeMillis() - this.questionStartTimeMillis;
            if (elapsedMillis < 0) elapsedMillis = 0;

            // Alap 500 pont + max 500 gyorsasági bónusz (20 másodperc alatt csökken 0-ra)
            int basePoints = 500;
            int maxTimeBonus = 500;
            long maxQuestionTimeMs = 20_000L;

            int timeBonus = (int) Math.max(0, maxTimeBonus - ((elapsedMillis * maxTimeBonus) / maxQuestionTimeMs));
            return basePoints + timeBonus;
        }

        public boolean recordVote(String studentId, String answer, String correctAnswer) {
            return recordVote(studentId, answer, correctAnswer, "closed");
        }

        public boolean recordVote(String studentId, String answer, String correctAnswer, String questionType) {
            if (studentId == null || studentId.isBlank() || answer == null) return false;
            if (!answeredStudentIds.add(studentId)) return false;

            boolean isChoiceType = "closed".equals(questionType) || "truefalse".equals(questionType);
            if (isChoiceType) {
                String normalizedAnswer = answer.trim().toLowerCase();
                votes.computeIfPresent(normalizedAnswer, (key, count) -> count + 1);
            } else {
                votes.merge(formatVoteLabel(questionType, answer), 1, Integer::sum);
            }

            boolean isCorrect = isAnswerCorrect(questionType, correctAnswer, answer);
            int earnedPoints = calculatePoints(isCorrect);
            System.out.println(studentId + " [" + questionType + "] correct=" + isCorrect + " +" + earnedPoints);
            registerStudent(studentId);
            studentScores.merge(studentId, earnedPoints, Integer::sum);
            return true;
        }

        public boolean recordTypedAnswer(String studentId, String answer) {
            return recordTypedAnswer(studentId, answer, null, "open");
        }

        public boolean recordTypedAnswer(String studentId, String answer, String correctAnswer, String questionType) {
            if (studentId == null || studentId.isBlank() || answer == null) return false;
            if (!answeredStudentIds.add(studentId)) return false;

            votes.merge(formatVoteLabel(questionType, answer), 1, Integer::sum);
            boolean isCorrect = isAnswerCorrect(questionType, correctAnswer, answer);
            int earnedPoints = calculatePoints(isCorrect);
            registerStudent(studentId);
            studentScores.merge(studentId, earnedPoints, Integer::sum);
            return true;
        }

        public Map<String, Integer> getVotesSnapshot() {
            return new HashMap<>(votes);
        }

        public void registerStudent(String studentId) {
            if (studentId != null && !studentId.isBlank()) {
                studentScores.putIfAbsent(studentId, 0);
            }
        }

        public List<StudentResult> getStudentResults() {
            var sorted = new ArrayList<>(studentScores.entrySet());
            sorted.sort(Map.Entry.comparingByValue(Comparator.reverseOrder()));

            List<StudentResult> results = new ArrayList<>();
            int currentRank = 1;
            for (int i = 0; i < sorted.size(); i++) {
                var entry = sorted.get(i);
                if (i > 0 && entry.getValue() < sorted.get(i - 1).getValue()) {
                    currentRank = i + 1;
                }
                results.add(new StudentResult(entry.getKey(), entry.getValue(), currentRank));
            }
            return results;
        }
    }

    public static class StudentResult {
        private final String studentId;
        private final int score;
        private final int rank;

        public StudentResult(String studentId, int score, int rank) {
            this.studentId = studentId;
            this.score = score;
            this.rank = rank;
        }

        public String getStudentId() { return studentId; }
        public int getScore() { return score; }
        public int getRank() { return rank; }
    }
}