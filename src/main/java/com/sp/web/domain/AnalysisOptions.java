package com.sp.web.domain;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

/**
 * Analysis settings the user can choose in the frontend.
 * They are stored with the job and written to options.json, which deg.R reads.
 * Every field has a default, so a request without options behaves like before.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AnalysisOptions {

    private Double padjThreshold = 0.05;
    private Double log2fcThreshold = 1.0;
    private Integer minCount = 10;
    private String organism = "human";        // human | mouse | none
    private Integer heatmapTopN = 50;
    private String heatmapScaling = "zscore"; // zscore | center
    private List<Comparison> comparisons = new ArrayList<>();

    /** One comparison: group1 vs group2 (log2FC > 0 means higher in group1). */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Comparison {
        private String group1;
        private String group2;
    }

    /**
     * Fills missing values with defaults and rejects invalid input.
     *
     * @param groupNames the groups defined in the design matrix
     * @throws IllegalArgumentException with a message the user can understand
     */
    public void validate(Set<String> groupNames) {
        if (padjThreshold == null) padjThreshold = 0.05;
        if (log2fcThreshold == null) log2fcThreshold = 1.0;
        if (minCount == null) minCount = 10;
        if (organism == null) organism = "human";
        if (heatmapTopN == null) heatmapTopN = 50;
        if (heatmapScaling == null) heatmapScaling = "zscore";
        if (comparisons == null) comparisons = new ArrayList<>();

        if (padjThreshold <= 0 || padjThreshold > 1) {
            throw new IllegalArgumentException("Der p-Wert-Schwellenwert muss zwischen 0 und 1 liegen.");
        }
        if (log2fcThreshold < 0 || log2fcThreshold > 20) {
            throw new IllegalArgumentException("Der log2-Fold-Change-Schwellenwert muss zwischen 0 und 20 liegen.");
        }
        if (minCount < 0 || minCount > 1_000_000) {
            throw new IllegalArgumentException("Die minimale Count-Zahl muss zwischen 0 und 1.000.000 liegen.");
        }
        if (!Set.of("human", "mouse", "none").contains(organism)) {
            throw new IllegalArgumentException("Unbekannter Organismus: " + organism);
        }
        if (heatmapTopN < 2 || heatmapTopN > 500) {
            throw new IllegalArgumentException("Die Anzahl der Heatmap-Gene muss zwischen 2 und 500 liegen.");
        }
        if (!Set.of("zscore", "center").contains(heatmapScaling)) {
            throw new IllegalArgumentException("Unbekannte Heatmap-Skalierung: " + heatmapScaling);
        }

        Set<String> seen = new HashSet<>();
        for (Comparison c : comparisons) {
            if (c == null || c.getGroup1() == null || c.getGroup2() == null) {
                throw new IllegalArgumentException("Ein Vergleich ist unvollständig.");
            }
            if (!groupNames.contains(c.getGroup1()) || !groupNames.contains(c.getGroup2())) {
                throw new IllegalArgumentException(
                    "Vergleich " + c.getGroup1() + " vs " + c.getGroup2() + " enthält eine unbekannte Gruppe.");
            }
            if (c.getGroup1().equals(c.getGroup2())) {
                throw new IllegalArgumentException("Eine Gruppe kann nicht mit sich selbst verglichen werden.");
            }
            if (!seen.add(c.getGroup1() + "\u0000" + c.getGroup2())) {
                throw new IllegalArgumentException(
                    "Der Vergleich " + c.getGroup1() + " vs " + c.getGroup2() + " ist doppelt ausgewählt.");
            }
        }
    }
}
