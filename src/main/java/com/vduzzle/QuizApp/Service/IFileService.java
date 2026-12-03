package com.vduzzle.QuizApp.Service;

import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.util.Map;

public interface IFileService {

    String saveFile(MultipartFile file, String name);

    byte[] loadCorrespondingFile(String fileKey);

    String generateAndServeReportToS3(Map<String, Object> quizData);

    File createTempDirectory(String dirName);
}