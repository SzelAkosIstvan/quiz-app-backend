package com.vduzzle.QuizApp.quiz;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vduzzle.QuizApp.Service.FileService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;

import java.io.File;
import java.util.*;
import java.util.concurrent.*;

@Controller
public class WebSocketController {

    @Autowired
    private QuizManager quizManager;

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FileService fileService;

    private final Map<String, PendingQuiz> pendingQuizzes = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(Runtime.getRuntime().availableProcessors());

    @PreDestroy
    public void cleanup() {
        scheduler.shutdown();
    }

    private static class PendingQuiz {
        final String teacherId;
        final String quizId;
        long deadlineMillis;
        int attemptCount = 0;
        File storage;

        PendingQuiz(String teacherId, String quizId, long deadlineMillis) {
            this.teacherId = teacherId;
            this.quizId = quizId;
            this.deadlineMillis = System.currentTimeMillis() + deadlineMillis;
        }
    }

    private String cleanCode(String raw) {
        return raw == null ? "" : raw.replace("\"", "").trim();
    }

    private String getTextField(JsonNode json, String field) {
        JsonNode node = json.get(field);
        return (node == null || node.isNull()) ? null : node.asText();
    }

    private String getAnswerField(JsonNode json, String field) {
        JsonNode node = json.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        return node.isTextual() ? node.asText() : node.toString();
    }

    private Map<String, Object> buildQuestionPayload(
            String questionText,
            String[] possibleAnswers,
            String imageLink,
            String questionType
    ) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("questionText", questionText);
        payload.put("possibleAnswers", possibleAnswers);
        payload.put("imageLink", imageLink);
        payload.put("questionType", questionType);
        return payload;
    }

    private void handleFailedOrTimeoutQuiz(String quizCode, String reason) {
        PendingQuiz failedQuiz = pendingQuizzes.remove(quizCode);
        if (failedQuiz != null) {
            System.out.println("Timeout / Failed to start quiz.. try again later");
            deleteDirectory(failedQuiz.storage);
            quizManager.endQuiz(quizCode);
            messagingTemplate.convertAndSend("/topic/teacher/" + failedQuiz.teacherId + "/error", reason);
            messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/error", reason);
        }
    }

    private void deleteDirectory(File file) {
        if (file != null && file.exists()) {
            File[] files = file.listFiles();
            if (files != null) {
                for (File f : files) {
                    deleteDirectory(f);
                }
            }
            file.delete();
        }
    }

    /**
     * Tanár indít egy új kvízt.
     */
    @MessageMapping("/attemp-start-quiz")
    public void attemptStartQuiz(QuizStartRequest request) {
        PendingQuiz pendingQuiz = new PendingQuiz(request.getTeacherId(), request.getQuizId(), 60_000);
        String quizCode;
        do {
            quizCode = QuizCodeGenerator.generateQuizCode();
        } while (quizManager.getQuizSession(quizCode) != null
                || pendingQuizzes.putIfAbsent(quizCode, pendingQuiz) != null);

        messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/quiz-code", quizCode);
    }

    @MessageMapping("/start-quiz")
    public void startQuiz(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "quizCode");
        if (quizCode == null || quizCode.isBlank()) {
            return;
        }
        PendingQuiz pending = pendingQuizzes.get(quizCode);
        if (pending != null) {
            pending.deadlineMillis = System.currentTimeMillis() + 15_000;
        }
        scheduler.submit(() -> tryStartQuiz(quizCode));
    }

    @MessageMapping("/reconnect-quiz")
    public void reconnectQuiz(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "quizCode");
        String teacherId = getTextField(json, "teacherId");
        if (quizCode == null || teacherId == null) {
            return;
        }

        // 1. Still waiting in lobby
        PendingQuiz pending = pendingQuizzes.get(quizCode);
        if (pending != null && Objects.equals(pending.teacherId, teacherId)) {
            return;
        }

        // 2. Active quiz session
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null && Objects.equals(session.getTeacherId(), teacherId)) {
            synchronized (session) {
                if (session.isActive()) {
                    String[] questions = quizManager.getQuizQuestions(quizCode);
                    String[][] answers = quizManager.getQuizAnswers(quizCode);
                    String[] images = quizManager.getQuizImages(quizCode);
                    String[] types = quizManager.getQuestionTypes(quizCode);
                    int currentIdx = quizManager.getNextQuestionID(quizCode) - 1;

                    if (currentIdx >= 0
                            && currentIdx < questions.length
                            && currentIdx < answers.length
                            && currentIdx < images.length
                            && currentIdx < types.length) {
                        Map<String, Object> currentQ = buildQuestionPayload(
                                questions[currentIdx],
                                answers[currentIdx],
                                images[currentIdx],
                                types[currentIdx]
                        );
                        messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/question", currentQ);
                        messagingTemplate.convertAndSend("/topic/teacher/" + teacherId + "/answers", session.getVotesSnapshot());
                    }
                    return;
                }
            }
        }

        // 3. Expired or not found -> tell frontend to clear localStorage and open a new lobby
        messagingTemplate.convertAndSend("/topic/teacher/" + teacherId + "/quiz-invalid", quizCode);
    }

    private void tryStartQuiz(String quizCode) {
        PendingQuiz pendingQuiz = pendingQuizzes.get(quizCode);
        if (pendingQuiz == null) {
            return;
        }

        if (System.currentTimeMillis() > pendingQuiz.deadlineMillis) {
            StorageWarningResponse warning = new StorageWarningResponse(
                    quizCode,
                    "Nem tudjuk menteni jelenleg a válaszokat PDF formátumban. Ha szeretnéd folytatni mentés nélkül, elindíthatod a kvízt."
            );
            messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/storage-warning", warning);
            scheduler.schedule(() -> handleFailedOrTimeoutQuiz(quizCode, "A válaszadási idő lejárt."), 2, TimeUnit.MINUTES);
            return;
        }

        pendingQuiz.attemptCount++;
        System.out.println("Kvíz indítási kísérlet #" + pendingQuiz.attemptCount + " -> Kód: " + quizCode);

        try {
            if (pendingQuiz.storage == null) {
                pendingQuiz.storage = fileService.createTempDirectory(
                        pendingQuiz.teacherId + quizCode + java.time.LocalDate.now()
                );
                if (pendingQuiz.storage == null) {
                    throw new RuntimeException("Failed to create temporary directory");
                }
            }

            QuizManager.startNewQuiz(quizCode, pendingQuiz.quizId, pendingQuiz.teacherId, pendingQuiz.storage);
            fileService.initLocalReportHtml(pendingQuiz.storage, quizCode);

            if (pendingQuizzes.remove(quizCode) != null) {
                messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/quiz-code", quizCode);
            }
        } catch (Exception e) {
            long retryDelayMs = 5000;
            if (System.currentTimeMillis() + retryDelayMs < pendingQuiz.deadlineMillis) {
                messagingTemplate.convertAndSend(
                        "/topic/teacher/" + pendingQuiz.teacherId + "/status",
                        "Indítás sikertelen, újrapróbálkozás (" + pendingQuiz.attemptCount + ")..."
                );
                scheduler.schedule(() -> tryStartQuiz(quizCode), retryDelayMs, TimeUnit.MILLISECONDS);
            } else {
                StorageWarningResponse warning = new StorageWarningResponse(
                        quizCode,
                        "Nem tudjuk menteni jelenleg a válaszokat PDF formátumban. Ha szeretnéd folytatni mentés nélkül, elindíthatod a kvízt."
                );
                messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/storage-warning", warning);
                scheduler.schedule(() -> handleFailedOrTimeoutQuiz(quizCode, "A válaszadási idő lejárt."), 2, TimeUnit.MINUTES);
            }
        }
    }

    @MessageMapping("/confirm-start-without-storage")
    public void confirmStartWithoutStorage(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "quizCode");
        String teacherId = getTextField(json, "teacherId");
        if (quizCode == null || teacherId == null) {
            return;
        }

        PendingQuiz pendingQuiz = pendingQuizzes.remove(quizCode);

        if (pendingQuiz != null && Objects.equals(pendingQuiz.teacherId, teacherId)) {
            try {
                QuizManager.startNewQuiz(quizCode, pendingQuiz.quizId, pendingQuiz.teacherId, null);
                messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/quiz-code", quizCode);
            } catch (Exception e) {
                messagingTemplate.convertAndSend(
                        "/topic/teacher/" + pendingQuiz.teacherId + "/error",
                        "A kvíz elindítása adatbázis hiba miatt sikertelen: " + e.getMessage()
                );
            }
        }
    }

    @MessageMapping("/cancel-pending-quiz")
    public void cancelPendingQuiz(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "quizCode");
        String teacherId = getTextField(json, "teacherId");
        if (quizCode == null || teacherId == null) {
            return;
        }

        PendingQuiz pendingQuiz = pendingQuizzes.remove(quizCode);
        if (pendingQuiz != null && Objects.equals(pendingQuiz.teacherId, teacherId)) {
            deleteDirectory(pendingQuiz.storage);
            messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/error", "A tanár megszakította a kvízt.");
        }
    }

    /**
     * Diák csatlakozása a kvízhez.
     */
    @MessageMapping("/join-quiz")
    public void joinQuiz(@Payload String payload) {
        String code = cleanCode(payload);
        if (code.startsWith("{")) {
            try {
                JsonNode json = objectMapper.readTree(code);
                String fromQuizCode = getTextField(json, "quizCode");
                String fromFullCode = getTextField(json, "fullQuizCode");
                if (fromQuizCode != null) {
                    code = fromQuizCode.trim();
                } else if (fromFullCode != null) {
                    code = fromFullCode.trim();
                }
            } catch (JsonProcessingException ignored) {
            }
        }

        boolean isPending = pendingQuizzes.containsKey(code);
        QuizManager.QuizSession session = quizManager.getQuizSession(code);
        boolean isActive = (session != null && session.isActive());

        if (isPending || isActive) {
            messagingTemplate.convertAndSend("/topic/quiz/" + code, "Wait for other people to join");
        } else {
            messagingTemplate.convertAndSend("/topic/quiz/" + code + "/error", "Érvénytelen kvíz kód.");
        }
    }

    @MessageMapping("/submit-answer")
    public void submitAnswer(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "fullQuizCode");
        String studentId = getTextField(json, "studentId");
        String answer = getAnswerField(json, "answer");
        if (quizCode == null || studentId == null || studentId.isBlank() || answer == null) {
            return;
        }

        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session == null) {
            return;
        }

        synchronized (session) {
            if (!session.isActive()) {
                return;
            }
            String[] correctAnswers = quizManager.getCorrectAnswers(quizCode);
            String[] questionTypes = quizManager.getQuestionTypes(quizCode);
            int currentIndex = quizManager.getNextQuestionID(quizCode) - 1;

            if (currentIndex >= 0 && currentIndex < correctAnswers.length && currentIndex < questionTypes.length) {
                System.out.println("new submission (" + questionTypes[currentIndex] + "): " + answer);
                if (session.recordVote(studentId, answer, correctAnswers[currentIndex], questionTypes[currentIndex])) {
                    messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
                    System.out.println(" J");
                } else {
                    System.out.println(" - record vote failed");
                }
            }
        }
    }

    @MessageMapping("/next-question")
    public void nextQuestion(@Payload String quizCode) {
        String code = cleanCode(quizCode);
        QuizManager.QuizSession session = quizManager.getQuizSession(code);
        if (session == null) {
            return;
        }

        synchronized (session) {
            if (!session.isActive()) {
                return;
            }

            String[] currentQuestion = quizManager.getQuizQuestions(code);
            String[][] possibleAnswers = quizManager.getQuizAnswers(code);
            String[] imgLinks = quizManager.getQuizImages(code);
            String[] correctAnswers = quizManager.getCorrectAnswers(code);
            String[] questionTypes = quizManager.getQuestionTypes(code);

            int totalQuestions = currentQuestion.length;
            int currentIndex = quizManager.getNextQuestionID(code);

            if (currentIndex > 0 && session.isPdfExportEnabled()) {
                int prevIndex = currentIndex - 1;
                if (prevIndex < totalQuestions) {
                    String prevQuestion = currentQuestion[prevIndex];
                    String prevCorrect = (prevIndex < correctAnswers.length) ? correctAnswers[prevIndex] : "";
                    Map<String, Integer> votesSnapshot = session.getVotesSnapshot();
                    File storageDir = session.getStorage();

                    scheduler.submit(() -> fileService.appendQuestionToLocalReport(
                            storageDir, currentIndex, prevQuestion, prevCorrect, votesSnapshot
                    ));
                }
            }

            if (currentIndex >= totalQuestions
                    || currentIndex >= possibleAnswers.length
                    || currentIndex >= imgLinks.length
                    || currentIndex >= questionTypes.length) {
                if (session.isPdfExportEnabled()) {
                    File storageDir = session.getStorage();
                    String teacherId = session.getTeacherId();

                    scheduler.submit(() -> {
                        try {
                            String s3Url = fileService.finalizeAndUploadReportFromStorage(storageDir);
                            messagingTemplate.convertAndSend("/topic/teacher/" + teacherId + "/report-ready", s3Url);
                        } catch (Exception e) {
                            messagingTemplate.convertAndSend("/topic/teacher/" + teacherId + "/error", "PDF feltöltési hiba: " + e.getMessage());
                        } finally {
                            deleteDirectory(storageDir);
                        }
                    });
                }

                List<QuizManager.StudentResult> results = session.getStudentResults();
                quizManager.endQuiz(code);
                messagingTemplate.convertAndSend("/topic/quiz/" + code + "/end", results);
            } else {
                quizManager.setNextQuestionID(code);
                System.out.println("NEXT QUESTION [" + code + "] idx=" + currentIndex
                        + " type=" + questionTypes[currentIndex]
                        + " answers=" + Arrays.toString(possibleAnswers[currentIndex]));
                Map<String, Object> questionData = buildQuestionPayload(
                        currentQuestion[currentIndex],
                        possibleAnswers[currentIndex],
                        imgLinks[currentIndex],
                        questionTypes[currentIndex]
                );
                session.resetVotesForQuestion(possibleAnswers[currentIndex], questionTypes[currentIndex]);
                session.startQuestionTimer();
                messagingTemplate.convertAndSend("/topic/quiz/" + code + "/question", questionData);
                messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
            }
        }
    }

    @MessageMapping("/current-correct")
    public void correctAnswer(@Payload String quizCode) {
        String code = cleanCode(quizCode);
        QuizManager.QuizSession session = quizManager.getQuizSession(code);
        if (session == null) {
            return;
        }

        synchronized (session) {
            if (!session.isActive()) {
                return;
            }
            String[] correctAnswers = quizManager.getCorrectAnswers(code);
            int currentIndex = quizManager.getNextQuestionID(code) - 1;

            if (currentIndex >= 0 && currentIndex < correctAnswers.length) {
                System.out.println("jelenlegi kerdesre a helyes valasz: " + correctAnswers[currentIndex]);
                messagingTemplate.convertAndSend("/topic/quiz/" + code + "/answers", correctAnswers[currentIndex]);
            }
        }
    }

    @MessageMapping("/request-question")
    public void reqQuestion(@Payload String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(cleanCode(quizCode));
        if (session != null) {
            // unused
        }
    }

    @MessageMapping("/give-answer")
    public void giveAnswer(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "fullQuizCode");
        String studentId = getTextField(json, "studentId");
        String answer = getAnswerField(json, "answer");
        if (quizCode == null || studentId == null || studentId.isBlank() || answer == null) {
            return;
        }

        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session == null) {
            return;
        }

        synchronized (session) {
            if (!session.isActive()) {
                return;
            }
            String[] correctAnswers = quizManager.getCorrectAnswers(quizCode);
            String[] questionTypes = quizManager.getQuestionTypes(quizCode);
            int currentIndex = quizManager.getNextQuestionID(quizCode) - 1;

            if (currentIndex >= 0 && currentIndex < correctAnswers.length && currentIndex < questionTypes.length) {
                System.out.println("new submission (" + questionTypes[currentIndex] + "): " + answer);
                session.recordTypedAnswer(studentId, answer, correctAnswers[currentIndex], questionTypes[currentIndex]);
                messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
            }
        }
    }

    @MessageMapping("/paused")
    public void pause(@Payload String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(cleanCode(quizCode));
        if (session != null) {
            synchronized (session) {
                if (session.isPaused()) {
                    session.resume();
                } else {
                    session.pause();
                }
            }
        }
    }

    @MessageMapping("/status")
    public void status(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = getTextField(json, "fullQuizCode");
        String teacherId = getTextField(json, "teacherId");
        if (quizCode == null || teacherId == null) {
            return;
        }

        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null && Objects.equals(session.getTeacherId(), teacherId)) {
            messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
        }
    }

    @MessageMapping("/result")
    public void result(String quizCode, String answer) {
        QuizManager.QuizSession session = quizManager.getQuizSession(cleanCode(quizCode));
        if (session != null) {
            // unused
        }
    }

    public static class QuizStartRequest {
        private String quizId;
        private String teacherId;

        public String getQuizId() { return quizId; }
        public void setQuizId(String quizId) { this.quizId = quizId; }
        public String getTeacherId() { return teacherId; }
        public void setTeacherId(String teacherId) { this.teacherId = teacherId; }
    }

    public static class StorageWarningResponse {
        private String quizCode;
        private String message;

        public StorageWarningResponse(String quizCode, String message) {
            this.quizCode = quizCode;
            this.message = message;
        }

        public String getQuizCode() { return quizCode; }
        public String getMessage() { return message; }
    }
}