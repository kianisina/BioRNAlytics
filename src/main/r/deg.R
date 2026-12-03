args <- commandArgs(trailingOnly = TRUE)
if (length(args) == 0) { stop("FATAL ERROR: No job directory provided!") }
job_dir <- args[1]
setwd(job_dir)
cat("Starting DESeq2 Analysis in directory:", job_dir, "\n")

# LOAD LIBRARIES
suppressPackageStartupMessages(library(DESeq2))
suppressPackageStartupMessages(library(ggplot2))
suppressPackageStartupMessages(library(ggrepel))
suppressPackageStartupMessages(library(jsonlite))
suppressPackageStartupMessages(library(AnnotationDbi))


# ---------------------------------------------------------------
# USER OPTIONS
# The backend writes options.json into the job folder. Every value has a
# default, so old jobs without options.json still run as before.
# ---------------------------------------------------------------
defaults <- list(
  padjThreshold   = 0.05,      # adjusted p-value cut-off for "significant"
  log2fcThreshold = 1,         # |log2 fold change| cut-off for up/down
  minCount        = 10,        # drop genes with fewer total counts
  organism        = "human",   # "human", "mouse" or "none" (no symbol lookup)
  heatmapTopN     = 50,        # number of genes in each heatmap
  heatmapScaling  = "zscore",  # "zscore" (centre + scale) or "center"
  comparisons     = NULL       # data.frame(group1, group2); NULL = all pairs
)

opts <- defaults
if (file.exists("options.json")) {
  user_opts <- fromJSON("options.json", simplifyVector = TRUE)
  for (name in names(user_opts)) {
    if (!is.null(user_opts[[name]])) opts[[name]] <- user_opts[[name]]
  }
}

padj_cut   <- as.numeric(opts$padjThreshold)
lfc_cut    <- as.numeric(opts$log2fcThreshold)
min_count  <- as.numeric(opts$minCount)
top_n      <- as.integer(opts$heatmapTopN)
scaling    <- as.character(opts$heatmapScaling)
organism   <- as.character(opts$organism)

cat("Options: padj <", padj_cut, "| |log2FC| >", lfc_cut,
    "| min counts", min_count, "| organism", organism,
    "| heatmap top", top_n, "genes,", scaling, "\n")


# READ THE DATA
# Read the first few lines to detect the separator
sample_lines <- readLines("counts.csv", n = 5)

# Grab the first line that does NOT start with a '#'
first_data_line <- sample_lines[!grepl("^#", sample_lines)][1]

# check if the actual data uses tabs or commas
if (grepl("\t", first_data_line)) {
  cat("Detected Tab-Separated featureCounts file.\n")
  counts <- read.delim("counts.csv", comment.char="#", check.names=FALSE, row.names=1)
} else {
  cat("Detected Comma-Separated CSV file.\n")
  counts <- read.csv("counts.csv", comment.char="#", check.names=FALSE, row.names=1)
}

coldata <- read.csv("coldata.csv", row.names=1, check.names=FALSE)

# Clean up BAM/SAM suffixes
colnames(counts) <- basename(colnames(counts))
colnames(counts) <- gsub("\\.bam$", "", colnames(counts), ignore.case = TRUE)
colnames(counts) <- gsub("\\.sam$", "", colnames(counts), ignore.case = TRUE)
colnames(counts) <- gsub("\\.sorted$", "", colnames(counts), ignore.case = TRUE)

# If it's a raw featureCounts file, delete the genomic metadata columns.
metadata_cols <- c("Chr", "Start", "End", "Strand", "Length")
counts <- counts[, !(colnames(counts) %in% metadata_cols), drop=FALSE]

# DATA WRANGLING & SAFETY CHECKS
coldata$condition <- as.factor(coldata$condition)
common_samples <- intersect(colnames(counts), rownames(coldata))

if (length(common_samples) == 0) {
  stop("FATAL ERROR: Sample names in coldata do not match the counts matrix!")
}

missing_samples <- setdiff(rownames(coldata), colnames(counts))
if (length(missing_samples) > 0) {
  cat("WARNING: These samples are not in the count matrix and are ignored:",
      paste(missing_samples, collapse=", "), "\n")
}

counts <- counts[, common_samples, drop=FALSE]
coldata <- coldata[common_samples, , drop=FALSE]
coldata$condition <- droplevels(coldata$condition)
if (nlevels(coldata$condition) < 2) {
  stop("FATAL ERROR: At least 2 groups with samples in the count matrix are needed.")
}
counts <- round(counts)


cat("Running Core DESeq2 Model...\n")
dds <- DESeqDataSetFromMatrix(countData = counts, colData = coldata, design = ~ condition)

# Filter low-count genes BEFORE fitting the model. This is the standard
# DESeq2 workflow: it is faster and keeps near-empty genes out of the
# dispersion estimation.
keep <- rowSums(counts(dds)) >= min_count
cat("Keeping", sum(keep), "of", length(keep), "genes with at least", min_count, "counts.\n")
dds <- dds[keep,]

dds <- DESeq(dds)


cat("Generating PCA Plot...\n")
# VST (Variance Stabilizing Transformation) normalizes data for PCA
vsd <- vst(dds, blind=FALSE)
pcaData <- plotPCA(vsd, intgroup=c("condition"), returnData=TRUE)
percentVar <- round(100 * attr(pcaData, "percentVar"))

pca_plot <- ggplot(pcaData, aes(PC1, PC2, color=condition)) +
  geom_point(size=3) +
  geom_text_repel(aes(label = rownames(pcaData)),
                  size = 4,
                  box.padding = 0.5,
                  point.padding = 0.5,
                  segment.color = "grey50")+
  labs(title="PCA Plot: Sample Clustering",
       x=paste0("PC1: ", percentVar[1], "% variance"),
       y=paste0("PC2: ", percentVar[2], "% variance"))

ggsave("dataset_pca.png", plot=pca_plot, width=8, height=6, dpi=300)


# ---------------------------------------------------------------
# GENE SYMBOL LOOKUP (depends on the chosen organism)
# ---------------------------------------------------------------
annotation_db <- NULL
id_prefix <- NULL
if (organism == "human") {
  db_package <- "org.Hs.eg.db"; id_prefix <- "^ENSG"
} else if (organism == "mouse") {
  db_package <- "org.Mm.eg.db"; id_prefix <- "^ENSMUSG"
} else {
  db_package <- NULL
}

if (!is.null(db_package)) {
  if (requireNamespace(db_package, quietly = TRUE)) {
    annotation_db <- getExportedValue(db_package, db_package)
  } else {
    cat("WARNING: R package", db_package, "is not installed. Gene IDs are kept without symbols.\n")
  }
}

add_symbols <- function(gene_ids) {
  if (is.null(annotation_db) || !any(grepl(id_prefix, gene_ids))) return(NULL)
  # featureCounts sometimes leaves version numbers (e.g. ENSG000.14)
  clean_ids <- gsub("\\.[0-9]+$", "", gene_ids)
  symbols <- suppressMessages(mapIds(annotation_db,
                                     keys = clean_ids,
                                     column = "SYMBOL",
                                     keytype = "ENSEMBL",
                                     multiVals = "first"))
  symbols <- unname(symbols)
  # Keep the original ID if a gene has no known symbol, so it isn't blank
  symbols[is.na(symbols)] <- gene_ids[is.na(symbols)]
  symbols
}

gene_symbols <- add_symbols(rownames(dds))
if (!is.null(gene_symbols)) cat("Translated Ensembl IDs to gene symbols (", organism, ").\n")


# ---------------------------------------------------------------
# COMPARISONS
# The user chooses which comparisons to run and in which direction
# (group1 vs group2 means: log2FC > 0 = higher in group1).
# Without a choice, every pair is compared ONCE (A vs B, not also B vs A).
# ---------------------------------------------------------------
conditions <- levels(coldata$condition)

if (!is.null(opts$comparisons) && length(opts$comparisons) > 0 && nrow(as.data.frame(opts$comparisons)) > 0) {
  comp_df <- as.data.frame(opts$comparisons, stringsAsFactors = FALSE)
  pairs <- t(as.matrix(comp_df[, c("group1", "group2")]))
} else {
  pairs <- combn(conditions, 2)
  # Show "later group vs first group", so the first group acts as reference
  pairs <- pairs[c(2, 1), , drop=FALSE]
}

cat("Running", ncol(pairs), "comparison(s)...\n")

for (i in seq_len(ncol(pairs))) {

  group1 <- pairs[1, i]
  group2 <- pairs[2, i]
  comparison_name <- paste0(group1, "_vs_", group2)

  if (!(group1 %in% conditions) || !(group2 %in% conditions) || group1 == group2) {
    cat("WARNING: Skipping", comparison_name, "- group not found in the data.\n")
    next
  }
  cat("Processing:", comparison_name, "\n")

  res <- results(dds, contrast=c("condition", group1, group2), alpha=padj_cut)
  res_df <- as.data.frame(res)

  # Add Significance categories using the user's thresholds
  res_df$Significance <- "Not Significant"
  valid_rows <- !is.na(res_df$padj)
  res_df$Significance[valid_rows & res_df$padj < padj_cut & res_df$log2FoldChange >  lfc_cut] <- "Upregulated"
  res_df$Significance[valid_rows & res_df$padj < padj_cut & res_df$log2FoldChange < -lfc_cut] <- "Downregulated"

  # Explicitly save Gene Names as a real column so Vue can read it
  res_df$Gene <- rownames(res_df)
  if (!is.null(gene_symbols)) res_df$Symbol <- gene_symbols

  # Sort by adjusted p-value, so the CSV and the heatmap start with the
  # strongest genes (NA p-values go to the end).
  res_df <- res_df[order(res_df$padj, na.last = TRUE), ]

  cat("Generating Heatmap matrix for", comparison_name, "\n")

  # Top N significant genes by lowest adjusted p-value (res_df is sorted)
  is_sig <- !is.na(res_df$padj) & res_df$padj < padj_cut
  top_genes <- head(res_df$Gene[is_sig], top_n)

  if (length(top_genes) > 0) {
    mat <- assay(vsd)[top_genes, , drop=FALSE]

    if (scaling == "zscore") {
      # Z-score per gene: centre on the mean and divide by the standard deviation
      mat <- t(scale(t(mat)))
      mat[is.na(mat)] <- 0  # genes with zero variance
    } else {
      # Centre only: difference from the gene's mean (log2 scale)
      mat <- mat - rowMeans(mat)
    }

    # Cluster genes so similar patterns sit next to each other
    if (nrow(mat) > 1) {
      gene_tree <- hclust(dist(mat))
      mat <- mat[gene_tree$order, , drop=FALSE]
    }

    heatmap_df <- as.data.frame(mat)
    heatmap_df$Gene <- rownames(heatmap_df)
    if ("Symbol" %in% colnames(res_df)) {
      heatmap_df$Symbol <- res_df$Symbol[match(heatmap_df$Gene, res_df$Gene)]
    }

    write.csv(heatmap_df, file=paste0(comparison_name, "_heatmap.csv"), row.names=FALSE)
  } else {
    cat("No significant genes for", comparison_name, "- no heatmap written.\n")
  }

  write.csv(res_df, file=paste0(comparison_name, "_results.csv"), row.names=FALSE)
}

# Save the options that were actually used, for reproducibility
used <- opts
used$comparisons <- data.frame(group1 = pairs[1, ], group2 = pairs[2, ])
writeLines(toJSON(used, auto_unbox = TRUE, pretty = TRUE), "options_used.json")

writeLines("done", "status.txt")
cat("PIPELINE COMPLETED SUCCESSFULLY!\n")
