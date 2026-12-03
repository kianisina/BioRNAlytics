package com.sp.web.domain;

import java.io.IOException;
import java.util.List;

import org.springframework.web.multipart.MultipartFile;

public interface AnalysisService {
    // Handles the initial file upload and returns a temporary file ID
    String uploadTemporaryFile(MultipartFile file, User user) throws IOException;
    
    // Takes the uploaded file, the design matrix and the user's analysis options
    // (JSON, may be null for defaults), and starts the DB/R process
    AnalysisJob createAndStartJob(String tempFileId, String designMatrixJson, String optionsJson, User user) throws Exception;

    List<AnalysisJob> getUserJobs(String username);
    
    List<String> getAvailableComparisons(String username, String jobId);
}