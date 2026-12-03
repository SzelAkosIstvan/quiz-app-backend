package com.vduzzle.QuizApp.controller;

import com.vduzzle.QuizApp.Service.FileService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequestMapping("/file")
public class FileController {
    @Autowired
    private FileService fileService;

    @PostMapping("/upload")
    public ResponseEntity<Object> saveFile(@RequestParam(required = true) MultipartFile file,
                                           @RequestParam(required = false) String fileName) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Something went wrong while uploading an image");
        }
        return ResponseEntity.ok(fileService.saveFile(file, fileName));
    }

    @PostMapping("/generate-report")
    public ResponseEntity<Object> generateReport(@RequestParam(required = true) Map<String, Object> quizData) {
        try {
            String s3Url = fileService.generateAndServeReportToS3(quizData);
            return ResponseEntity.ok(s3Url);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(e.getMessage());
        }
    }

    @GetMapping("/load")
    public ResponseEntity<Object> loadFile(@RequestParam(required = true) String fileKey) {
        if (fileKey == null || fileKey.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("File key is required");
        }
        try {
            byte[] fileBytes = fileService.loadCorrespondingFile(fileKey);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM); // Vagy PDF/JPEG beállítás a kiterjesztéstől függően
            headers.setContentDispositionFormData("attachment", fileKey);

            return new ResponseEntity<>(fileBytes, headers, HttpStatus.OK);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Fájl nem található az S3-on");
        }
    }
}