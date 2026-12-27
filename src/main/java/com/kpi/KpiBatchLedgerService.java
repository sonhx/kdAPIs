package com.kpi;

import jakarta.annotation.PostConstruct;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Shared Multi-Batch Upload Ledger & Safeguard Service (V109).
 *
 * Implements an event-sourced, soft-archiving batch ledger so KPI data can be
 * uploaded incrementally across multiple fractions (APPEND), corrected selectively
 * (REPLACE_BATCH), replaced wholly (REPLACE_ALL), deleted per-batch or per-period
 * (DELETE_BATCH / DELETE_ALL), and rolled back atomically (RESTORE).
 *
 * Six mistake-prevention guardrails:
 *  1. Explicit intent gate (MODE_REQUIRED if >= 1 active batch and upload_mode omitted)
 *  2. Non-mutating Dry-Run preview (Before -> Incoming -> After + alternative mode projections)
 *  3. Automated anomaly detection (SHA-256 exact match, filename/label/org collision,
 *     identical numbers, shared-denominator trap, mathematical bounds)
 *  4. Rich batch provenance (batch_no, batch_label, org, file_name, uploader, timestamp)
 *  5. Non-destructive soft-archive & atomic operation restore + audit log
 *  6. Period approval lock & V108 input_profile isolation
 */
@Service
public class KpiBatchLedgerService {

    private static final Logger log = LoggerFactory.getLogger(KpiBatchLedgerService.class);

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";
    public static final String STATUS_DELETED = "DELETED";

    public enum UploadMode {
        APPEND,
        REPLACE_BATCH,
        REPLACE_ALL;

        public static UploadMode parse(String raw) {
            if (raw == null || raw.trim().isEmpty()) return null;
            String clean = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
            switch (clean) {
                case "APPEND":
                case "ACCUMULATE":
                case "ADD":
                case "ADD_BATCH":
                    return APPEND;
                case "REPLACE_BATCH":
                case "REPLACE_ONE":
                    return REPLACE_BATCH;
                case "REPLACE_ALL":
                case "REPLACE":
                case "OVERWRITE":
                    return REPLACE_ALL;
                default:
                    return null;
            }
        }
    }

    public static final class BatchRecord {
        public Long id;
        public String batchId;
        public String kpiCode;
        public String periodCode;
        public String reportPeriodLabel;
        public String inputProfile;
        public int batchNo;
        public String batchLabel;
        public String sourceOrgId;
        public String sourceOrgName;
        public String sourceMode;
        public String uploadMode;
        public String status;
        public String shortShape;
        public Double numerator;
        public Double denominator;
        public Double scoreValue;
        public Integer sampleSize;
        public boolean sharedDenominator;
        public Double computedValue;
        public int rowCount;
        public String metricsJson;
        public String fileName;
        public String fileSha256;
        public String notes;
        public String operationId;
        public String replacesBatchId;
        public String supersededByBatchId;
        public String supersededOperationId;
        public Integer uploadedBy;
        public String uploadedByName;
        public String uploadedAt;
        public Integer archivedBy;
        public String archivedAt;
    }

    public static final class IncomingBatch {
        public String kpiCode;
        public String periodCode;
        public String reportPeriodLabel;
        public String inputProfile;
        public KpiShortFormController.ShortShape shortShape;
        public Double numerator;
        public Double denominator;
        public Double scoreValue;
        public Integer sampleSize;
        public boolean sharedDenominator;
        public Double computedValue;
        public int rowCount;
        public String metricsJson;
        public String sourceMode;
        public String batchLabel;
        public String sourceOrgId;
        public String sourceOrgName;
        public String fileName;
        public String fileSha256;
        public String notes;
        public Integer uploadedBy;
        public String uploadedByName;
    }

    public static final class AggregateSnapshot {
        public final int activeBatchCount;
        public final String shortShape;
        public final Double numerator;
        public final Double denominator;
        public final Double scoreValue;
        public final Integer sampleSize;
        public final boolean sharedDenominator;
        public final Double computedValue;
        public final String error;

        public AggregateSnapshot(
                int activeBatchCount,
                String shortShape,
                Double numerator,
                Double denominator,
                Double scoreValue,
                Integer sampleSize,
                boolean sharedDenominator,
                Double computedValue,
                String error) {
            this.activeBatchCount = activeBatchCount;
            this.shortShape = shortShape;
            this.numerator = numerator;
            this.denominator = denominator;
            this.scoreValue = scoreValue;
            this.sampleSize = sampleSize;
            this.sharedDenominator = sharedDenominator;
            this.computedValue = computedValue;
            this.error = error;
        }

        public static AggregateSnapshot empty(String shortShape) {
            return new AggregateSnapshot(0, shortShape, null, null, null, null, false, null, null);
        }

        public static AggregateSnapshot error(int count, String shortShape, String message) {
            return new AggregateSnapshot(count, shortShape, null, null, null, null, false, null, message);
        }
    }

    public static final class GuardrailIssue {
        public final String code;
        public final String severity; // "BLOCK" | "HIGH" | "WARN"
        public final String message;
        public final String suggestedMode;
        public final String suggestedTargetBatchId;
        public final String suggestedTargetLabel;

        public GuardrailIssue(
                String code,
                String severity,
                String message,
                String suggestedMode,
                String suggestedTargetBatchId,
                String suggestedTargetLabel) {
            this.code = code;
            this.severity = severity;
            this.message = message;
            this.suggestedMode = suggestedMode;
            this.suggestedTargetBatchId = suggestedTargetBatchId;
            this.suggestedTargetLabel = suggestedTargetLabel;
        }
    }

    public static final class RosterOverlapResult {
        public final int totalIncomingRows;
        public final int duplicateCount;
        public final int uniqueNewCount;
        public final Set<String> duplicateKeys;
        public final List<String> sampleDuplicateLabels;
        public final String mostOverlappingBatchId;
        public final String mostOverlappingBatchLabel;
        public final int mostOverlappingCount;

        public RosterOverlapResult(
                int totalIncomingRows,
                int duplicateCount,
                Set<String> duplicateKeys,
                List<String> sampleDuplicateLabels,
                String mostOverlappingBatchId,
                String mostOverlappingBatchLabel,
                int mostOverlappingCount) {
            this.totalIncomingRows = totalIncomingRows;
            this.duplicateCount = duplicateCount;
            this.uniqueNewCount = Math.max(0, totalIncomingRows - duplicateCount);
            this.duplicateKeys = Collections.unmodifiableSet(duplicateKeys);
            this.sampleDuplicateLabels = Collections.unmodifiableList(sampleDuplicateLabels);
            this.mostOverlappingBatchId = mostOverlappingBatchId;
            this.mostOverlappingBatchLabel = mostOverlappingBatchLabel;
            this.mostOverlappingCount = mostOverlappingCount;
        }
    }

    public static final class PreviewReport {
        public boolean requiresModeSelection;
        public UploadMode effectiveMode;
        public String targetBatchId;
        public KpiBatchPolicyRegistry.AccumulationPolicy policy;
        public boolean appendAllowed;
        public String appendDisabledReason;
        public AggregateSnapshot before;
        public AggregateSnapshot incoming;
        public AggregateSnapshot after;
        public AggregateSnapshot appendProjection;
        public AggregateSnapshot replaceAllProjection;
        public RosterOverlapResult rosterOverlap;
        public final List<GuardrailIssue> hardErrors = new ArrayList<>();
        public final List<GuardrailIssue> warnings = new ArrayList<>();
        public final List<BatchRecord> activeBatches = new ArrayList<>();

        public boolean hasHardErrors() {
            return !hardErrors.isEmpty();
        }

        public boolean hasWarnings() {
            return !warnings.isEmpty();
        }
    }

    public static final class CommitOutcome {
        public final String operationId;
        public final UploadMode uploadMode;
        public final BatchRecord createdBatch;
        public final List<BatchRecord> activeBatches;
        public final AggregateSnapshot aggregate;
        public final List<String> archivedBatchIds;

        public CommitOutcome(
                String operationId,
                UploadMode uploadMode,
                BatchRecord createdBatch,
                List<BatchRecord> activeBatches,
                AggregateSnapshot aggregate,
                List<String> archivedBatchIds) {
            this.operationId = operationId;
            this.uploadMode = uploadMode;
            this.createdBatch = createdBatch;
            this.activeBatches = activeBatches;
            this.aggregate = aggregate;
            this.archivedBatchIds = archivedBatchIds;
        }
    }

    public static final class MutationOutcome {
        public final String operationId;
        public final String actionType;
        public final List<BatchRecord> activeBatches;
        public final AggregateSnapshot aggregate;
        public final List<String> affectedBatchIds;
        public final String error;

        public MutationOutcome(
                String operationId,
                String actionType,
                List<BatchRecord> activeBatches,
                AggregateSnapshot aggregate,
                List<String> affectedBatchIds,
                String error) {
            this.operationId = operationId;
            this.actionType = actionType;
            this.activeBatches = activeBatches;
            this.aggregate = aggregate;
            this.affectedBatchIds = affectedBatchIds;
            this.error = error;
        }
    }

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    public KpiBatchLedgerService() {
    }

    public KpiBatchLedgerService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void ensureTablesExist() {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.execute(
                    "IF NOT EXISTS (SELECT 1 FROM sys.objects WHERE object_id = OBJECT_ID(N'dbo.kpi_upload_batches') AND type = N'U') "
                            + "BEGIN "
                            + "CREATE TABLE dbo.kpi_upload_batches ("
                            + "  id BIGINT IDENTITY(1,1) NOT NULL PRIMARY KEY, "
                            + "  batch_id NVARCHAR(50) NOT NULL UNIQUE, "
                            + "  kpi_code NVARCHAR(20) NOT NULL, "
                            + "  period_code NVARCHAR(60) NOT NULL, "
                            + "  report_period_label NVARCHAR(80) NULL, "
                            + "  input_profile NVARCHAR(30) NOT NULL DEFAULT N'ADMIN_SHORT', "
                            + "  batch_no INT NOT NULL DEFAULT 1, "
                            + "  batch_label NVARCHAR(200) NULL, "
                            + "  source_org_id NVARCHAR(60) NULL, "
                            + "  source_org_name NVARCHAR(200) NULL, "
                            + "  source_mode NVARCHAR(30) NOT NULL DEFAULT N'EXCEL_UPLOAD', "
                            + "  upload_mode NVARCHAR(20) NOT NULL DEFAULT N'APPEND', "
                            + "  status NVARCHAR(20) NOT NULL DEFAULT N'ACTIVE', "
                            + "  short_shape NVARCHAR(20) NULL, "
                            + "  numerator DECIMAL(18,4) NULL, "
                            + "  denominator DECIMAL(18,4) NULL, "
                            + "  score_value DECIMAL(8,2) NULL, "
                            + "  sample_size INT NULL, "
                            + "  shared_denominator BIT NOT NULL DEFAULT 0, "
                            + "  computed_value DECIMAL(18,4) NULL, "
                            + "  row_count INT NOT NULL DEFAULT 0, "
                            + "  metrics_json NVARCHAR(MAX) NULL, "
                            + "  file_name NVARCHAR(255) NULL, "
                            + "  file_sha256 NVARCHAR(64) NULL, "
                            + "  notes NVARCHAR(1000) NULL, "
                            + "  operation_id NVARCHAR(50) NOT NULL, "
                            + "  replaces_batch_id NVARCHAR(50) NULL, "
                            + "  superseded_by_batch_id NVARCHAR(50) NULL, "
                            + "  superseded_operation_id NVARCHAR(50) NULL, "
                            + "  uploaded_by INT NULL, "
                            + "  uploaded_by_name NVARCHAR(150) NULL, "
                            + "  uploaded_at DATETIME2 NOT NULL DEFAULT SYSDATETIME(), "
                            + "  archived_by INT NULL, "
                            + "  archived_at DATETIME2 NULL"
                            + "); "
                            + "END"
            );
            jdbcTemplate.execute(
                    "IF NOT EXISTS (SELECT 1 FROM sys.objects WHERE object_id = OBJECT_ID(N'dbo.kpi_batch_audit_log') AND type = N'U') "
                            + "BEGIN "
                            + "CREATE TABLE dbo.kpi_batch_audit_log ("
                            + "  id BIGINT IDENTITY(1,1) NOT NULL PRIMARY KEY, "
                            + "  operation_id NVARCHAR(50) NOT NULL, "
                            + "  kpi_code NVARCHAR(20) NOT NULL, "
                            + "  period_code NVARCHAR(60) NOT NULL, "
                            + "  input_profile NVARCHAR(30) NOT NULL, "
                            + "  action_type NVARCHAR(30) NOT NULL, "
                            + "  affected_batch_ids NVARCHAR(MAX) NULL, "
                            + "  before_value DECIMAL(18,4) NULL, "
                            + "  after_value DECIMAL(18,4) NULL, "
                            + "  warnings_acknowledged NVARCHAR(MAX) NULL, "
                            + "  actor_id INT NULL, "
                            + "  actor_name NVARCHAR(150) NULL, "
                            + "  reason NVARCHAR(500) NULL, "
                            + "  created_at DATETIME2 NOT NULL DEFAULT SYSDATETIME()"
                            + "); "
                            + "END"
            );
        } catch (Exception e) {
            log.debug("ensureTablesExist notice: {}", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Utility: SHA-256 & Normalization
    // -------------------------------------------------------------------------
    public static String computeSha256(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public static String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    public static String defaultBatchLabel(String explicitLabel, String sourceOrgName, String fileName, int batchNo) {
        if (explicitLabel != null && !explicitLabel.trim().isEmpty()) {
            return explicitLabel.trim();
        }
        if (sourceOrgName != null && !sourceOrgName.trim().isEmpty()) {
            return sourceOrgName.trim();
        }
        if (fileName != null && !fileName.trim().isEmpty()) {
            String base = fileName.trim();
            int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
            if (slash >= 0) base = base.substring(slash + 1);
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            if (!base.isEmpty()) {
                return "Đợt " + batchNo + " (" + base + ")";
            }
        }
        return "Đợt " + batchNo;
    }

    // -------------------------------------------------------------------------
    // Period Lock Check (Approval Guard)
    // -------------------------------------------------------------------------
    public boolean isPeriodApproved(String kpiCode, String periodCode) {
        if (jdbcTemplate == null || kpiCode == null || periodCode == null) return false;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 dp.is_approved "
                            + "FROM dbo.kpi_data_points dp "
                            + "INNER JOIN dbo.kpi_definitions kd ON kd.kpi_id = dp.kpi_id "
                            + "INNER JOIN dbo.period_instances pi ON pi.period_id = dp.period_id "
                            + "WHERE UPPER(kd.kpi_code) = ? AND pi.period_code = ? AND dp.department_id IS NULL "
                            + "ORDER BY dp.data_id DESC",
                    kpiCode.trim().toUpperCase(Locale.ROOT),
                    periodCode.trim()
            );
            if (rows.isEmpty()) return false;
            Object val = rows.get(0).get("is_approved");
            if (val instanceof Boolean) return (Boolean) val;
            if (val instanceof Number) return ((Number) val).intValue() == 1;
            return "1".equals(String.valueOf(val)) || "true".equalsIgnoreCase(String.valueOf(val));
        } catch (Exception e) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Legacy Seed Backfill (Lazy migration for pre-V109 short-form entries)
    // -------------------------------------------------------------------------
    public void ensureLegacyShortFormSeeded(
            String kpiCode,
            String periodCode,
            String reportPeriodLabel,
            KpiShortFormController.ShortShape shape,
            Double numerator,
            Double denominator,
            Double scoreValue,
            Double computedValue,
            String sourceMode,
            String fileName,
            String notes,
            Integer updatedBy) {
        if (jdbcTemplate == null || computedValue == null) return;
        List<BatchRecord> existingAll = listBatches(kpiCode, periodCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT, true);
        if (!existingAll.isEmpty()) return;

        String batchId = UUID.randomUUID().toString();
        String opId = UUID.randomUUID().toString();
        String label = (fileName != null && !fileName.trim().isEmpty())
                ? "Đợt 1 (" + fileName.trim() + ")"
                : "Đợt 1 (Dữ liệu đã lưu)";

        try {
            jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_upload_batches "
                            + "(batch_id, kpi_code, period_code, report_period_label, input_profile, batch_no, batch_label, "
                            + " source_mode, upload_mode, status, short_shape, numerator, denominator, score_value, "
                            + " sample_size, shared_denominator, computed_value, row_count, file_name, notes, operation_id, uploaded_by) "
                            + "VALUES (?, ?, ?, ?, ?, 1, ?, ?, N'LEGACY_SEED', N'ACTIVE', ?, ?, ?, ?, NULL, 0, ?, 1, ?, ?, ?, ?)",
                    batchId,
                    kpiCode,
                    periodCode,
                    reportPeriodLabel,
                    KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                    label,
                    sourceMode != null ? sourceMode : "MANUAL_DIRECT",
                    shape.name(),
                    numerator,
                    denominator,
                    scoreValue,
                    computedValue,
                    fileName,
                    notes,
                    opId,
                    updatedBy
            );
        } catch (Exception e) {
            log.debug("ensureLegacyShortFormSeeded skipped for {} ({}): {}", kpiCode, periodCode, e.getMessage());
        }
    }

    /**
     * Generalized lazy seed for pre-V109 long-form / per-KPI controllers.
     * Preserves the existing table rows' `legacyBatchId` verbatim so pre-existing detail rows
     * become Batch #1 with zero data movement.
     */
    public void ensureLegacyRosterSeeded(
            String kpiCode,
            String periodCode,
            String reportPeriodLabel,
            String inputProfile,
            String legacyBatchId,
            KpiShortFormController.ShortShape shape,
            Double numerator,
            Double denominator,
            Double computedValue,
            int rowCount,
            String sourceMode,
            String fileName,
            String notes,
            Integer uploadedBy) {
        if (jdbcTemplate == null || computedValue == null) return;
        List<BatchRecord> existingAll = listBatches(kpiCode, periodCode, inputProfile, true);
        if (!existingAll.isEmpty()) return;

        String effectiveBatchId = (legacyBatchId != null && !legacyBatchId.trim().isEmpty())
                ? legacyBatchId.trim()
                : UUID.randomUUID().toString();
        String opId = UUID.randomUUID().toString();
        String label = (fileName != null && !fileName.trim().isEmpty())
                ? "Đợt 1 (" + fileName.trim() + ")"
                : "Đợt 1 (Dữ liệu đã lưu)";

        try {
            jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_upload_batches "
                            + "(batch_id, kpi_code, period_code, report_period_label, input_profile, batch_no, batch_label, "
                            + " source_mode, upload_mode, status, short_shape, numerator, denominator, score_value, "
                            + " sample_size, shared_denominator, computed_value, row_count, file_name, notes, operation_id, uploaded_by) "
                            + "VALUES (?, ?, ?, ?, ?, 1, ?, ?, N'LEGACY_SEED', N'ACTIVE', ?, ?, ?, NULL, NULL, 0, ?, ?, ?, ?, ?, ?)",
                    effectiveBatchId,
                    kpiCode,
                    periodCode,
                    reportPeriodLabel,
                    inputProfile,
                    label,
                    sourceMode != null ? sourceMode : "EXCEL_UPLOAD",
                    shape != null ? shape.name() : "COUNT",
                    numerator,
                    denominator,
                    computedValue,
                    rowCount > 0 ? rowCount : 1,
                    fileName,
                    notes,
                    opId,
                    uploadedBy
            );
        } catch (Exception e) {
            log.debug("ensureLegacyRosterSeeded skipped for {} ({}): {}", kpiCode, periodCode, e.getMessage());
        }
    }

    /**
     * Cross-batch natural-key duplicate detection for ROSTER_UNION KPIs.
     * Excludes `excludeBatchId` (used when replacing a specific batch).
     */
    public static RosterOverlapResult detectRosterOverlap(
            Map<String, String> incomingKeyToLabel,
            Map<String, Set<String>> existingKeysByBatchId,
            List<BatchRecord> activeBatches,
            String excludeBatchId) {
        if (incomingKeyToLabel == null || incomingKeyToLabel.isEmpty() || existingKeysByBatchId == null || existingKeysByBatchId.isEmpty()) {
            return new RosterOverlapResult(
                    incomingKeyToLabel != null ? incomingKeyToLabel.size() : 0,
                    0, Collections.emptySet(), Collections.emptyList(), null, null, 0
            );
        }

        Map<String, BatchRecord> byId = new HashMap<>();
        if (activeBatches != null) {
            for (BatchRecord b : activeBatches) byId.put(b.batchId, b);
        }

        Map<String, Integer> overlapCountByBatch = new LinkedHashMap<>();
        Set<String> duplicateKeys = new LinkedHashSet<>();
        List<String> sampleLabels = new ArrayList<>();

        for (Map.Entry<String, String> entry : incomingKeyToLabel.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isEmpty()) continue;
            boolean matchedAny = false;
            for (Map.Entry<String, Set<String>> bEntry : existingKeysByBatchId.entrySet()) {
                String bId = bEntry.getKey();
                if (excludeBatchId != null && excludeBatchId.equals(bId)) continue;
                if (bEntry.getValue() != null && bEntry.getValue().contains(key)) {
                    matchedAny = true;
                    overlapCountByBatch.merge(bId, 1, Integer::sum);
                }
            }
            if (matchedAny) {
                duplicateKeys.add(key);
                if (sampleLabels.size() < 8) {
                    sampleLabels.add(entry.getValue() != null && !entry.getValue().isEmpty() ? entry.getValue() : key);
                }
            }
        }

        String topBatchId = null;
        int topCount = 0;
        for (Map.Entry<String, Integer> e : overlapCountByBatch.entrySet()) {
            if (e.getValue() > topCount) {
                topCount = e.getValue();
                topBatchId = e.getKey();
            }
        }

        String topLabel = null;
        if (topBatchId != null) {
            BatchRecord topBatch = byId.get(topBatchId);
            if (topBatch != null) {
                topLabel = "Đợt #" + topBatch.batchNo
                        + (topBatch.batchLabel != null && !topBatch.batchLabel.isEmpty() ? " (" + topBatch.batchLabel + ")" : "");
            }
        }

        return new RosterOverlapResult(
                incomingKeyToLabel.size(),
                duplicateKeys.size(),
                duplicateKeys,
                sampleLabels,
                topBatchId,
                topLabel,
                topCount
        );
    }

    /**
     * Attach roster overlap warning onto PreviewReport (used by ROSTER_UNION controllers).
     */
    public static void attachRosterOverlapWarning(PreviewReport report, RosterOverlapResult overlap, String itemNoun) {
        if (report == null || overlap == null || overlap.duplicateCount <= 0) return;
        report.rosterOverlap = overlap;
        String noun = itemNoun != null ? itemNoun : "bản ghi";
        String sampleText = overlap.sampleDuplicateLabels.isEmpty()
                ? ""
                : " (VD: " + String.join(", ", overlap.sampleDuplicateLabels.subList(0, Math.min(3, overlap.sampleDuplicateLabels.size()))) + ")";
        report.warnings.add(new GuardrailIssue(
                "DUPLICATE_ROSTER_KEYS",
                "HIGH",
                "Phát hiện " + overlap.duplicateCount + "/" + overlap.totalIncomingRows + " " + noun
                        + " bị trùng mã/tên với "
                        + (overlap.mostOverlappingBatchLabel != null ? overlap.mostOverlappingBatchLabel : "đợt đã tải lên trước đó")
                        + sampleText
                        + ". Khi cộng dồn, hệ thống sẽ tự động bỏ qua dòng trùng — hoặc bạn có thể chuyển sang Thay thế đợt cũ.",
                UploadMode.REPLACE_BATCH.name(),
                overlap.mostOverlappingBatchId,
                overlap.mostOverlappingBatchLabel
        ));
    }

    public static List<String> extractActiveBatchIds(List<BatchRecord> activeBatches) {
        if (activeBatches == null || activeBatches.isEmpty()) return Collections.emptyList();
        List<String> ids = new ArrayList<>(activeBatches.size());
        for (BatchRecord b : activeBatches) {
            if (b.batchId != null && !b.batchId.isEmpty()) ids.add(b.batchId);
        }
        return ids;
    }

    public static String buildInPlaceholders(int count) {
        if (count <= 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(", ");
            sb.append("?");
        }
        return sb.toString();
    }

    /**
     * Appends standard V109 multi-batch fields to any controller's `/data` JSON response.
     */
    public List<BatchRecord> appendBatchFieldsToDataResponse(
            JSONObject out,
            String kpiCode,
            String periodCode,
            String inputProfile) {
        KpiBatchPolicyRegistry.AccumulationPolicy policy =
                KpiBatchPolicyRegistry.getPolicy(kpiCode, inputProfile);
        out.put("accumulation_policy", policy.name());
        out.put("accumulation_policy_label", KpiBatchPolicyRegistry.getPolicyLabelVi(policy));

        List<BatchRecord> all = listBatches(kpiCode, periodCode, inputProfile, true);
        List<BatchRecord> active = new ArrayList<>();
        JSONArray activeArr = new JSONArray();
        JSONArray archivedArr = new JSONArray();
        for (BatchRecord b : all) {
            if (STATUS_ACTIVE.equals(b.status)) {
                active.add(b);
                activeArr.put(batchToJson(b));
            } else {
                archivedArr.put(batchToJson(b));
            }
        }
        boolean appendAllowed = KpiBatchPolicyRegistry.isAppendAllowed(kpiCode, inputProfile, true);
        out.put("append_allowed", appendAllowed);
        out.put("append_disabled_reason", appendAllowed ? JSONObject.NULL : KpiBatchPolicyRegistry.getAppendDisabledReason(policy));
        out.put("is_period_approved", isPeriodApproved(kpiCode, periodCode));
        out.put("active_batch_count", active.size());
        out.put("batches", activeArr);
        out.put("archived_batches", archivedArr);
        return active;
    }

    // Standardized HTTP Response Builders for Multi-Batch Endpoints
    public static ResponseEntity<String> buildPreviewResponse(
            String kpiCode, String periodCode, String periodLabel, String unit, boolean isPeriodApproved, PreviewReport preview) {
        JSONObject out = new JSONObject();
        out.put("status", "PREVIEW");
        out.put("kpi_code", kpiCode);
        out.put("period_code", periodCode);
        out.put("report_period_label", periodLabel);
        out.put("unit", unit != null ? unit : "");
        out.put("is_period_approved", isPeriodApproved);
        out.put("preview", previewToJson(preview));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(out.toString());
    }

    public static ResponseEntity<String> buildModeRequiredResponse(String periodCode, int activeCount, PreviewReport preview) {
        JSONObject body = new JSONObject();
        body.put("status", "CONFLICT");
        body.put("conflict_type", "MODE_REQUIRED");
        body.put("period_code", periodCode);
        body.put("message", "Kỳ này đã có " + activeCount
                + " đợt dữ liệu. Vui lòng chọn rõ chế độ Cộng dồn thêm đợt mới, Thay thế 1 đợt, hoặc Ghi đè toàn bộ kỳ.");
        body.put("preview", previewToJson(preview));
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    public static ResponseEntity<String> buildWarningsConflictResponse(String periodCode, PreviewReport preview) {
        JSONObject body = new JSONObject();
        body.put("status", "CONFLICT");
        body.put("conflict_type", "WARNINGS_REQUIRE_CONFIRMATION");
        body.put("period_code", periodCode);
        body.put("message", preview.warnings.isEmpty() ? "Cần xác nhận cảnh báo an toàn trước khi lưu." : preview.warnings.get(0).message);
        body.put("preview", previewToJson(preview));
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    public static ResponseEntity<String> buildPeriodApprovedResponse(String kpiCode, String periodCode) {
        JSONObject body = new JSONObject();
        body.put("status", "CONFLICT");
        body.put("conflict_type", "PERIOD_APPROVED");
        body.put("period_code", periodCode);
        body.put("message", "Chỉ số " + kpiCode + " (" + periodCode
                + ") đã được phê duyệt/khóa. Vui lòng mở khóa trước khi thêm, thay thế, xóa hoặc khôi phục đợt dữ liệu.");
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    // -------------------------------------------------------------------------
    // Query Batches
    // -------------------------------------------------------------------------
    public List<BatchRecord> listBatches(
            String kpiCode,
            String periodCode,
            String inputProfile,
            boolean includeArchived) {
        if (jdbcTemplate == null) return Collections.emptyList();
        try {
            String sql = "SELECT id, batch_id, kpi_code, period_code, report_period_label, input_profile, "
                    + "batch_no, batch_label, source_org_id, source_org_name, source_mode, upload_mode, status, "
                    + "short_shape, numerator, denominator, score_value, sample_size, shared_denominator, "
                    + "computed_value, row_count, metrics_json, file_name, file_sha256, notes, "
                    + "operation_id, replaces_batch_id, superseded_by_batch_id, superseded_operation_id, "
                    + "uploaded_by, uploaded_by_name, uploaded_at, archived_by, archived_at "
                    + "FROM dbo.kpi_upload_batches "
                    + "WHERE kpi_code = ? AND period_code = ? AND input_profile = ? "
                    + (includeArchived ? "" : "AND status = N'ACTIVE' ")
                    + "ORDER BY CASE WHEN status = N'ACTIVE' THEN 0 ELSE 1 END, batch_no ASC, id ASC";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, kpiCode, periodCode, inputProfile);
            List<BatchRecord> out = new ArrayList<>(rows.size());
            for (Map<String, Object> r : rows) {
                out.add(mapRow(r));
            }
            return out;
        } catch (Exception e) {
            log.debug("listBatches notice for {} ({}): {}", kpiCode, periodCode, e.getMessage());
            return Collections.emptyList();
        }
    }

    // -------------------------------------------------------------------------
    // Pure Deterministic Aggregation Math
    // -------------------------------------------------------------------------
    public static AggregateSnapshot computeAggregate(
            KpiShortFormController.ShortShape shape,
            List<BatchRecord> activeBatches) {
        String shapeName = shape != null ? shape.name() : "RATIO";
        if (activeBatches == null || activeBatches.isEmpty()) {
            return AggregateSnapshot.empty(shapeName);
        }

        int count = activeBatches.size();

        if (shape == KpiShortFormController.ShortShape.COUNT) {
            double sum = 0.0;
            for (BatchRecord b : activeBatches) {
                if (b.numerator != null) sum += b.numerator;
            }
            double rounded = round2(sum);
            return new AggregateSnapshot(count, shapeName, rounded, null, null, null, false, rounded, null);
        }

        if (shape == KpiShortFormController.ShortShape.SCORE) {
            if (count == 1) {
                BatchRecord only = activeBatches.get(0);
                if (only.scoreValue == null) {
                    return AggregateSnapshot.error(count, shapeName, "Thiếu điểm trung bình hợp lệ.");
                }
                double s = round2(only.scoreValue);
                return new AggregateSnapshot(1, shapeName, null, null, s, only.sampleSize, false, s, null);
            }
            double weightedSum = 0.0;
            int totalSamples = 0;
            for (BatchRecord b : activeBatches) {
                if (b.scoreValue == null) {
                    return AggregateSnapshot.error(count, shapeName, "Đợt #" + b.batchNo + " thiếu điểm trung bình hợp lệ.");
                }
                if (b.sampleSize == null || b.sampleSize <= 0) {
                    return AggregateSnapshot.error(
                            count,
                            shapeName,
                            "Không thể cộng dồn điểm trung bình (1–5) vì Đợt #" + b.batchNo
                                    + " không có số phiếu khảo sát (cỡ mẫu). Vui lòng nhập cỡ mẫu cho từng đợt hoặc chọn chế độ Thay thế."
                    );
                }
                weightedSum += b.scoreValue * b.sampleSize;
                totalSamples += b.sampleSize;
            }
            if (totalSamples <= 0) {
                return AggregateSnapshot.error(count, shapeName, "Tổng số phiếu khảo sát phải lớn hơn 0.");
            }
            double avg = round2(weightedSum / totalSamples);
            return new AggregateSnapshot(count, shapeName, null, null, avg, totalSamples, false, avg, null);
        }

        // RATIO or AVG_RATIO
        double sumNum = 0.0;
        double sumDen = 0.0;
        boolean usesSharedDen = false;
        Double latestSharedDen = null;

        for (BatchRecord b : activeBatches) {
            if (b.numerator != null) sumNum += b.numerator;
            if (b.sharedDenominator) {
                usesSharedDen = true;
            }
            if (b.denominator != null) {
                sumDen += b.denominator;
                latestSharedDen = b.denominator;
            }
        }

        double effectiveDen = usesSharedDen && latestSharedDen != null ? latestSharedDen : sumDen;
        if (effectiveDen <= 0.0) {
            return AggregateSnapshot.error(count, shapeName, "Tổng mẫu số sau khi tổng hợp phải lớn hơn 0.");
        }
        if (shape == KpiShortFormController.ShortShape.RATIO && sumNum > effectiveDen) {
            return AggregateSnapshot.error(
                    count,
                    shapeName,
                    "Tổng tử số sau cộng dồn (" + formatNum(sumNum) + ") lớn hơn "
                            + (usesSharedDen ? "mẫu số dùng chung" : "tổng mẫu số")
                            + " (" + formatNum(effectiveDen) + "). Vui lòng kiểm tra lại dữ liệu hoặc chọn chế độ Thay thế."
            );
        }

        double computed = shape == KpiShortFormController.ShortShape.RATIO
                ? round2((sumNum * 100.0) / effectiveDen)
                : round2(sumNum / effectiveDen);

        return new AggregateSnapshot(
                count,
                shapeName,
                round2(sumNum),
                round2(effectiveDen),
                null,
                null,
                usesSharedDen,
                computed,
                null
        );
    }

    // -------------------------------------------------------------------------
    // Dry-Run Preview & 6-Layer Guardrail Evaluation
    // -------------------------------------------------------------------------
    public PreviewReport evaluatePreview(
            IncomingBatch incoming,
            UploadMode requestedMode,
            String targetBatchId,
            List<BatchRecord> existingActiveBatches) {

        PreviewReport report = new PreviewReport();
        List<BatchRecord> active = existingActiveBatches != null
                ? new ArrayList<>(existingActiveBatches)
                : Collections.emptyList();
        report.activeBatches.addAll(active);

        KpiBatchPolicyRegistry.AccumulationPolicy policy =
                KpiBatchPolicyRegistry.getPolicy(incoming.kpiCode, incoming.inputProfile);
        report.policy = policy;

        boolean allExistingHaveSample = active.stream().allMatch(b -> b.sampleSize != null && b.sampleSize > 0);
        boolean incomingHasSample = incoming.sampleSize != null && incoming.sampleSize > 0;
        boolean hasSampleForWeighted = active.isEmpty() ? incomingHasSample : (allExistingHaveSample && incomingHasSample);

        report.appendAllowed = KpiBatchPolicyRegistry.isAppendAllowed(
                incoming.kpiCode, incoming.inputProfile, hasSampleForWeighted
        );
        if (!report.appendAllowed) {
            report.appendDisabledReason = KpiBatchPolicyRegistry.getAppendDisabledReason(policy);
        }

        report.before = computeAggregate(incoming.shortShape, active);
        BatchRecord syntheticIncoming = toSyntheticRecord(incoming, nextBatchNo(active));
        report.incoming = computeAggregate(incoming.shortShape, Collections.singletonList(syntheticIncoming));

        // Precompute alternative projections for live UI mode switching
        List<BatchRecord> appendedList = new ArrayList<>(active);
        appendedList.add(syntheticIncoming);
        report.appendProjection = computeAggregate(incoming.shortShape, appendedList);
        report.replaceAllProjection = report.incoming;

        // First upload (0 active batches): auto-resolve to APPEND with zero friction
        if (active.isEmpty()) {
            report.requiresModeSelection = false;
            report.effectiveMode = UploadMode.APPEND;
            report.after = report.incoming;
            if (report.after.error != null) {
                report.hardErrors.add(new GuardrailIssue("AGGREGATE_INVALID", "BLOCK", report.after.error, null, null, null));
            }
            return report;
        }

        // >= 1 active batch exists: explicit mode is required!
        if (requestedMode == null) {
            report.requiresModeSelection = true;
            // Suggest safest default mode for preview display only (never auto-committed without explicit mode)
            report.effectiveMode = report.appendAllowed ? UploadMode.APPEND : UploadMode.REPLACE_ALL;
            report.after = report.effectiveMode == UploadMode.APPEND ? report.appendProjection : report.replaceAllProjection;
            return report;
        }

        report.requiresModeSelection = false;
        report.effectiveMode = requestedMode;
        report.targetBatchId = targetBatchId;

        // Validate mode & compute projected after-state
        if (requestedMode == UploadMode.APPEND) {
            if (!report.appendAllowed) {
                report.hardErrors.add(new GuardrailIssue(
                        "APPEND_NOT_ALLOWED",
                        "BLOCK",
                        report.appendDisabledReason != null
                                ? report.appendDisabledReason
                                : "Chỉ số này không hỗ trợ chế độ Cộng dồn. Vui lòng chọn Thay thế.",
                        UploadMode.REPLACE_ALL.name(),
                        null,
                        null
                ));
            }
            report.after = report.appendProjection;
            evaluateAppendGuardrails(incoming, active, report);
        } else if (requestedMode == UploadMode.REPLACE_BATCH) {
            BatchRecord target = findBatchById(active, targetBatchId);
            if (target == null) {
                report.hardErrors.add(new GuardrailIssue(
                        "TARGET_BATCH_NOT_FOUND",
                        "BLOCK",
                        "Không tìm thấy đợt dữ liệu cần thay thế (batch_id không tồn tại hoặc đã bị lưu trữ).",
                        null,
                        null,
                        null
                ));
                report.after = report.before;
            } else {
                List<BatchRecord> replacedList = new ArrayList<>(active.size());
                for (BatchRecord b : active) {
                    if (b.batchId.equals(target.batchId)) {
                        BatchRecord replacement = toSyntheticRecord(incoming, target.batchNo);
                        replacedList.add(replacement);
                    } else {
                        replacedList.add(b);
                    }
                }
                report.after = computeAggregate(incoming.shortShape, replacedList);
            }
        } else {
            // REPLACE_ALL
            report.after = report.replaceAllProjection;
            if (active.size() >= 2) {
                report.warnings.add(new GuardrailIssue(
                        "REPLACE_ALL_MULTI_BATCH",
                        "HIGH",
                        "Thao tác này sẽ thay thế toàn bộ " + active.size()
                                + " đợt dữ liệu đang có trong kỳ (các đợt cũ sẽ được chuyển vào Lịch sử và có thể khôi phục).",
                        null,
                        null,
                        null
                ));
            }
        }

        if (report.after != null && report.after.error != null) {
            report.hardErrors.add(new GuardrailIssue(
                    "AGGREGATE_INVALID",
                    "BLOCK",
                    report.after.error,
                    UploadMode.REPLACE_ALL.name(),
                    null,
                    null
            ));
        }

        return report;
    }

    private void evaluateAppendGuardrails(
            IncomingBatch incoming,
            List<BatchRecord> active,
            PreviewReport report) {

        boolean matchedHash = false;
        boolean matchedFileName = false;
        boolean matchedOrgOrLabel = false;
        boolean matchedValues = false;
        boolean matchedDenominatorTrap = false;

        String normIncomingLabel = normalizeText(incoming.batchLabel);
        String normIncomingFile = incoming.fileName != null ? incoming.fileName.trim().toLowerCase(Locale.ROOT) : "";

        for (BatchRecord b : active) {
            String targetDisplay = "Đợt #" + b.batchNo + (b.batchLabel != null && !b.batchLabel.isEmpty() ? " (" + b.batchLabel + ")" : "");

            // 1. Exact SHA-256 byte-for-byte duplicate file
            if (!matchedHash && incoming.fileSha256 != null && !incoming.fileSha256.isEmpty()
                    && incoming.fileSha256.equalsIgnoreCase(b.fileSha256)) {
                matchedHash = true;
                report.warnings.add(new GuardrailIssue(
                        "DUPLICATE_FILE_HASH",
                        "HIGH",
                        "Tệp Excel này giống hệt 100% nội dung với " + targetDisplay
                                + (b.fileName != null ? " [" + b.fileName + "]" : "")
                                + " đã tải lên trước đó. Cộng dồn sẽ làm nhân đôi số liệu — có phải bạn muốn Thay thế đợt này không?",
                        UploadMode.REPLACE_BATCH.name(),
                        b.batchId,
                        targetDisplay
                ));
                continue;
            }

            // 2. Same filename collision
            if (!matchedFileName && !normIncomingFile.isEmpty() && b.fileName != null
                    && normIncomingFile.equals(b.fileName.trim().toLowerCase(Locale.ROOT))) {
                matchedFileName = true;
                report.warnings.add(new GuardrailIssue(
                        "DUPLICATE_FILENAME",
                        "WARN",
                        "Tên tệp \"" + incoming.fileName + "\" trùng với " + targetDisplay
                                + ". Nếu đây là bản chỉnh sửa của tệp cũ, hãy chuyển sang Thay thế đợt này để tránh cộng trùng.",
                        UploadMode.REPLACE_BATCH.name(),
                        b.batchId,
                        targetDisplay
                ));
            }

            // 3. Same source_org_id or normalized batch_label
            boolean sameOrg = incoming.sourceOrgId != null && !incoming.sourceOrgId.trim().isEmpty()
                    && incoming.sourceOrgId.trim().equalsIgnoreCase(b.sourceOrgId != null ? b.sourceOrgId.trim() : "");
            boolean sameLabel = !normIncomingLabel.isEmpty() && normIncomingLabel.equals(normalizeText(b.batchLabel));
            if (!matchedOrgOrLabel && (sameOrg || sameLabel)) {
                matchedOrgOrLabel = true;
                report.warnings.add(new GuardrailIssue(
                        sameOrg ? "DUPLICATE_SOURCE_ORG" : "DUPLICATE_BATCH_LABEL",
                        "WARN",
                        "Đơn vị / nhãn đợt \"" + (incoming.batchLabel != null ? incoming.batchLabel : incoming.sourceOrgName)
                                + "\" đã có trong " + targetDisplay
                                + ". Kiểm tra xem bạn muốn cập nhật (Thay thế) thay vì Cộng dồn không.",
                        UploadMode.REPLACE_BATCH.name(),
                        b.batchId,
                        targetDisplay
                ));
            }

            // 4. Identical numeric values
            if (!matchedValues && hasIdenticalNumbers(incoming, b)) {
                matchedValues = true;
                report.warnings.add(new GuardrailIssue(
                        "IDENTICAL_VALUES",
                        "WARN",
                        "Số liệu vừa nhập giống hệt với " + targetDisplay
                                + ". Hãy xác nhận đây là hai đợt độc lập có số liệu trùng nhau, không phải tải lại nhầm.",
                        UploadMode.REPLACE_BATCH.name(),
                        b.batchId,
                        targetDisplay
                ));
            }

            // 5. Shared-denominator trap for RATIO / AVG_RATIO
            if (!matchedDenominatorTrap
                    && !incoming.sharedDenominator
                    && !b.sharedDenominator
                    && (incoming.shortShape == KpiShortFormController.ShortShape.RATIO
                        || incoming.shortShape == KpiShortFormController.ShortShape.AVG_RATIO)
                    && incoming.denominator != null && incoming.denominator > 0
                    && b.denominator != null && b.denominator > 0) {
                double diffRatio = Math.abs(incoming.denominator - b.denominator) / Math.max(incoming.denominator, b.denominator);
                if (diffRatio <= 0.02) {
                    matchedDenominatorTrap = true;
                    report.warnings.add(new GuardrailIssue(
                            "REPEATED_DENOMINATOR_WARNING",
                            "HIGH",
                            "Mẫu số của đợt mới (" + formatNum(incoming.denominator) + ") bằng hoặc rất sát mẫu số của "
                                    + targetDisplay + " (" + formatNum(b.denominator)
                                    + "). Nếu đây là mẫu số chung toàn Học viện (không phải 2 nhóm tách biệt), hãy bật tùy chọn \"Mẫu số dùng chung\" để tránh nhân đôi mẫu số.",
                            null,
                            b.batchId,
                            targetDisplay
                    ));
                }
            }
        }
    }

    private boolean hasIdenticalNumbers(IncomingBatch in, BatchRecord b) {
        if (in.shortShape == KpiShortFormController.ShortShape.COUNT) {
            return eqDouble(in.numerator, b.numerator);
        }
        if (in.shortShape == KpiShortFormController.ShortShape.SCORE) {
            return eqDouble(in.scoreValue, b.scoreValue);
        }
        return eqDouble(in.numerator, b.numerator) && eqDouble(in.denominator, b.denominator);
    }

    // -------------------------------------------------------------------------
    // Commit Batch Transactionally
    // -------------------------------------------------------------------------
    @Transactional
    public CommitOutcome commitBatch(
            IncomingBatch incoming,
            UploadMode mode,
            String targetBatchId,
            List<String> acknowledgedWarnings) {

        List<BatchRecord> activeBefore = listBatches(incoming.kpiCode, incoming.periodCode, incoming.inputProfile, false);
        AggregateSnapshot beforeAgg = computeAggregate(incoming.shortShape, activeBefore);

        String operationId = UUID.randomUUID().toString();
        String newBatchId = UUID.randomUUID().toString();
        List<String> archivedIds = new ArrayList<>();
        int assignedBatchNo;
        String effectiveLabel;
        String replacesBatchId = null;

        if (mode == UploadMode.REPLACE_BATCH) {
            BatchRecord target = findBatchById(activeBefore, targetBatchId);
            if (target == null) {
                throw new IllegalArgumentException("Không tìm thấy đợt dữ liệu cần thay thế.");
            }
            assignedBatchNo = target.batchNo;
            replacesBatchId = target.batchId;
            effectiveLabel = (incoming.batchLabel != null && !incoming.batchLabel.trim().isEmpty())
                    ? incoming.batchLabel.trim()
                    : target.batchLabel;

            if (jdbcTemplate != null) {
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_upload_batches "
                                + "SET status = N'SUPERSEDED', superseded_by_batch_id = ?, superseded_operation_id = ?, "
                                + "    archived_by = ?, archived_at = SYSDATETIME() "
                                + "WHERE batch_id = ? AND status = N'ACTIVE'",
                        newBatchId, operationId, incoming.uploadedBy, target.batchId
                );
            }
            archivedIds.add(target.batchId);
        } else if (mode == UploadMode.REPLACE_ALL) {
            assignedBatchNo = nextBatchNo(listBatches(incoming.kpiCode, incoming.periodCode, incoming.inputProfile, true));
            effectiveLabel = defaultBatchLabel(incoming.batchLabel, incoming.sourceOrgName, incoming.fileName, 1);
            for (BatchRecord b : activeBefore) {
                archivedIds.add(b.batchId);
            }
            if (jdbcTemplate != null && !activeBefore.isEmpty()) {
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_upload_batches "
                                + "SET status = N'SUPERSEDED', superseded_by_batch_id = ?, superseded_operation_id = ?, "
                                + "    archived_by = ?, archived_at = SYSDATETIME() "
                                + "WHERE kpi_code = ? AND period_code = ? AND input_profile = ? AND status = N'ACTIVE'",
                        newBatchId, operationId, incoming.uploadedBy,
                        incoming.kpiCode, incoming.periodCode, incoming.inputProfile
                );
            }
        } else {
            // APPEND
            assignedBatchNo = nextBatchNo(listBatches(incoming.kpiCode, incoming.periodCode, incoming.inputProfile, true));
            effectiveLabel = defaultBatchLabel(incoming.batchLabel, incoming.sourceOrgName, incoming.fileName, assignedBatchNo);
        }

        // Insert new ACTIVE batch
        if (jdbcTemplate != null) {
            jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_upload_batches "
                            + "(batch_id, kpi_code, period_code, report_period_label, input_profile, batch_no, batch_label, "
                            + " source_org_id, source_org_name, source_mode, upload_mode, status, short_shape, "
                            + " numerator, denominator, score_value, sample_size, shared_denominator, computed_value, "
                            + " row_count, metrics_json, file_name, file_sha256, notes, operation_id, replaces_batch_id, "
                            + " uploaded_by, uploaded_by_name) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'ACTIVE', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    newBatchId,
                    incoming.kpiCode,
                    incoming.periodCode,
                    incoming.reportPeriodLabel,
                    incoming.inputProfile,
                    assignedBatchNo,
                    effectiveLabel,
                    incoming.sourceOrgId,
                    incoming.sourceOrgName,
                    incoming.sourceMode != null ? incoming.sourceMode : "EXCEL_UPLOAD",
                    mode.name(),
                    incoming.shortShape.name(),
                    incoming.numerator,
                    incoming.denominator,
                    incoming.scoreValue,
                    incoming.sampleSize,
                    incoming.sharedDenominator ? 1 : 0,
                    incoming.computedValue,
                    incoming.rowCount > 0 ? incoming.rowCount : 1,
                    incoming.metricsJson,
                    incoming.fileName,
                    incoming.fileSha256,
                    incoming.notes,
                    operationId,
                    replacesBatchId,
                    incoming.uploadedBy,
                    incoming.uploadedByName
            );
        }

        List<BatchRecord> activeAfter = listBatches(incoming.kpiCode, incoming.periodCode, incoming.inputProfile, false);
        BatchRecord created = findBatchById(activeAfter, newBatchId);
        if (created == null) {
            created = toSyntheticRecord(incoming, assignedBatchNo);
            created.batchId = newBatchId;
            created.batchLabel = effectiveLabel;
            created.operationId = operationId;
            created.replacesBatchId = replacesBatchId;
            if (activeAfter.isEmpty()) {
                activeAfter = Collections.singletonList(created);
            }
        }

        AggregateSnapshot afterAgg = computeAggregate(incoming.shortShape, activeAfter);

        List<String> affected = new ArrayList<>();
        affected.add(newBatchId);
        affected.addAll(archivedIds);
        recordAudit(
                operationId,
                incoming.kpiCode,
                incoming.periodCode,
                incoming.inputProfile,
                mode.name(),
                affected,
                beforeAgg.computedValue,
                afterAgg.computedValue,
                acknowledgedWarnings,
                incoming.uploadedBy,
                incoming.uploadedByName,
                incoming.notes
        );

        return new CommitOutcome(operationId, mode, created, activeAfter, afterAgg, archivedIds);
    }

    // -------------------------------------------------------------------------
    // Delete Single Batch / Delete All / Rename / Restore
    // -------------------------------------------------------------------------
    @Transactional
    public MutationOutcome deleteBatch(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            String batchId,
            Integer actorId,
            String actorName,
            String reason) {

        List<BatchRecord> activeBefore = listBatches(kpiCode, periodCode, inputProfile, false);
        BatchRecord target = findBatchById(activeBefore, batchId);
        if (target == null) {
            return new MutationOutcome(null, "DELETE_BATCH", activeBefore, computeAggregate(shape, activeBefore),
                    Collections.emptyList(), "Không tìm thấy đợt dữ liệu cần xóa.");
        }

        AggregateSnapshot beforeAgg = computeAggregate(shape, activeBefore);
        String opId = UUID.randomUUID().toString();

        if (jdbcTemplate != null) {
            jdbcTemplate.update(
                    "UPDATE dbo.kpi_upload_batches "
                            + "SET status = N'DELETED', superseded_operation_id = ?, archived_by = ?, archived_at = SYSDATETIME() "
                            + "WHERE batch_id = ? AND kpi_code = ? AND period_code = ? AND input_profile = ? AND status = N'ACTIVE'",
                    opId, actorId, batchId, kpiCode, periodCode, inputProfile
            );
        }

        List<BatchRecord> activeAfter = listBatches(kpiCode, periodCode, inputProfile, false);
        AggregateSnapshot afterAgg = computeAggregate(shape, activeAfter);

        recordAudit(
                opId, kpiCode, periodCode, inputProfile, "DELETE_BATCH",
                Collections.singletonList(batchId),
                beforeAgg.computedValue, afterAgg.computedValue,
                null, actorId, actorName,
                reason != null ? reason : ("Xóa Đợt #" + target.batchNo + " (" + target.batchLabel + ")")
        );

        return new MutationOutcome(opId, "DELETE_BATCH", activeAfter, afterAgg, Collections.singletonList(batchId), null);
    }

    @Transactional
    public MutationOutcome deleteAllBatches(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            Integer actorId,
            String actorName,
            String reason) {

        List<BatchRecord> activeBefore = listBatches(kpiCode, periodCode, inputProfile, false);
        AggregateSnapshot beforeAgg = computeAggregate(shape, activeBefore);
        String opId = UUID.randomUUID().toString();
        List<String> affected = new ArrayList<>();
        for (BatchRecord b : activeBefore) {
            affected.add(b.batchId);
        }

        if (jdbcTemplate != null && !activeBefore.isEmpty()) {
            jdbcTemplate.update(
                    "UPDATE dbo.kpi_upload_batches "
                            + "SET status = N'DELETED', superseded_operation_id = ?, archived_by = ?, archived_at = SYSDATETIME() "
                            + "WHERE kpi_code = ? AND period_code = ? AND input_profile = ? AND status = N'ACTIVE'",
                    opId, actorId, kpiCode, periodCode, inputProfile
            );
        }

        AggregateSnapshot afterAgg = AggregateSnapshot.empty(shape.name());
        if (!affected.isEmpty()) {
            recordAudit(
                    opId, kpiCode, periodCode, inputProfile, "DELETE_ALL",
                    affected, beforeAgg.computedValue, null,
                    null, actorId, actorName,
                    reason != null ? reason : "Xóa toàn bộ các đợt dữ liệu trong kỳ"
            );
        }

        return new MutationOutcome(opId, "DELETE_ALL", Collections.emptyList(), afterAgg, affected, null);
    }

    public boolean updateBatchMetadata(
            String kpiCode,
            String periodCode,
            String inputProfile,
            String batchId,
            String batchLabel,
            String notes) {
        if (jdbcTemplate == null || batchId == null || batchId.trim().isEmpty()) return false;
        int updated = jdbcTemplate.update(
                "UPDATE dbo.kpi_upload_batches "
                        + "SET batch_label = COALESCE(?, batch_label), notes = COALESCE(?, notes) "
                        + "WHERE batch_id = ? AND kpi_code = ? AND period_code = ? AND input_profile = ?",
                batchLabel != null && !batchLabel.trim().isEmpty() ? batchLabel.trim() : null,
                notes,
                batchId.trim(),
                kpiCode,
                periodCode,
                inputProfile
        );
        return updated > 0;
    }

    @Transactional
    public MutationOutcome restoreBatchOrOperation(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            String targetOperationId,
            String targetBatchId,
            Integer actorId,
            String actorName) {

        List<BatchRecord> all = listBatches(kpiCode, periodCode, inputProfile, true);
        List<BatchRecord> activeBefore = new ArrayList<>();
        for (BatchRecord b : all) {
            if (STATUS_ACTIVE.equals(b.status)) activeBefore.add(b);
        }
        AggregateSnapshot beforeAgg = computeAggregate(shape, activeBefore);

        List<BatchRecord> toReactivate = new ArrayList<>();
        List<BatchRecord> toArchiveCreatedByOp = new ArrayList<>();

        if (targetOperationId != null && !targetOperationId.trim().isEmpty()) {
            String opKey = targetOperationId.trim();
            for (BatchRecord b : all) {
                if (!STATUS_ACTIVE.equals(b.status) && opKey.equals(b.supersededOperationId)) {
                    toReactivate.add(b);
                } else if (STATUS_ACTIVE.equals(b.status) && opKey.equals(b.operationId)) {
                    toArchiveCreatedByOp.add(b);
                }
            }
        } else if (targetBatchId != null && !targetBatchId.trim().isEmpty()) {
            for (BatchRecord b : all) {
                if (targetBatchId.trim().equals(b.batchId) && !STATUS_ACTIVE.equals(b.status)) {
                    toReactivate.add(b);
                    // If this batch was superseded by another currently active replacement, archive that replacement
                    if (b.supersededByBatchId != null) {
                        for (BatchRecord act : activeBefore) {
                            if (b.supersededByBatchId.equals(act.batchId)) {
                                toArchiveCreatedByOp.add(act);
                            }
                        }
                    }
                }
            }
        }

        if (toReactivate.isEmpty()) {
            return new MutationOutcome(null, "RESTORE", activeBefore, beforeAgg, Collections.emptyList(),
                    "Không tìm thấy đợt dữ liệu lưu trữ phù hợp để khôi phục.");
        }

        // Validate the resulting aggregate BEFORE mutating DB
        Set<String> archiveIds = new HashSet<>();
        for (BatchRecord a : toArchiveCreatedByOp) archiveIds.add(a.batchId);
        List<BatchRecord> projectedActive = new ArrayList<>();
        for (BatchRecord act : activeBefore) {
            if (!archiveIds.contains(act.batchId)) projectedActive.add(act);
        }
        projectedActive.addAll(toReactivate);
        AggregateSnapshot projectedAgg = computeAggregate(shape, projectedActive);
        if (projectedAgg.error != null) {
            return new MutationOutcome(null, "RESTORE", activeBefore, beforeAgg, Collections.emptyList(),
                    "Không thể khôi phục vì dữ liệu sau khôi phục không hợp lệ: " + projectedAgg.error);
        }

        String restoreOpId = UUID.randomUUID().toString();
        List<String> affected = new ArrayList<>();

        if (jdbcTemplate != null) {
            for (BatchRecord a : toArchiveCreatedByOp) {
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_upload_batches "
                                + "SET status = N'SUPERSEDED', superseded_operation_id = ?, archived_by = ?, archived_at = SYSDATETIME() "
                                + "WHERE batch_id = ?",
                        restoreOpId, actorId, a.batchId
                );
                affected.add(a.batchId);
            }
            for (BatchRecord r : toReactivate) {
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_upload_batches "
                                + "SET status = N'ACTIVE', superseded_by_batch_id = NULL, superseded_operation_id = NULL, "
                                + "    archived_by = NULL, archived_at = NULL "
                                + "WHERE batch_id = ?",
                        r.batchId
                );
                affected.add(r.batchId);
            }
        }

        List<BatchRecord> activeAfter = listBatches(kpiCode, periodCode, inputProfile, false);
        AggregateSnapshot afterAgg = computeAggregate(shape, activeAfter);

        recordAudit(
                restoreOpId, kpiCode, periodCode, inputProfile, "RESTORE",
                affected, beforeAgg.computedValue, afterAgg.computedValue,
                null, actorId, actorName,
                "Khôi phục " + toReactivate.size() + " đợt dữ liệu từ lịch sử"
        );

        return new MutationOutcome(restoreOpId, "RESTORE", activeAfter, afterAgg, affected, null);
    }

    // -------------------------------------------------------------------------
    // Audit Trail
    // -------------------------------------------------------------------------
    private void recordAudit(
            String operationId,
            String kpiCode,
            String periodCode,
            String inputProfile,
            String actionType,
            List<String> affectedBatchIds,
            Double beforeValue,
            Double afterValue,
            List<String> warningsAck,
            Integer actorId,
            String actorName,
            String reason) {
        if (jdbcTemplate == null) return;
        try {
            String affectedJson = affectedBatchIds != null ? new JSONArray(affectedBatchIds).toString() : null;
            String warnJson = warningsAck != null && !warningsAck.isEmpty() ? new JSONArray(warningsAck).toString() : null;
            String clippedReason = reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason;
            jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_batch_audit_log "
                            + "(operation_id, kpi_code, period_code, input_profile, action_type, affected_batch_ids, "
                            + " before_value, after_value, warnings_acknowledged, actor_id, actor_name, reason) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new Object[]{
                            operationId, kpiCode, periodCode, inputProfile, actionType,
                            affectedJson, beforeValue, afterValue, warnJson,
                            actorId, actorName, clippedReason
                    },
                    new int[]{
                            Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR,
                            Types.NVARCHAR, Types.DECIMAL, Types.DECIMAL, Types.NVARCHAR,
                            Types.INTEGER, Types.NVARCHAR, Types.NVARCHAR
                    }
            );
        } catch (Exception e) {
            log.debug("recordAudit skipped for {} ({}): {}", kpiCode, periodCode, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // JSON Serializers
    // -------------------------------------------------------------------------
    public static JSONObject batchToJson(BatchRecord b) {
        JSONObject jo = new JSONObject();
        jo.put("id", b.id != null ? b.id : JSONObject.NULL);
        jo.put("batch_id", b.batchId);
        jo.put("kpi_code", b.kpiCode);
        jo.put("period_code", b.periodCode);
        jo.put("report_period_label", b.reportPeriodLabel != null ? b.reportPeriodLabel : b.periodCode);
        jo.put("input_profile", b.inputProfile);
        jo.put("batch_no", b.batchNo);
        jo.put("batch_label", b.batchLabel != null ? b.batchLabel : ("Đợt " + b.batchNo));
        jo.put("source_org_id", b.sourceOrgId != null ? b.sourceOrgId : JSONObject.NULL);
        jo.put("source_org_name", b.sourceOrgName != null ? b.sourceOrgName : JSONObject.NULL);
        jo.put("source_mode", b.sourceMode);
        jo.put("upload_mode", b.uploadMode);
        jo.put("status", b.status);
        jo.put("short_shape", b.shortShape != null ? b.shortShape : JSONObject.NULL);
        jo.put("numerator", b.numerator != null ? b.numerator : JSONObject.NULL);
        jo.put("denominator", b.denominator != null ? b.denominator : JSONObject.NULL);
        jo.put("score_value", b.scoreValue != null ? b.scoreValue : JSONObject.NULL);
        jo.put("sample_size", b.sampleSize != null ? b.sampleSize : JSONObject.NULL);
        jo.put("shared_denominator", b.sharedDenominator);
        jo.put("computed_value", b.computedValue != null ? b.computedValue : JSONObject.NULL);
        jo.put("row_count", b.rowCount);
        jo.put("file_name", b.fileName != null ? b.fileName : JSONObject.NULL);
        jo.put("file_sha256", b.fileSha256 != null ? b.fileSha256 : JSONObject.NULL);
        jo.put("notes", b.notes != null ? b.notes : "");
        jo.put("operation_id", b.operationId != null ? b.operationId : JSONObject.NULL);
        jo.put("replaces_batch_id", b.replacesBatchId != null ? b.replacesBatchId : JSONObject.NULL);
        jo.put("superseded_by_batch_id", b.supersededByBatchId != null ? b.supersededByBatchId : JSONObject.NULL);
        jo.put("superseded_operation_id", b.supersededOperationId != null ? b.supersededOperationId : JSONObject.NULL);
        jo.put("uploaded_by", b.uploadedBy != null ? b.uploadedBy : JSONObject.NULL);
        jo.put("uploaded_by_name", b.uploadedByName != null ? b.uploadedByName : JSONObject.NULL);
        jo.put("uploaded_at", b.uploadedAt != null ? b.uploadedAt : "");
        jo.put("archived_at", b.archivedAt != null ? b.archivedAt : JSONObject.NULL);
        return jo;
    }

    public static JSONObject snapshotToJson(AggregateSnapshot s) {
        if (s == null) return null;
        JSONObject jo = new JSONObject();
        jo.put("active_batch_count", s.activeBatchCount);
        jo.put("short_shape", s.shortShape);
        jo.put("numerator", s.numerator != null ? s.numerator : JSONObject.NULL);
        jo.put("denominator", s.denominator != null ? s.denominator : JSONObject.NULL);
        jo.put("score_value", s.scoreValue != null ? s.scoreValue : JSONObject.NULL);
        jo.put("sample_size", s.sampleSize != null ? s.sampleSize : JSONObject.NULL);
        jo.put("shared_denominator", s.sharedDenominator);
        jo.put("computed_value", s.computedValue != null ? s.computedValue : JSONObject.NULL);
        jo.put("error", s.error != null ? s.error : JSONObject.NULL);
        return jo;
    }

    public static JSONObject issueToJson(GuardrailIssue g) {
        JSONObject jo = new JSONObject();
        jo.put("code", g.code);
        jo.put("severity", g.severity);
        jo.put("message", g.message);
        jo.put("suggested_mode", g.suggestedMode != null ? g.suggestedMode : JSONObject.NULL);
        jo.put("suggested_target_batch_id", g.suggestedTargetBatchId != null ? g.suggestedTargetBatchId : JSONObject.NULL);
        jo.put("suggested_target_label", g.suggestedTargetLabel != null ? g.suggestedTargetLabel : JSONObject.NULL);
        return jo;
    }

    public static JSONObject previewToJson(PreviewReport p) {
        JSONObject jo = new JSONObject();
        jo.put("requires_mode_selection", p.requiresModeSelection);
        jo.put("effective_mode", p.effectiveMode != null ? p.effectiveMode.name() : JSONObject.NULL);
        jo.put("target_batch_id", p.targetBatchId != null ? p.targetBatchId : JSONObject.NULL);
        jo.put("accumulation_policy", p.policy != null ? p.policy.name() : JSONObject.NULL);
        jo.put("accumulation_policy_label", KpiBatchPolicyRegistry.getPolicyLabelVi(p.policy));
        jo.put("append_allowed", p.appendAllowed);
        jo.put("append_disabled_reason", p.appendDisabledReason != null ? p.appendDisabledReason : JSONObject.NULL);
        jo.put("before", p.before != null ? snapshotToJson(p.before) : JSONObject.NULL);
        jo.put("incoming", p.incoming != null ? snapshotToJson(p.incoming) : JSONObject.NULL);
        jo.put("after", p.after != null ? snapshotToJson(p.after) : JSONObject.NULL);
        jo.put("append_projection", p.appendProjection != null ? snapshotToJson(p.appendProjection) : JSONObject.NULL);
        jo.put("replace_all_projection", p.replaceAllProjection != null ? snapshotToJson(p.replaceAllProjection) : JSONObject.NULL);

        JSONArray errs = new JSONArray();
        for (GuardrailIssue g : p.hardErrors) errs.put(issueToJson(g));
        jo.put("hard_errors", errs);

        JSONArray warns = new JSONArray();
        for (GuardrailIssue g : p.warnings) warns.put(issueToJson(g));
        jo.put("warnings", warns);

        JSONArray activeArr = new JSONArray();
        for (BatchRecord b : p.activeBatches) activeArr.put(batchToJson(b));
        jo.put("active_batches", activeArr);

        if (p.rosterOverlap != null) {
            JSONObject ro = new JSONObject();
            ro.put("total_incoming_rows", p.rosterOverlap.totalIncomingRows);
            ro.put("duplicate_count", p.rosterOverlap.duplicateCount);
            ro.put("unique_new_count", p.rosterOverlap.uniqueNewCount);
            ro.put("sample_duplicate_labels", new JSONArray(p.rosterOverlap.sampleDuplicateLabels));
            ro.put("most_overlapping_batch_id", p.rosterOverlap.mostOverlappingBatchId != null ? p.rosterOverlap.mostOverlappingBatchId : JSONObject.NULL);
            ro.put("most_overlapping_batch_label", p.rosterOverlap.mostOverlappingBatchLabel != null ? p.rosterOverlap.mostOverlappingBatchLabel : JSONObject.NULL);
            ro.put("most_overlapping_count", p.rosterOverlap.mostOverlappingCount);
            jo.put("roster_overlap", ro);
        }
        return jo;
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------
    private BatchRecord mapRow(Map<String, Object> r) {
        BatchRecord b = new BatchRecord();
        b.id = r.get("id") != null ? ((Number) r.get("id")).longValue() : null;
        b.batchId = str(r.get("batch_id"));
        b.kpiCode = str(r.get("kpi_code"));
        b.periodCode = str(r.get("period_code"));
        b.reportPeriodLabel = str(r.get("report_period_label"));
        b.inputProfile = str(r.get("input_profile"));
        b.batchNo = r.get("batch_no") != null ? ((Number) r.get("batch_no")).intValue() : 1;
        b.batchLabel = str(r.get("batch_label"));
        b.sourceOrgId = str(r.get("source_org_id"));
        b.sourceOrgName = str(r.get("source_org_name"));
        b.sourceMode = str(r.get("source_mode"));
        b.uploadMode = str(r.get("upload_mode"));
        b.status = str(r.get("status"));
        b.shortShape = str(r.get("short_shape"));
        b.numerator = dbl(r.get("numerator"));
        b.denominator = dbl(r.get("denominator"));
        b.scoreValue = dbl(r.get("score_value"));
        b.sampleSize = intVal(r.get("sample_size"));
        b.sharedDenominator = boolVal(r.get("shared_denominator"));
        b.computedValue = dbl(r.get("computed_value"));
        b.rowCount = r.get("row_count") != null ? ((Number) r.get("row_count")).intValue() : 0;
        b.metricsJson = str(r.get("metrics_json"));
        b.fileName = str(r.get("file_name"));
        b.fileSha256 = str(r.get("file_sha256"));
        b.notes = str(r.get("notes"));
        b.operationId = str(r.get("operation_id"));
        b.replacesBatchId = str(r.get("replaces_batch_id"));
        b.supersededByBatchId = str(r.get("superseded_by_batch_id"));
        b.supersededOperationId = str(r.get("superseded_operation_id"));
        b.uploadedBy = intVal(r.get("uploaded_by"));
        b.uploadedByName = str(r.get("uploaded_by_name"));
        b.uploadedAt = r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : "";
        b.archivedBy = intVal(r.get("archived_by"));
        b.archivedAt = r.get("archived_at") != null ? String.valueOf(r.get("archived_at")) : null;
        return b;
    }

    private BatchRecord toSyntheticRecord(IncomingBatch in, int batchNo) {
        BatchRecord b = new BatchRecord();
        b.batchId = "PREVIEW_INCOMING";
        b.kpiCode = in.kpiCode;
        b.periodCode = in.periodCode;
        b.reportPeriodLabel = in.reportPeriodLabel;
        b.inputProfile = in.inputProfile;
        b.batchNo = batchNo;
        b.batchLabel = defaultBatchLabel(in.batchLabel, in.sourceOrgName, in.fileName, batchNo);
        b.sourceOrgId = in.sourceOrgId;
        b.sourceOrgName = in.sourceOrgName;
        b.sourceMode = in.sourceMode;
        b.status = STATUS_ACTIVE;
        b.shortShape = in.shortShape.name();
        b.numerator = in.numerator;
        b.denominator = in.denominator;
        b.scoreValue = in.scoreValue;
        b.sampleSize = in.sampleSize;
        b.sharedDenominator = in.sharedDenominator;
        b.computedValue = in.computedValue;
        b.rowCount = in.rowCount > 0 ? in.rowCount : 1;
        b.fileName = in.fileName;
        b.fileSha256 = in.fileSha256;
        b.notes = in.notes;
        return b;
    }

    private static int nextBatchNo(List<BatchRecord> batches) {
        int max = 0;
        if (batches != null) {
            for (BatchRecord b : batches) {
                if (b.batchNo > max) max = b.batchNo;
            }
        }
        return max + 1;
    }

    private static BatchRecord findBatchById(List<BatchRecord> batches, String batchId) {
        if (batches == null || batchId == null || batchId.trim().isEmpty()) return null;
        for (BatchRecord b : batches) {
            if (batchId.trim().equals(b.batchId)) return b;
        }
        return null;
    }

    private static String str(Object o) {
        return o != null ? String.valueOf(o) : null;
    }

    private static Double dbl(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : null;
    }

    private static Integer intVal(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : null;
    }

    private static boolean boolVal(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        String s = String.valueOf(o).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static boolean eqDouble(Double a, Double b) {
        if (a == null || b == null) return false;
        return Math.abs(a - b) < 0.0001;
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    // -------------------------------------------------------------------------
    // Reusable Summary-Controller Multi-Batch Facade Helpers (Phase 3)
    // -------------------------------------------------------------------------
    public ResponseEntity<String> executeSummaryMultiBatchUpload(
            IncomingBatch incoming,
            UploadMode requestedMode,
            String targetBatchId,
            boolean dryRun,
            boolean confirmWarnings,
            String unitLabel,
            Runnable ensureLegacySeeded,
            Consumer<CommitOutcome> onCommitted,
            Supplier<JSONObject> responseSupplier) {
        if (!dryRun && isPeriodApproved(incoming.kpiCode, incoming.periodCode)) {
            return buildPeriodApprovedResponse(incoming.kpiCode, incoming.periodCode);
        }
        if (ensureLegacySeeded != null) {
            ensureLegacySeeded.run();
        }
        List<BatchRecord> activeBatches = listBatches(incoming.kpiCode, incoming.periodCode, incoming.inputProfile, false);
        PreviewReport preview = evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (dryRun) {
            return buildPreviewResponse(
                    incoming.kpiCode, incoming.periodCode,
                    incoming.reportPeriodLabel != null ? incoming.reportPeriodLabel : incoming.periodCode,
                    unitLabel != null ? unitLabel : "%",
                    isPeriodApproved(incoming.kpiCode, incoming.periodCode),
                    preview);
        }
        if (preview.requiresModeSelection) {
            return buildModeRequiredResponse(incoming.periodCode, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(new JSONObject()
                            .put("status", "ERROR")
                            .put("message", preview.hardErrors.get(0).message)
                            .put("preview", previewToJson(preview))
                            .toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return buildWarningsConflictResponse(incoming.periodCode, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (GuardrailIssue w : preview.warnings) {
            ackCodes.add(w.code);
        }
        CommitOutcome committed = commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        if (onCommitted != null) {
            onCommitted.accept(committed);
        }

        JSONObject payload = responseSupplier != null ? responseSupplier.get() : new JSONObject();
        payload.put("status", "SUCCESS");
        payload.put("operation_id", committed.operationId);
        payload.put("upload_mode", committed.uploadMode.name());
        payload.put("active_batch_count", committed.activeBatches.size());
        payload.put("uploaded_count", 1);
        payload.put("batch_id", committed.createdBatch.batchId);
        if (incoming.fileName != null) {
            payload.put("file_name", incoming.fileName);
        }
        String u = unitLabel != null ? unitLabel : "%";
        String valStr = committed.aggregate != null && committed.aggregate.computedValue != null
                ? formatNum(committed.aggregate.computedValue) + (u.equals("%") ? "%" : (" " + u))
                : "";
        payload.put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho %s (tổng hợp %d đợt = %s).",
                        committed.createdBatch.batchNo, incoming.kpiCode, committed.activeBatches.size(), valStr)
                : String.format("Tải lên và đồng bộ dữ liệu KPI %s thành công (%s).", incoming.kpiCode, valStr));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    public ResponseEntity<String> executeDeleteAllBatches(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            Integer actorId,
            String actorName,
            Runnable ensureLegacySeeded,
            Runnable onCleared,
            Supplier<JSONObject> responseSupplier) {
        if (isPeriodApproved(kpiCode, periodCode)) {
            return buildPeriodApprovedResponse(kpiCode, periodCode);
        }
        if (ensureLegacySeeded != null) {
            ensureLegacySeeded.run();
        }
        deleteAllBatches(kpiCode, periodCode, inputProfile, shape, actorId, actorName,
                "Xóa toàn bộ các đợt dữ liệu " + kpiCode + " trong kỳ");
        if (onCleared != null) {
            onCleared.run();
        }
        JSONObject payload = responseSupplier != null ? responseSupplier.get() : new JSONObject();
        payload.put("status", "SUCCESS");
        payload.put("period_code", periodCode);
        payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu " + kpiCode + " (có thể khôi phục từ Lịch sử).");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    public ResponseEntity<String> executeDeleteSingleBatch(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            String batchId,
            Integer actorId,
            String actorName,
            Runnable ensureLegacySeeded,
            Consumer<MutationOutcome> onMutated,
            Supplier<JSONObject> responseSupplier) {
        if (isPeriodApproved(kpiCode, periodCode)) {
            return buildPeriodApprovedResponse(kpiCode, periodCode);
        }
        if (ensureLegacySeeded != null) {
            ensureLegacySeeded.run();
        }
        MutationOutcome outcome = deleteBatch(kpiCode, periodCode, inputProfile, shape, batchId, actorId, actorName, null);
        if (outcome.error != null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        if (onMutated != null) {
            onMutated.accept(outcome);
        }
        JSONObject payload = responseSupplier != null ? responseSupplier.get() : new JSONObject();
        payload.put("status", "SUCCESS");
        payload.put("operation_id", outcome.operationId);
        payload.put("message", outcome.activeBatches.isEmpty()
                ? "Đã xóa đợt cuối cùng của " + kpiCode + "."
                : "Đã xóa đợt dữ liệu và tính lại chỉ số " + kpiCode + ".");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    public ResponseEntity<String> executeRenameBatch(
            String kpiCode,
            String periodCode,
            String inputProfile,
            String batchId,
            Map<String, Object> body,
            Supplier<JSONObject> responseSupplier) {
        String label = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null;
        String notes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null;
        boolean ok = updateBatchMetadata(kpiCode, periodCode, inputProfile, batchId, label, notes);
        if (!ok) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject payload = responseSupplier != null ? responseSupplier.get() : new JSONObject();
        payload.put("status", "SUCCESS");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    public ResponseEntity<String> executeRestoreBatch(
            String kpiCode,
            String periodCode,
            String inputProfile,
            KpiShortFormController.ShortShape shape,
            Map<String, Object> body,
            Consumer<MutationOutcome> onMutated,
            Supplier<JSONObject> responseSupplier) {
        if (isPeriodApproved(kpiCode, periodCode)) {
            return buildPeriodApprovedResponse(kpiCode, periodCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        MutationOutcome outcome = restoreBatchOrOperation(kpiCode, periodCode, inputProfile, shape, opId, batchId, actorId, actorName);
        if (outcome.error != null) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        if (onMutated != null) {
            onMutated.accept(outcome);
        }
        JSONObject payload = responseSupplier != null ? responseSupplier.get() : new JSONObject();
        payload.put("status", "SUCCESS");
        payload.put("operation_id", outcome.operationId);
        payload.put("message", "Đã khôi phục thành công dữ liệu " + kpiCode + " từ lịch sử.");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    private static String formatNum(Double v) {
        if (v == null) return "";
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
