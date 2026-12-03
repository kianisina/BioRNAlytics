package com.sp.web.domain;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sp.web.config.RabbitMQConfig;

@Service
public class AnalysisServiceImpl implements AnalysisService {

    @Autowired
    private AnalysisJobRepository jobRepository;
    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Value("${app.storage.base-dir:/var/bioinformatics/data}")
    private String baseStorageDir;

    @Override
    public String uploadTemporaryFile(MultipartFile file, User user) throws IOException {
        String tempFileId = UUID.randomUUID().toString();
        
        // Save to a "staging" directory first
        Path stagingDir = Paths.get(baseStorageDir, "staging");
        Files.createDirectories(stagingDir);
        
        File tempFile = new File(stagingDir.toFile(), tempFileId + ".csv");
        file.transferTo(tempFile);
        
        return tempFileId;
    }

    // Group and sample names end up in file names and in coldata.csv, so only
    // allow characters that are safe there (no commas, slashes or spaces).
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-fA-F-]{36}");

    @Override
    public AnalysisJob createAndStartJob(String tempFileId, String designMatrixJson, String optionsJson, User user) throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // Parse and check all user input BEFORE a job is created, so invalid
        // input gives a clear error message instead of a failed job.
        if (tempFileId == null || !UUID_PATTERN.matcher(tempFileId).matches()) {
            throw new IllegalArgumentException("Ungültige Datei-ID. Bitte die Datei erneut hochladen.");
        }

        Map<String, List<String>> designMatrix = mapper.readValue(
            designMatrixJson, new TypeReference<LinkedHashMap<String, List<String>>>() {}
        );
        if (designMatrix.size() < 2) {
            throw new IllegalArgumentException("Es werden mindestens 2 Gruppen benötigt.");
        }
        Set<String> allSamples = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : designMatrix.entrySet()) {
            checkName(entry.getKey(), "Gruppenname");
            if (entry.getKey().contains("_vs_")) {
                throw new IllegalArgumentException("Gruppennamen dürfen nicht \"_vs_\" enthalten: " + entry.getKey());
            }
            if (entry.getValue() == null || entry.getValue().isEmpty()) {
                throw new IllegalArgumentException("Gruppe " + entry.getKey() + " hat keine Samples.");
            }
            for (String sample : entry.getValue()) {
                checkName(sample, "Sample-Name");
                if (!allSamples.add(sample)) {
                    throw new IllegalArgumentException("Sample " + sample + " ist mehreren Gruppen zugeordnet.");
                }
            }
        }

        AnalysisOptions options = (optionsJson == null || optionsJson.isBlank())
            ? new AnalysisOptions()
            : mapper.readValue(optionsJson, AnalysisOptions.class);
        options.validate(designMatrix.keySet());

        String jobId = UUID.randomUUID().toString();

        // Save Initial Job State to DB
        AnalysisJob job = new AnalysisJob();
        job.setId(jobId);
        job.setUsername(user.getUsername());
        job.setStatus("RUNNING");
        job.setCreatedAt(LocalDateTime.now());
        job.setOptions(options);
        jobRepository.save(job);

        try {
            job.setComparisonSummary(buildComparisonSummary(designMatrix, options));

            // Setup Permanent Directory
            Path userJobDir = Paths.get(baseStorageDir, user.getUsername(), jobId);
            Files.createDirectories(userJobDir);

            // Move the staged file to the permanent directory
            Path stagedFilePath = Paths.get(baseStorageDir, "staging", tempFileId + ".csv");
            Path permanentCountsPath = Paths.get(userJobDir.toString(), "counts.csv");
            Files.move(stagedFilePath, permanentCountsPath, StandardCopyOption.REPLACE_EXISTING);
            job.setCountFilePath(permanentCountsPath.toString());

            // Generate coldata.csv
            File colDataFile = new File(userJobDir.toFile(), "coldata.csv");
            try (PrintWriter pw = new PrintWriter(new FileWriter(colDataFile))) {
                pw.println("sample_id,condition");
                for (Map.Entry<String, List<String>> entry : designMatrix.entrySet()) {
                    for (String sample : entry.getValue()) {
                        pw.println(sample + "," + entry.getKey());
                    }
                }
            }
            job.setColDataFilePath(colDataFile.getAbsolutePath());

            // Write the user's options for deg.R
            mapper.writerWithDefaultPrettyPrinter()
                  .writeValue(new File(userJobDir.toFile(), "options.json"), options);


            // Update Job
            job.setStatus("COMPLETED");
            job.setPlotFileName("volcano.png"); // Mocked
            job.setCsvFileName("results.csv");  // Mocked
            
            job.setStatus("QUEUED");
            jobRepository.save(job);

            // Drop the jobId into the RabbitMQ queue
            rabbitTemplate.convertAndSend(RabbitMQConfig.DESEQ2_QUEUE, job.getId());
            return job;

        } catch (Exception e) {
            job.setStatus("FAILED");
            jobRepository.save(job);
            throw e;
        }
    }

    private static void checkName(String name, String label) {
        if (name == null || !SAFE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(label + " \"" + name
                + "\" ist ungültig. Erlaubt sind Buchstaben, Zahlen, Punkt, Bindestrich und Unterstrich.");
        }
    }

    /** Short text for the history, e.g. "Ser vs control, p38 vs control". */
    private static String buildComparisonSummary(Map<String, List<String>> designMatrix, AnalysisOptions options) {
        if (options.getComparisons().isEmpty()) {
            return String.join(" vs ", designMatrix.keySet()) + " (alle Paare)";
        }
        List<String> parts = new ArrayList<>();
        for (AnalysisOptions.Comparison c : options.getComparisons()) {
            parts.add(c.getGroup1() + " vs " + c.getGroup2());
        }
        return String.join(", ", parts);
    }

    @Override
    public List<AnalysisJob> getUserJobs(String username) {
       
        return jobRepository.findByUsernameOrderByCreatedAtDesc(username);
    }

    @Override
    public List<String> getAvailableComparisons(String username, String jobId) {
        Path jobDir = Paths.get(baseStorageDir, username, jobId);
        List<String> comparisons = new ArrayList<>();

        try {
            if (Files.exists(jobDir)) {
                // Scan the directory for files
                try (Stream<Path> paths = Files.list(jobDir)) {
                    paths.forEach(path -> {
                    String filename = path.getFileName().toString();
                    if (filename.endsWith("_results.csv")) {
                        // Extract the name
                        comparisons.add(filename.replace("_results.csv", ""));
                    }
                    });
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
        return comparisons;
    }
}