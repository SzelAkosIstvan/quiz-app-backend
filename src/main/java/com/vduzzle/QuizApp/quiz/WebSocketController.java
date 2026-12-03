package com.vduzzle.QuizApp.quiz;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vduzzle.QuizApp.Service.FileService;
import jakarta.annotation.PreDestroy;
import org.joda.time.LocalDate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;
import com.vduzzle.QuizApp.dbo.Question;

import java.io.File;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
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
        final long deadlineMillis;
        int attemptCount = 0;
        File storage;

        PendingQuiz(String teacherId, String quizId, long deadlineMillis) {
            this.teacherId = teacherId;
            this.quizId = quizId;
            this.deadlineMillis = System.currentTimeMillis() + deadlineMillis;
        }
    }

    private void handleFailedOrTimeoutQuiz(String quizCode, String reason) {
        PendingQuiz failedQuiz = pendingQuizzes.remove(quizCode);
        if (failedQuiz != null) {
            System.out.println("Timeout / Failed to start quiz.. try again later");
            deleteDirectory(failedQuiz.storage);
            quizManager.endQuiz(quizCode);
            messagingTemplate.convertAndSend("/topic/teacher/" + failedQuiz.teacherId + "/error", reason);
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
    @MessageMapping("/start-quiz")
    public void startQuiz(QuizStartRequest request) {
        String quizCode = QuizCodeGenerator.generateQuizCode();
        PendingQuiz pendingQuiz = new PendingQuiz(request.getTeacherId(), request.getQuizId(), 60_000);
        pendingQuizzes.put(quizCode, pendingQuiz);
        scheduler.submit(() -> tryStartQuiz(quizCode));
    }

    private void tryStartQuiz(String quizCode) {
        PendingQuiz pendingQuiz = pendingQuizzes.get(quizCode);

        if (pendingQuiz == null) {
            return;
        }

        if (System.currentTimeMillis() > pendingQuiz.deadlineMillis) {
            StorageWarningResponse warning = new StorageWarningResponse(quizCode, "Nem tudjuk menteni jelenleg a válaszokat PDF formátumban. Ha szeretnéd folytatni mentés nélkül, elindíthatod a kvízt.");
            messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/storage-warning", warning);
            return;
        }

        pendingQuiz.attemptCount++;
        System.out.println("Kvíz indítási kísérlet #" + pendingQuiz.attemptCount + " -> Kód: " + quizCode);

        try {
            if (pendingQuiz.storage == null) {
                pendingQuiz.storage = fileService.createTempDirectory(pendingQuiz.teacherId+quizCode+java.time.LocalDate.now());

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
                messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/status", "Indítás sikertelen, újrapróbálkozás (" + pendingQuiz.attemptCount + ")...");
                scheduler.schedule(() -> tryStartQuiz(quizCode), retryDelayMs, TimeUnit.MILLISECONDS);
            } else {
                StorageWarningResponse warning = new StorageWarningResponse(quizCode, "Nem tudjuk menteni jelenleg a válaszokat PDF formátumban. Ha szeretnéd folytatni mentés nélkül, elindíthatod a kvízt.");
                messagingTemplate.convertAndSend("/topic/teacher/" + pendingQuiz.teacherId + "/storage-warning", warning);
            }
            scheduler.schedule(() -> handleFailedOrTimeoutQuiz(quizCode, "A válaszadási idő lejárt."), 2, TimeUnit.MINUTES);
        }
    }

    @MessageMapping("/confirm-start-without-storage")
    public void confirmStartWithoutStorage(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = json.get("quizCode").asText();
        String teacherId = json.get("teacherId").asText();

        // Kivesszük a függőben lévők közül
        PendingQuiz pendingQuiz = pendingQuizzes.remove(quizCode);

        if (pendingQuiz != null && Objects.equals(pendingQuiz.teacherId, teacherId)) {
            try {
                // Ugyanazzal a quizCode-dal és quizId-val elindítjuk, de storage = null értékkel!
                QuizManager.startNewQuiz(quizCode, pendingQuiz.quizId, pendingQuiz.teacherId, null);

                // Elküldjük a kvíz kódot, mintha normálisan elindult volna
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
        String quizCode = json.get("quizCode").asText();
        String teacherId = json.get("teacherId").asText();

        PendingQuiz pendingQuiz = pendingQuizzes.remove(quizCode);
        if (pendingQuiz != null && Objects.equals(pendingQuiz.teacherId, teacherId)) {
            deleteDirectory(pendingQuiz.storage);
        }
    }

    /**
     * Diák csatlakozása a kvízhez.
     */
    @MessageMapping("/join-quiz")
    public void joinQuiz(String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null && session.isActive()) {
            messagingTemplate.convertAndSend("/topic/quiz/" + quizCode, "Wait for other people to join");
            //List<QuizManager.Question> questions = quizManager.getQuestionsForQuiz(session.getQuizId());
            //messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/questions", questions);
        } else {
            messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/error", "Érvénytelen kvíz kód.");
        }
    }

    @MessageMapping("/submit-answer")
    public void submitAnswer(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = json.get("fullQuizCode").asText();
        String studentId = json.get("studentId").asText();
        String answer = json.get("answer").asText();
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {
            System.out.print("new submission:"+ answer);
            if (session.recordVote(studentId, answer)) {
                messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
                System.out.println(" J");
            } else {
                System.out.println(" - record vote failed");
            }
        }
    }

    @MessageMapping("/next-question")
    public void nextQuestion(@Payload String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {

            //itt csere es jo is lesz ++ torles az adatbazisbol es minden meg kellene legyen elvileg

            String[] currentQuestion = quizManager.getQuizQuestions(quizCode);
            String[][] possibleAnswers = quizManager.getQuizAnswers(quizCode);
            String[] imgLinks = quizManager.getQuizImages(quizCode);
            //String[] currentQuestion = {"Test question hardcoded, if you see this, something is wrong", "Masodik kerdes", "Harmadik kerdes megint hosszu, hogy jol lehessen tesztelni", "negyedik teszt kerdes kozepes", "Otodik eddig kimaradt" ,"utolso csumi csumi"};
            //String[][] possibleAnswers = {{"egy", "egy", "hat", "het"}, {"masodik k", "valasz 2", "valasz 3", "valasz 5"}, {""}, {"a", "b", "c", "d"}, {"hehe", "alma", "citrom", "korte"}, {"qwe", "asd", "kjg", "asd"}};
            //String[] imgLinks = {"https://picsum.photos/600/400", "https://picsum.photos/602/402", "https://picsum.photos/604/404", "https://picsum.photos/600/400", "", ""};
            int currentIndex = quizManager.getNextQuestionID(quizCode);

            if (currentIndex > 0 && session.isPdfExportEnabled()) {
                int prevIndex = currentIndex - 1;
                String prevQuestion = currentQuestion[prevIndex];
                String prevCorrect = (prevIndex < currentQuestion.length) ? quizManager.getCorrectAnswers(quizCode)[prevIndex] : "";
                Map<String, Integer> votesSnapshot = session.getVotesSnapshot();
                File storageDir = session.getStorage();

                scheduler.submit(() -> fileService.appendQuestionToLocalReport(
                        storageDir, currentIndex, prevQuestion, prevCorrect, votesSnapshot
                ));
            }

            if(currentIndex > currentQuestion.length-1) {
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

                quizManager.endQuiz(quizCode);
                messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/end", "");
            } else {
                quizManager.setNextQuestionID(quizCode);
                Question questionData = new Question(
                        currentQuestion[currentIndex],
                        possibleAnswers[currentIndex],
                        imgLinks[currentIndex]
                );
                session.resetVotesForQuestion(possibleAnswers[currentIndex]);
                messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/question" , questionData);
                messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
                //quizManager.stepWithTestID();
            }
        }
    }

    @MessageMapping("/current-correct")
    public void correctAnswer(String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {
            //String[] correctAnswers = {"het", "masodik k", "23", "c", "alma", "asd"};
            String[] correctAnswers = quizManager.getCorrectAnswers(quizCode);
            int currentIndex = quizManager.getNextQuestionID(quizCode)-1;
            System.out.println("jelenlegi kerdesre a helyes valasz: "+correctAnswers[currentIndex]);
            messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/answers", correctAnswers[currentIndex]);
            if(quizManager.getNextQuestionID(quizCode)<=correctAnswers.length) {
//                quizManager.setNextQuestionID(quizCode);
            } else {
                quizManager.endQuiz(quizCode);
                messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/end", "");
            }
        }
    }

    @MessageMapping("/request-question")
    public void reqQuestion(String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {
            //String currentQuestion = "Test question hardcoded, if you see this, something is wrong";
            //messagingTemplate.convertAndSend("/topic/quiz/" + quizCode + "/question" , currentQuestion);
        }
    }

    @MessageMapping("/give-answer") // maybe merge these two similar functions later
    public void giveAnswer(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = json.get("fullQuizCode").asText();
        String studentId = json.get("studentId").asText();
        String answer = json.get("answer").asText();
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {
            System.out.println("new submission:"+ answer);
            session.recordTypedAnswer(studentId, answer);
            messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
        }
    }

    @MessageMapping("/paused")
    public void pause(String quizCode) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {//itt keress szebb modszert if az ifben nem tetszik
            if(session.isPaused())
                session.resume();//not protected or private
            else
                session.pause();//vulnerability
        }
    }

    @MessageMapping("/status")
    public void status(@Payload String payload) throws JsonProcessingException {
        JsonNode json = objectMapper.readTree(payload);
        String quizCode = json.get("fullQuizCode").asText();
        String teacherId = json.get("teacherId").asText();
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null && session.getTeacherId().equals(teacherId)) {
            messagingTemplate.convertAndSend("/topic/teacher/" + session.getTeacherId() + "/answers", session.getVotesSnapshot());
        }
    }

    @MessageMapping("/result")
    public void result(String quizCode, String answer) {
        QuizManager.QuizSession session = quizManager.getQuizSession(quizCode);
        if (session != null) {

        }
    }

    public static class QuizStartRequest {
        private String quizId;
        private String teacherId;

        // Getter és setter metódusok
        public String getQuizId() {
            return quizId;
        }

        public void setQuizId(String quizId) {
            this.quizId = quizId;
        }

        public String getTeacherId() {
            return teacherId;
        }

        public void setTeacherId(String teacherId) {
            this.teacherId = teacherId;
        }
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