package com.vduzzle.QuizApp.Service;

import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.amazonaws.regions.Regions;
import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.AmazonS3ClientBuilder;
import com.amazonaws.services.s3.model.ObjectMetadata;
import com.amazonaws.services.s3.model.PutObjectRequest;
import com.amazonaws.services.s3.model.S3Object;
import com.amazonaws.services.s3.model.S3ObjectInputStream;
import com.amazonaws.util.IOUtils;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.io.*;

import java.util.Map;
import java.util.UUID;

@Service
public class FileService implements IFileService {

    private static final File TEMP_DIRECTORY = new File(System.getProperty("java.io.tmpdir"));

    private AmazonS3 amazonS3Client;

    @Value("${aws.s3.access.key}")
    private String accessKey;

    @Value("${aws.s3.secret.key}")
    private String secretKey;

    @Value("${aws.s3.bucket.name}")
    private String bucketName;

    @Autowired
    private TemplateEngine templateEngine;

    @PostConstruct
    public void initS3Client() {
        BasicAWSCredentials awsCredentials = new BasicAWSCredentials(accessKey, secretKey);
        this.amazonS3Client = AmazonS3ClientBuilder.standard()
                .withCredentials(new AWSStaticCredentialsProvider(awsCredentials))
                .withRegion(Regions.EU_NORTH_1)
                .build();
    }

    @Override
    public String saveFile(MultipartFile file, String name) {
        try {
            return saveFileToAWSS3Bucket(file);
        } catch (Exception e) {
            throw new RuntimeException("Error uploading file to S3: " + e.getMessage());
        }
    }

    @Override
    public byte[] loadCorrespondingFile(String fileKey) {
        try {
            String keyToLoad = fileKey;
            if (fileKey.contains("/")) {
                keyToLoad = fileKey.substring(fileKey.lastIndexOf("/") + 1);
            }

            S3Object s3Object = amazonS3Client.getObject(bucketName, keyToLoad);
            S3ObjectInputStream inputStream = s3Object.getObjectContent();
            return IOUtils.toByteArray(inputStream);
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException("Error downloading file from S3", e);
        }
    }

    @Override
    public String generateAndServeReportToS3(Map<String, Object> quizData) {
        try {
            Context context = new Context();
            context.setVariables(quizData);
            String htmlContent = templateEngine.process("report", context);

            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            PdfRendererBuilder pdfRendererBuilder = new PdfRendererBuilder();
            pdfRendererBuilder.useFastMode();
            pdfRendererBuilder.withHtmlContent(htmlContent, null);
            pdfRendererBuilder.toStream(outputStream);
            pdfRendererBuilder.run();

            byte[] pdfBytes = outputStream.toByteArray();
            InputStream inputStream = new ByteArrayInputStream(pdfBytes);

            String fileName = "reports/" + "quiz-report-" + UUID.randomUUID().toString() + ".pdf";

            ObjectMetadata objectMetadata = new ObjectMetadata();
            objectMetadata.setContentType("application/pdf");
            objectMetadata.setContentLength(pdfBytes.length);

            PutObjectRequest putObjectRequest = new PutObjectRequest(bucketName, fileName, inputStream, objectMetadata);
            amazonS3Client.putObject(putObjectRequest);

            return "https://" + bucketName + ".s3.eu-north-1.amazonaws.com/" + fileName;
        } catch (Exception e) {
            throw new RuntimeException("Error uploading file to S3: " + e.getMessage());
        }
    }

    private String saveFileToAWSS3Bucket(MultipartFile file) {
        try {
            String originalFileName = file.getOriginalFilename();
            String extension = originalFileName.substring(originalFileName.lastIndexOf(".") + 1);
            String fileName = "quiz-images/" + UUID.randomUUID().toString() + "." + extension;// file.getOriginalFilename();
            InputStream inputStream = file.getInputStream();
            ObjectMetadata objectMetadata = new ObjectMetadata();
            objectMetadata.setContentType(file.getContentType());
            objectMetadata.setContentLength(file.getSize());

            PutObjectRequest putObjectRequest = new PutObjectRequest(bucketName, fileName, inputStream, objectMetadata);
            amazonS3Client.putObject(putObjectRequest);
            return "https://"+bucketName+".s3.eu-north-1.amazonaws.com/"+fileName;
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    public File createTempDirectory(String dirName) {
        File newDirectory = new File(TEMP_DIRECTORY, dirName);
        if(newDirectory.exists() || !newDirectory.mkdirs()) {
            return null;
        }
        return newDirectory;
    }

    private Object getDirLock(File storageDir) {
        return storageDir.getAbsolutePath().intern();
    }

    // 1. Kvíz indulásakor: létrehozza a report.html-t a fejléccel
    public void initLocalReportHtml(File storageDir, String quizCode) {
        if (storageDir == null) return;
        synchronized (getDirLock(storageDir)) {
            try {
                Context context = new Context();
                String headerHtml = templateEngine.process("report-header", context);
                headerHtml += "<p><strong>Kvíz kód:</strong> " + quizCode + " | <strong>Dátum:</strong> " + java.time.LocalDate.now() + "</p>\n";
                Path htmlFile = new File(storageDir, "report.html").toPath();
                Files.writeString(htmlFile, headerHtml, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                throw new RuntimeException("Hiba a lokális report.html inicializálásakor", e);
            }
        }
    }

    // 2. Minden új kérdésre lépéskor: hozzáfűzi az előző kérdés eredményeit
    public void appendQuestionToLocalReport(File storageDir, int questionNumber, String questionText, String correctAnswer, Map<String, Integer> votes) {
        if (storageDir == null) return;
        synchronized (getDirLock(storageDir)) {
            try {
                Context context = new Context();
                context.setVariable("questionNumber", questionNumber);
                context.setVariable("questionText", questionText);
                context.setVariable("correctAnswer", correctAnswer);
                context.setVariable("votes", votes);

                String questionHtml = templateEngine.process("report-question-fragment", context);
                Path htmlFile = new File(storageDir, "report.html").toPath();
                Files.writeString(htmlFile, questionHtml + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException("Hiba a kérdés hozzáfűzésekor a HTML riporthoz", e);
            }
        }
    }

    // 3. Kvíz végén: lezárja a HTML-t, PDF-fé alakítja és feltölti S3-ra
    public String finalizeAndUploadReportFromStorage(File storageDir) {
        if (storageDir == null) return null;
        synchronized (getDirLock(storageDir)) {
            try {
                Path htmlFile = new File(storageDir, "report.html").toPath();
                Files.writeString(htmlFile, "</body>\n</html>", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

                String fullHtmlContent = Files.readString(htmlFile, StandardCharsets.UTF_8);

                ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
                PdfRendererBuilder pdfRendererBuilder = new PdfRendererBuilder();
                pdfRendererBuilder.useFastMode();
                pdfRendererBuilder.withHtmlContent(fullHtmlContent, null);
                pdfRendererBuilder.toStream(outputStream);
                pdfRendererBuilder.run();

                byte[] pdfBytes = outputStream.toByteArray();
                InputStream inputStream = new ByteArrayInputStream(pdfBytes);
                String fileName = "reports/quiz-report-" + UUID.randomUUID() + ".pdf";

                ObjectMetadata objectMetadata = new ObjectMetadata();
                objectMetadata.setContentType("application/pdf");
                objectMetadata.setContentLength(pdfBytes.length);

                amazonS3Client.putObject(new PutObjectRequest(bucketName, fileName, inputStream, objectMetadata));

                return "https://" + bucketName + ".s3.eu-north-1.amazonaws.com/" + fileName;
            } catch (Exception e) {
                throw new RuntimeException("Hiba a PDF generálásakor és S3 feltöltésekor: " + e.getMessage(), e);
            }
        }
    }

}
