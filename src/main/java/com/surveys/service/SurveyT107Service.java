package com.surveys.service;

import com.kpi.KpiH402CalculationService;
import com.kpi.KpiH403CalculationService;
import com.kpi.KpiH404CalculationService;
import com.kpi.KpiH405CalculationService;
import com.kpi.StudentSurveyKpiSupport;
import jakarta.annotation.PostConstruct;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.xml.sax.ContentHandler;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;

import javax.xml.parsers.SAXParserFactory;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SurveyT107Service {

    private static final Logger log = LoggerFactory.getLogger(SurveyT107Service.class);
    private static final String SURVEY_ID = "T1.07";
    private static final String BLOCK_ID = "T107_BLOCK_MAIN";
    private static final Pattern SECTION_PREFIX_PATTERN = Pattern.compile("^\\d+(?:\\.\\d+)+\\s*:\\s*(.+)$");
    private static final Pattern NUMERIC_SECTION_PATTERN = Pattern.compile("^\\d+(?:\\.\\d+)*\\s*:");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private SurveyStatsService surveyStatsService;

    @Autowired(required = false)
    private com.kpi.kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiH402CalculationService kpiH402CalculationService;

    @Autowired(required = false)
    private KpiH403CalculationService kpiH403CalculationService;

    @Autowired(required = false)
    private KpiH404CalculationService kpiH404CalculationService;

    @Autowired(required = false)
    private KpiH405CalculationService kpiH405CalculationService;

    @PostConstruct
    public void initDatabaseTables() {
        // Core survey tables are established in database migrations.
    }

    public JSONObject processT107Excel(InputStream inputStream, String fileName, String periodId, String uploadedBy) {
        return processT107Excel(inputStream, fileName, periodId, uploadedBy, null);
    }

    public JSONObject processT107Excel(InputStream inputStream, String fileName, String periodId, String uploadedBy, String departmentId) {
        JSONObject result = new JSONObject();

        try {
            org.apache.poi.util.IOUtils.setByteArrayMaxOverride(1_000_000_000);
        } catch (Throwable t) {
            log.warn("Could not set IOUtils byteArrayMaxOverride: {}", t.getMessage());
        }

        File tempFile = null;
        try {
            tempFile = File.createTempFile("survey_t107_", ".xlsx");
            Files.copy(inputStream, tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.warn("Could not buffer stream to temp file: {}", e.getMessage());
        }

        ParsedWorkbook parsed = null;
        if (tempFile != null && tempFile.length() > 0) {
            parsed = parseT107ExcelSAX(tempFile);
            if (parsed.success) {
                log.info("Parsed T1.07 Excel via SAX streaming. Rows: {}, Avg: {}, StructuredQuestions: {}",
                    parsed.validResponsesCount, parsed.overallAvg, parsed.surveySchema.gridQuestions.size());
            } else if (parsed.errorMessage != null && parsed.errorMessage.contains("Không tìm thấy trang tính")) {
                deleteQuietly(tempFile);
                result.put("code", 400);
                result.put("description", parsed.errorMessage);
                return result;
            }
        }

        if (parsed == null || !parsed.success) {
            parsed = parseT107ExcelDOM(tempFile, inputStream);
            if (!parsed.success) {
                deleteQuietly(tempFile);
                result.put("code", parsed.errorCode > 0 ? parsed.errorCode : 400);
                result.put("description", parsed.errorMessage != null ? parsed.errorMessage : "Không thể đọc tệp Excel.");
                return result;
            }
        }

        deleteQuietly(tempFile);

        final ParsedWorkbook finalParsed = parsed;
        final double finalAverageScore = finalParsed.overallAvg;
        final int finalResponses = finalParsed.validResponsesCount;
        final String targetSheet = finalParsed.sheetName;
        final boolean hasStructuredQuestions = finalParsed.surveySchema.hasGridQuestions();

        try {
            initDatabaseTables();
            JSONObject txResult = transactionTemplate.execute(status -> {
                BigDecimal roundedAverage = BigDecimal.valueOf(finalAverageScore).setScale(2, RoundingMode.HALF_UP);
                String safeUploadedBy = (uploadedBy != null && !uploadedBy.isEmpty()) ? uploadedBy : "Admin";

                // Resolve target period_id & period_code BEFORE creating/updating the campaign
                PeriodContext periodCtx = resolveT107PeriodContext(periodId);
                String campaignPeriodCode = periodCtx.periodCode != null ? periodCtx.periodCode : "2025-2026";
                String campaignId = buildCampaignId(campaignPeriodCode);

                String surveyTitle = "Khảo sát Mức độ hài lòng của SV về CTĐT (KPI T1.07)";
                String surveyType = "Đánh giá học phần";
                String inputMethod = "MANUAL_EXCEL";

                // 1. Upsert survey entry in surveys
                String upsertSurveySql =
                    "IF NOT EXISTS (SELECT 1 FROM dbo.surveys WHERE id = ?) " +
                    "BEGIN " +
                    "    INSERT INTO dbo.surveys (id, survey_type, input_method, title, description, is_active, created_by, created_at, updated_at) " +
                    "    VALUES (?, ?, ?, ?, N'Tự động tạo khi tải lên tệp Excel khảo sát KPI T1.07', 1, ?, GETDATE(), GETDATE()); " +
                    "END " +
                    "ELSE " +
                    "BEGIN " +
                    "    UPDATE dbo.surveys SET survey_type = ?, input_method = ?, is_ignored = 0, updated_at = GETDATE() WHERE id = ?; " +
                    "END;";
                jdbcTemplate.update(upsertSurveySql, SURVEY_ID, SURVEY_ID, surveyType, inputMethod, surveyTitle, safeUploadedBy, surveyType, inputMethod, SURVEY_ID);

                // 2. Clean up any legacy truncated campaign records for this exact semester_code before upserting
                Set<String> campaignIdsToClean = new LinkedHashSet<>();
                campaignIdsToClean.add(campaignId);
                String legacyCampaignId = buildLegacyTruncatedCampaignId(campaignPeriodCode);
                if (!legacyCampaignId.equals(campaignId)) {
                    List<Map<String, Object>> legacyRows = jdbcTemplate.queryForList(
                        "SELECT id, semester_code FROM dbo.survey_campaigns WITH (NOLOCK) WHERE survey_id = ? AND id = ?",
                        SURVEY_ID, legacyCampaignId
                    );
                    if (!legacyRows.isEmpty()) {
                        Object legSem = legacyRows.get(0).get("semester_code");
                        if (legSem == null || campaignPeriodCode.equalsIgnoreCase(legSem.toString().trim())) {
                            campaignIdsToClean.add(legacyCampaignId);
                        }
                    }
                }

                // 3. Upsert campaign entry in survey_campaigns
                String campaignTitle = "Đợt tải lên Excel T1.07 (" + fileName + ")";
                String semesterName = com.kpi.kpiExtend.formatPeriodDisplay(campaignPeriodCode);
                String upsertCampaignSql =
                    "IF NOT EXISTS (SELECT 1 FROM dbo.survey_campaigns WHERE id = ?) " +
                    "BEGIN " +
                    "    INSERT INTO dbo.survey_campaigns (id, survey_id, title, semester_code, semester_name, max_responses, is_active, created_at, updated_at) " +
                    "    VALUES (?, ?, ?, ?, ?, 1, 1, GETDATE(), GETDATE()); " +
                    "END " +
                    "ELSE " +
                    "BEGIN " +
                    "    UPDATE dbo.survey_campaigns SET title = ?, semester_code = ?, semester_name = ?, updated_at = GETDATE() WHERE id = ?; " +
                    "END;";
                jdbcTemplate.update(
                    upsertCampaignSql,
                    campaignId, campaignId, SURVEY_ID, toNVarChar(campaignTitle), campaignPeriodCode, toNVarChar(semesterName),
                    toNVarChar(campaignTitle), campaignPeriodCode, toNVarChar(semesterName), campaignId
                );

                // 4. Upsert structured question/matrix schema when multi-question columns exist
                if (hasStructuredQuestions) {
                    upsertStructuredSurveySchema(finalParsed.surveySchema);
                }

                // 5. Replace responses & answers for this campaign cleanly
                deleteCampaignResponses(campaignIdsToClean, campaignId);
                bulkInsertResponsesAndAnswers(SURVEY_ID, campaignId, finalParsed);

                Integer syncedPeriodId = syncToKpiDataPoints(roundedAverage.doubleValue(), fileName, periodId, finalResponses, departmentId);

                try {
                    surveyStatsService.recomputeCampaignAsync(SURVEY_ID, campaignId);
                } catch (Exception e) {
                    log.warn("Notice triggering async stats compute for T1.07: {}", e.getMessage());
                }

                JSONObject res = new JSONObject();
                res.put("code", 200);
                res.put("description", "Tải lên và lưu trữ thành công " + finalResponses + " lượt trả lời khảo sát T1.07 vào hệ thống!");
                res.put("survey_id", SURVEY_ID);
                res.put("campaign_id", campaignId);
                res.put("file_name", fileName);
                res.put("sheet_name", targetSheet);
                res.put("period_id", campaignPeriodCode);
                if (syncedPeriodId != null) {
                    res.put("synced_period_id", syncedPeriodId);
                }
                res.put("total_responses", finalResponses);
                res.put("average_score", roundedAverage.doubleValue());
                res.put("structured_questions_count", finalParsed.surveySchema.gridQuestions.size());
                res.put("kpi_code", "T1.07");
                return res;
            });

            if (txResult != null && txResult.optInt("code") == 200) {
                if (kpiExtendService != null) {
                    try {
                        kpiExtendService.invalidateKpisWithAssignmentsCache();
                    } catch (Exception e) {
                        log.warn("Could not invalidate KPI assignments cache after T1.07 upload: {}", e.getMessage());
                    }
                }

                if (hasStructuredQuestions) {
                    JSONObject relatedKpis = triggerDependentStudentSatisfactionKpis();
                    txResult.put("related_kpis", relatedKpis);
                }
            }
            return txResult;
        } catch (Exception e) {
            log.error("Error persisting T1.07 survey batch data: ", e);
            result.put("code", 500);
            result.put("description", "Lỗi lưu dữ liệu cơ sở dữ liệu: " + e.getMessage());
            return result;
        }
    }

    private JSONObject triggerDependentStudentSatisfactionKpis() {
        JSONObject related = new JSONObject();
        if (kpiH402CalculationService != null) {
            related.put("H4.02", safeCalculate(() -> kpiH402CalculationService.calculateAndSaveH402(null, true)));
        }
        if (kpiH403CalculationService != null) {
            related.put("H4.03", safeCalculate(() -> kpiH403CalculationService.calculateAndSaveH403(null, true)));
        }
        if (kpiH404CalculationService != null) {
            related.put("H4.04", safeCalculate(() -> kpiH404CalculationService.calculateAndSaveH404(null, true)));
        }
        if (kpiH405CalculationService != null) {
            related.put("H4.05", safeCalculate(() -> kpiH405CalculationService.calculateAndSaveH405(null, true)));
        }
        return related;
    }

    private JSONObject safeCalculate(java.util.function.Supplier<JSONObject> supplier) {
        try {
            return supplier.get();
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return err;
        }
    }

    private void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            try { file.delete(); } catch (Exception ignored) {}
        }
    }

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private String buildCampaignId(String periodCode) {
        String clean = periodCode.replaceAll("[^a-zA-Z0-9_-]", "");
        if (clean.length() > 93) {
            clean = clean.substring(0, 93);
        }
        return "C_T107_" + clean;
    }

    private String buildLegacyTruncatedCampaignId(String periodCode) {
        String clean = periodCode.replaceAll("[^a-zA-Z0-9_-]", "");
        if (clean.length() > 13) {
            clean = clean.substring(0, 13);
        }
        return "C_T107_" + clean;
    }

    private PeriodContext resolveT107PeriodContext(String periodInput) {
        String normalized = normalizePeriodInput(periodInput);
        List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
            "SELECT TOP 1 k.kpi_id, k.cycle_id, c.cycle_type " +
            "FROM dbo.kpi_definitions k " +
            "LEFT JOIN dbo.cycle_definitions c ON k.cycle_id = c.cycle_id " +
            "WHERE k.kpi_code = 'T1.07' AND (k.is_deleted = 0 OR k.is_deleted IS NULL)"
        );
        if (kpiRows.isEmpty()) {
            return new PeriodContext(null, normalized != null ? normalized : "2025-2026");
        }

        Map<String, Object> kpiDef = kpiRows.get(0);
        Integer cycleId = kpiDef.get("cycle_id") != null ? ((Number) kpiDef.get("cycle_id")).intValue() : null;
        String cycleType = kpiDef.get("cycle_type") != null ? kpiDef.get("cycle_type").toString().trim() : null;

        int resolvedId = resolveTargetPeriodId(cycleId, cycleType, periodInput);
        String resolvedCode = normalized != null ? normalized : "2025-2026";
        try {
            List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code FROM dbo.period_instances WITH (NOLOCK) WHERE period_id = ?",
                resolvedId
            );
            if (!pRows.isEmpty() && pRows.get(0).get("period_code") != null) {
                resolvedCode = pRows.get(0).get("period_code").toString().trim();
            }
        } catch (Exception ignored) {}

        return new PeriodContext(resolvedId, resolvedCode);
    }

    private void upsertStructuredSurveySchema(SurveySchema schema) {
        // Block
        jdbcTemplate.update(
            "IF NOT EXISTS (SELECT 1 FROM dbo.survey_blocks WHERE id = ?) " +
            "    INSERT INTO dbo.survey_blocks (id, survey_id, title, is_visible, is_clo_evaluation) VALUES (?, ?, N'Nội dung khảo sát sinh viên', 1, 0) " +
            "ELSE " +
            "    UPDATE dbo.survey_blocks SET survey_id = ? WHERE id = ?",
            BLOCK_ID, BLOCK_ID, SURVEY_ID, SURVEY_ID, BLOCK_ID
        );

        for (GridQuestionSpec q : schema.gridQuestions.values()) {
            jdbcTemplate.update(
                "IF NOT EXISTS (SELECT 1 FROM dbo.survey_questions WHERE id = ?) " +
                "    INSERT INTO dbo.survey_questions (id, block_id, question_type, is_required, content, has_other_option, is_from_category) " +
                "    VALUES (?, ?, 'GridSingleChoice', 0, ?, 0, 0) " +
                "ELSE " +
                "    UPDATE dbo.survey_questions SET block_id = ?, question_type = 'GridSingleChoice', content = ? WHERE id = ?",
                q.questionId, q.questionId, BLOCK_ID, toNVarChar(q.title), BLOCK_ID, toNVarChar(q.title), q.questionId
            );

            for (GridRowSpec r : q.rows.values()) {
                jdbcTemplate.update(
                    "IF NOT EXISTS (SELECT 1 FROM dbo.question_matrix_rows WHERE id = ?) " +
                    "    INSERT INTO dbo.question_matrix_rows (id, question_id, content) VALUES (?, ?, ?) " +
                    "ELSE " +
                    "    UPDATE dbo.question_matrix_rows SET question_id = ?, content = ? WHERE id = ?",
                    r.rowId, r.rowId, q.questionId, toNVarChar(r.rowTitle), q.questionId, toNVarChar(r.rowTitle), r.rowId
                );
            }

            for (int score = 1; score <= 5; score++) {
                String colId = q.colIdsByScore.get(score);
                String colLabel = String.valueOf(score);
                jdbcTemplate.update(
                    "IF NOT EXISTS (SELECT 1 FROM dbo.question_matrix_cols WHERE id = ?) " +
                    "    INSERT INTO dbo.question_matrix_cols (id, question_id, content) VALUES (?, ?, ?) " +
                    "ELSE " +
                    "    UPDATE dbo.question_matrix_cols SET question_id = ?, content = ? WHERE id = ?",
                    colId, colId, q.questionId, toNVarChar(colLabel), q.questionId, toNVarChar(colLabel), colId
                );
            }
        }
    }

    private void deleteCampaignResponses(Set<String> campaignIdsToClean, String currentCampaignId) {
        final int deleteBatchSize = 5000;
        for (String cid : campaignIdsToClean) {
            int deleted;
            do {
                deleted = jdbcTemplate.update(
                    "DELETE TOP (" + deleteBatchSize + ") a FROM dbo.survey_response_answers a " +
                    "INNER JOIN dbo.survey_responses r ON a.response_id = r.id " +
                    "WHERE r.survey_id = ? AND r.campaign_id = ?",
                    SURVEY_ID, cid
                );
            } while (deleted == deleteBatchSize);

            do {
                deleted = jdbcTemplate.update(
                    "DELETE TOP (" + deleteBatchSize + ") FROM dbo.survey_responses " +
                    "WHERE survey_id = ? AND campaign_id = ?",
                    SURVEY_ID, cid
                );
            } while (deleted == deleteBatchSize);

            if (!cid.equals(currentCampaignId)) {
                jdbcTemplate.update(
                    "DELETE FROM dbo.survey_campaigns WHERE survey_id = ? AND id = ?",
                    SURVEY_ID, cid
                );
            }
        }
    }

    private void bulkInsertResponsesAndAnswers(String surveyId, String campaignId, ParsedWorkbook parsed) {
        List<ParsedRow> responseRows = parsed.rows;
        if (responseRows == null || responseRows.isEmpty()) return;

        final int maxResponsesPerStmt = 250;
        for (int i = 0; i < responseRows.size(); i += maxResponsesPerStmt) {
            int end = Math.min(i + maxResponsesPerStmt, responseRows.size());
            List<ParsedRow> subList = responseRows.subList(i, end);

            StringBuilder sql = new StringBuilder(
                "INSERT INTO dbo.survey_responses (id, survey_id, campaign_id, user_code, full_name, role, class_code, is_answered, created_at, updated_at) VALUES "
            );

            List<Object> params = new ArrayList<>(subList.size() * 6);
            for (int j = 0; j < subList.size(); j++) {
                ParsedRow resp = subList.get(j);
                if (resp.respId == null || resp.respId.length() > 24) {
                    resp.respId = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                }
                String studentCode = truncate(resp.studentCode, 50);
                String studentName = truncate(resp.studentName, 150);
                String programName = truncate(resp.programName, 100);

                if (j > 0) sql.append(",");
                sql.append("(?, ?, ?, ?, ?, N'Sinh viên', ?, 1, GETDATE(), GETDATE())");

                params.add(resp.respId);
                params.add(surveyId);
                params.add(campaignId);
                params.add(studentCode);
                params.add(studentName);
                params.add(programName);
            }

            jdbcTemplate.update(sql.toString(), params.toArray());
        }

        if (!parsed.surveySchema.hasGridQuestions()) {
            insertScalarT107Answers(responseRows);
        } else {
            insertStructuredGridAnswers(parsed.surveySchema, responseRows);
        }
    }

    private void insertScalarT107Answers(List<ParsedRow> responseRows) {
        final int maxAnswersPerStmt = 500;
        for (int i = 0; i < responseRows.size(); i += maxAnswersPerStmt) {
            int end = Math.min(i + maxAnswersPerStmt, responseRows.size());
            List<ParsedRow> subList = responseRows.subList(i, end);

            StringBuilder sql = new StringBuilder(
                "INSERT INTO dbo.survey_response_answers (id, response_id, question_id, choices) VALUES "
            );

            List<Object> params = new ArrayList<>(subList.size() * 3);
            for (int j = 0; j < subList.size(); j++) {
                ParsedRow resp = subList.get(j);
                String answerId = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                if (j > 0) sql.append(",");
                sql.append("(?, ?, 'Q_T1.07_RATING', ?)");

                params.add(answerId);
                params.add(resp.respId);
                params.add(String.valueOf(resp.roundedAverage));
            }
            jdbcTemplate.update(sql.toString(), params.toArray());
        }
    }

    private void insertStructuredGridAnswers(SurveySchema schema, List<ParsedRow> responseRows) {
        List<AnswerInsertItem> batch = new ArrayList<>(400);
        Collection<GridQuestionSpec> questions = schema.gridQuestions.values();

        for (ParsedRow resp : responseRows) {
            if (resp.gridScores == null) continue;
            for (GridQuestionSpec q : questions) {
                JSONArray choicesArr = new JSONArray();
                for (GridRowSpec r : q.rows.values()) {
                    double score = resp.gridScores[r.scoreSlot];
                    if (Double.isNaN(score) || score < 1.0 || score > 5.0) continue;

                    JSONObject item = new JSONObject();
                    item.put("idHang", r.rowId);
                    item.put("textHang", r.rowTitle);

                    int roundedInt = (int) Math.round(score);
                    if (Math.abs(score - roundedInt) < 1e-6 && roundedInt >= 1 && roundedInt <= 5) {
                        item.put("idCot", q.colIdsByScore.get(roundedInt));
                        item.put("textCot", String.valueOf(roundedInt));
                    } else {
                        item.put("textCot", String.valueOf(score));
                    }
                    choicesArr.put(item);
                }

                if (choicesArr.length() > 0) {
                    batch.add(new AnswerInsertItem(resp.respId, q.questionId, choicesArr.toString()));
                    if (batch.size() >= 400) {
                        flushAnswerBatch(batch);
                        batch.clear();
                    }
                }
            }
        }
        if (!batch.isEmpty()) {
            flushAnswerBatch(batch);
        }
    }

    private void flushAnswerBatch(List<AnswerInsertItem> batch) {
        StringBuilder sql = new StringBuilder(
            "INSERT INTO dbo.survey_response_answers (id, response_id, question_id, choices) VALUES "
        );
        List<Object> params = new ArrayList<>(batch.size() * 4);
        for (int i = 0; i < batch.size(); i++) {
            AnswerInsertItem item = batch.get(i);
            String answerId = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            if (i > 0) sql.append(",");
            sql.append("(?, ?, ?, ?)");
            params.add(answerId);
            params.add(item.responseId);
            params.add(item.questionId);
            params.add(toNVarChar(item.choicesJson));
        }
        jdbcTemplate.update(sql.toString(), params.toArray());
    }

    private static String truncate(String val, int maxLen) {
        if (val == null) return "";
        return val.length() > maxLen ? val.substring(0, maxLen) : val;
    }

    Integer syncToKpiDataPoints(double averageScore, String fileName, String periodId, int totalResponses, String requestedDeptId) {
        try {
            List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 k.kpi_id, k.cycle_id, c.cycle_type " +
                "FROM dbo.kpi_definitions k " +
                "LEFT JOIN dbo.cycle_definitions c ON k.cycle_id = c.cycle_id " +
                "WHERE k.kpi_code = 'T1.07' AND (k.is_deleted = 0 OR k.is_deleted IS NULL)"
            );
            if (kpiRows.isEmpty()) {
                log.warn("KPI code T1.07 not found in kpi_definitions table.");
                return null;
            }

            Map<String, Object> kpiDef = kpiRows.get(0);
            Integer kpiId = ((Number) kpiDef.get("kpi_id")).intValue();
            Integer cycleId = kpiDef.get("cycle_id") != null ? ((Number) kpiDef.get("cycle_id")).intValue() : null;
            String cycleType = kpiDef.get("cycle_type") != null ? kpiDef.get("cycle_type").toString().trim() : null;

            int intPeriodId = resolveTargetPeriodId(cycleId, cycleType, periodId);
            String notesText = "Trung bình điểm khảo sát SV về CTĐT (Tên tệp: " + fileName + ", Tổng số lượt: " + totalResponses + ")";

            upsertKpiDataPointForDept(kpiId, intPeriodId, null, averageScore, notesText);

            Set<String> targetDeptIds = new LinkedHashSet<>();
            if (requestedDeptId != null && !requestedDeptId.trim().isEmpty() && !"null".equalsIgnoreCase(requestedDeptId.trim())) {
                targetDeptIds.add(requestedDeptId.trim());
            }
            try {
                List<String> assignedDeptIds = jdbcTemplate.queryForList(
                    "SELECT DISTINCT CAST(department_id AS VARCHAR(100)) FROM dbo.kpi_assignments WHERE kpi_id = ? AND department_id IS NOT NULL",
                    String.class, kpiId
                );
                for (String d : assignedDeptIds) {
                    if (d != null && !d.trim().isEmpty() && !"null".equalsIgnoreCase(d.trim())) {
                        targetDeptIds.add(d.trim());
                    }
                }
            } catch (Exception deptEx) {
                log.warn("Could not query assigned departments for T1.07: {}", deptEx.getMessage());
            }

            for (String deptId : targetDeptIds) {
                upsertKpiDataPointForDept(kpiId, intPeriodId, deptId, averageScore, notesText);
            }

            log.info("Synced KPI T1.07 actual_value to {} for period_id {} (departments: {})", averageScore, intPeriodId, targetDeptIds.size());
            return intPeriodId;
        } catch (Exception e) {
            log.error("Error syncing T1.07 score to kpi_data_points: ", e);
            return null;
        }
    }

    private void upsertKpiDataPointForDept(int kpiId, int periodId, String departmentId, double averageScore, String notesText) {
        List<Integer> existingIds;
        if (departmentId == null) {
            existingIds = jdbcTemplate.query(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                (rs, rowNum) -> rs.getInt("data_id"), kpiId, periodId
            );
        } else {
            existingIds = jdbcTemplate.query(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id = ? ORDER BY data_id DESC",
                (rs, rowNum) -> rs.getInt("data_id"), kpiId, periodId, departmentId
            );
        }

        if (!existingIds.isEmpty()) {
            jdbcTemplate.update(
                "UPDATE dbo.kpi_data_points SET actual_value = ?, status_id = 5, notes = ?, updated_at = GETDATE() WHERE data_id = ?",
                averageScore, notesText, existingIds.get(0)
            );
        } else if (departmentId == null) {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, status_id, notes, updated_at) VALUES (?, ?, ?, 5, ?, GETDATE())",
                kpiId, periodId, averageScore, notesText
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, department_id, actual_value, status_id, notes, updated_at) VALUES (?, ?, ?, ?, 5, ?, GETDATE())",
                kpiId, periodId, departmentId, averageScore, notesText
            );
        }
    }

    private int resolveTargetPeriodId(Integer cycleId, String cycleType, String periodInput) {
        String normalized = normalizePeriodInput(periodInput);

        if (normalized != null && normalized.matches("^\\d+$")) {
            try {
                int parsed = Integer.parseInt(normalized);
                List<Integer> ids = cycleId != null
                    ? jdbcTemplate.query("SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_id = ? AND cycle_id = ?", (rs, rowNum) -> rs.getInt("period_id"), parsed, cycleId)
                    : jdbcTemplate.query("SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_id = ?", (rs, rowNum) -> rs.getInt("period_id"), parsed);
                if (!ids.isEmpty()) {
                    return ids.get(0);
                }
            } catch (NumberFormatException ignored) {}
        }

        if (cycleId != null) {
            if (normalized != null) {
                String stripped = normalized.replaceAll("^(SCHOOLYEAR_|ANNUAL_|TERM_|QUARTERLY_|MONTHLY_)", "");
                List<Integer> ids = jdbcTemplate.query(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = ? AND (period_code = ? OR period_code LIKE ?) ORDER BY period_id DESC",
                    (rs, rowNum) -> rs.getInt("period_id"), cycleId, normalized, "%" + stripped
                );
                if (!ids.isEmpty()) {
                    return ids.get(0);
                }
                if (kpiExtendService != null && cycleType != null && isPeriodCompatibleWithCycle(cycleType, normalized)) {
                    int resolved = kpiExtendService.resolveOrCreatePeriodInstanceByCode(cycleId, cycleType, normalized);
                    if (resolved > 0) {
                        return resolved;
                    }
                }
            }

            if (kpiExtendService != null && cycleType != null) {
                Date refDate = new Date();
                int currPid = kpiExtendService.getOrCreatePeriodInstance(cycleId, cycleType, refDate);
                List<Map<String, Object>> currRows = jdbcTemplate.queryForList(
                    "SELECT start_date, end_date FROM dbo.period_instances WHERE period_id = ?", currPid
                );
                if (!currRows.isEmpty()) {
                    java.sql.Date currStart = (java.sql.Date) currRows.get(0).get("start_date");
                    java.sql.Date currEnd = (java.sql.Date) currRows.get(0).get("end_date");
                    if (currEnd != null && refDate.before(currEnd) && currStart != null) {
                        Calendar prevCal = Calendar.getInstance();
                        prevCal.setTime(currStart);
                        prevCal.add(Calendar.DAY_OF_YEAR, -1);
                        return kpiExtendService.getOrCreatePeriodInstance(cycleId, cycleType, prevCal.getTime());
                    }
                }
                return currPid;
            }

            List<Integer> latestInCycle = jdbcTemplate.query(
                "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = ? ORDER BY start_date DESC, period_id DESC",
                (rs, rowNum) -> rs.getInt("period_id"), cycleId
            );
            if (!latestInCycle.isEmpty()) {
                return latestInCycle.get(0);
            }
        }

        if (normalized != null) {
            List<Integer> anyCycle = jdbcTemplate.query(
                "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? ORDER BY period_id DESC",
                (rs, rowNum) -> rs.getInt("period_id"), normalized
            );
            if (!anyCycle.isEmpty()) {
                return anyCycle.get(0);
            }
        }

        List<Integer> fallback = jdbcTemplate.query(
            "SELECT TOP 1 period_id FROM dbo.period_instances ORDER BY period_id DESC",
            (rs, rowNum) -> rs.getInt("period_id")
        );
        return !fallback.isEmpty() ? fallback.get(0) : 1;
    }

    static String normalizePeriodInput(String rawPeriod) {
        if (rawPeriod == null) return null;
        String s = rawPeriod.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "N/A".equalsIgnoreCase(s)) return null;

        Matcher mDisplayTerm = Pattern.compile("^Học\\s*kỳ\\s*(\\d+)\\s*\\(Năm\\s*học\\s*(\\d{4}-\\d{4})\\)$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mDisplayTerm.find()) {
            return "TERM_" + mDisplayTerm.group(2) + "_HK" + mDisplayTerm.group(1);
        }
        Matcher mShortTerm = Pattern.compile("^Học\\s*kỳ\\s*(\\d+)\\s*năm\\s*(\\d{4})$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mShortTerm.find()) {
            return mShortTerm.group(2) + "-HK" + mShortTerm.group(1);
        }
        Matcher mSy = Pattern.compile("^Năm\\s*học\\s*(\\d{4}-\\d{4})$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mSy.find()) {
            return mSy.group(1);
        }
        Matcher mYear = Pattern.compile("^Năm\\s*(\\d{4})$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mYear.find()) {
            return mYear.group(1);
        }
        Matcher mMonth = Pattern.compile("^Tháng\\s*(\\d{1,2})/(\\d{4})$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mMonth.find()) {
            return String.format("%s-%02d", mMonth.group(2), Integer.parseInt(mMonth.group(1)));
        }
        Matcher mQuarter = Pattern.compile("^Quý\\s*(\\d)/(\\d{4})$", Pattern.CASE_INSENSITIVE).matcher(s);
        if (mQuarter.find()) {
            return mQuarter.group(2) + "-Q" + mQuarter.group(1);
        }
        return s;
    }

    private boolean isPeriodCompatibleWithCycle(String cycleType, String code) {
        if (cycleType == null || code == null) return false;
        String ct = cycleType.trim().toLowerCase();
        if ("term".equals(ct)) {
            return code.matches("(?i)^(?:TERM_\\d{4}-\\d{4}_HK\\d+|\\d{4}-HK\\d+)$");
        }
        if ("schoolyear".equals(ct)) {
            return code.matches("(?i)^(?:SCHOOLYEAR_)?\\d{4}[-_]\\d{4}$");
        }
        if ("annual".equals(ct) || "yearly".equals(ct)) {
            return code.matches("(?i)^(?:ANNUAL_)?\\d{4}$");
        }
        if ("quarterly".equals(ct)) {
            return code.matches("(?i)^(?:QUARTERLY_)?\\d{4}[-_]Q\\d$");
        }
        if ("monthly".equals(ct)) {
            return code.matches("(?i)^\\d{4}-(?:M)?\\d{1,2}$");
        }
        return false;
    }

    private String getCellStringValue(Cell cell) {
        if (cell == null) return "";
        if (cell.getCellType() == CellType.STRING) {
            return cell.getStringCellValue();
        } else if (cell.getCellType() == CellType.NUMERIC) {
            double d = cell.getNumericCellValue();
            if (d == (long) d) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        } else if (cell.getCellType() == CellType.BOOLEAN) {
            return String.valueOf(cell.getBooleanCellValue());
        } else if (cell.getCellType() == CellType.FORMULA) {
            try {
                return String.valueOf(cell.getNumericCellValue());
            } catch (Exception e) {
                try {
                    return cell.getStringCellValue();
                } catch (Exception ex) {
                    return "";
                }
            }
        }
        return "";
    }

    private Double parseRatingValue(Cell cell, String cellStr) {
        if (cell != null && cell.getCellType() == CellType.NUMERIC) {
            double val = cell.getNumericCellValue();
            if (val >= 1.0 && val <= 5.0) return val;
        }

        String strToParse = cellStr;
        if ((strToParse == null || strToParse.isEmpty()) && cell != null && cell.getCellType() == CellType.STRING) {
            strToParse = cell.getStringCellValue().trim();
        }
        return StudentSurveyKpiSupport.parseLikertScore(strToParse, null, null);
    }

    private static XSSFColor rgbColor(int r, int g, int b) {
        return new XSSFColor(new byte[]{(byte) r, (byte) g, (byte) b}, null);
    }

    private static void applyThinBorders(XSSFCellStyle style, XSSFColor borderColor) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setTopBorderColor(borderColor);
        style.setBottomBorderColor(borderColor);
        style.setLeftBorderColor(borderColor);
        style.setRightBorderColor(borderColor);
    }

    public byte[] generateT107ExcelTemplate() {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFColor navy = rgbColor(0x1E, 0x3A, 0x8A);
            XSSFColor teal = rgbColor(0x0F, 0x76, 0x6E);
            XSSFColor titleBg = rgbColor(0xEF, 0xF6, 0xFF);
            XSSFColor sectionBg = rgbColor(0xDB, 0xEA, 0xFE);
            XSSFColor inputBg = rgbColor(0xFE, 0xF9, 0xC3);
            XSSFColor zebraBg = rgbColor(0xF8, 0xFA, 0xFC);
            XSSFColor noteBg = rgbColor(0xFF, 0xFB, 0xEB);
            XSSFColor noteText = rgbColor(0xB4, 0x53, 0x09);
            XSSFColor textDark = rgbColor(0x0F, 0x17, 0x2A);
            XSSFColor borderSlate = rgbColor(0xCB, 0xD5, 0xE1);
            XSSFColor white = rgbColor(0xFF, 0xFF, 0xFF);

            XSSFFont orgFont = workbook.createFont();
            orgFont.setFontName("Calibri");
            orgFont.setFontHeightInPoints((short) 11);
            orgFont.setBold(true);
            orgFont.setColor(navy);

            XSSFFont titleFont = workbook.createFont();
            titleFont.setFontName("Calibri");
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setBold(true);
            titleFont.setColor(navy);

            XSSFFont headerFont = workbook.createFont();
            headerFont.setFontName("Calibri");
            headerFont.setFontHeightInPoints((short) 10);
            headerFont.setBold(true);
            headerFont.setColor(white);

            XSSFFont bodyFont = workbook.createFont();
            bodyFont.setFontName("Calibri");
            bodyFont.setFontHeightInPoints((short) 10);
            bodyFont.setColor(textDark);

            XSSFFont bodyBoldFont = workbook.createFont();
            bodyBoldFont.setFontName("Calibri");
            bodyBoldFont.setFontHeightInPoints((short) 10);
            bodyBoldFont.setBold(true);
            bodyBoldFont.setColor(textDark);

            XSSFFont guideTitleFont = workbook.createFont();
            guideTitleFont.setFontName("Calibri");
            guideTitleFont.setFontHeightInPoints((short) 12);
            guideTitleFont.setBold(true);
            guideTitleFont.setColor(white);

            XSSFFont guideSectionFont = workbook.createFont();
            guideSectionFont.setFontName("Calibri");
            guideSectionFont.setFontHeightInPoints((short) 10);
            guideSectionFont.setBold(true);
            guideSectionFont.setColor(navy);

            XSSFFont noteLabelFont = workbook.createFont();
            noteLabelFont.setFontName("Calibri");
            noteLabelFont.setFontHeightInPoints((short) 10);
            noteLabelFont.setBold(true);
            noteLabelFont.setColor(noteText);

            XSSFCellStyle orgStyle = workbook.createCellStyle();
            orgStyle.setFont(orgFont);
            orgStyle.setAlignment(HorizontalAlignment.LEFT);
            orgStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            orgStyle.setIndention((short) 1);

            XSSFCellStyle titleStyle = workbook.createCellStyle();
            titleStyle.setFont(titleFont);
            titleStyle.setFillForegroundColor(titleBg);
            titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            titleStyle.setAlignment(HorizontalAlignment.LEFT);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            titleStyle.setIndention((short) 1);
            titleStyle.setBorderBottom(BorderStyle.MEDIUM);
            titleStyle.setBottomBorderColor(navy);

            XSSFCellStyle headerRefStyle = workbook.createCellStyle();
            headerRefStyle.setFont(headerFont);
            headerRefStyle.setFillForegroundColor(navy);
            headerRefStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerRefStyle.setAlignment(HorizontalAlignment.CENTER);
            headerRefStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerRefStyle.setWrapText(true);
            applyThinBorders(headerRefStyle, borderSlate);

            XSSFCellStyle headerInputStyle = workbook.createCellStyle();
            headerInputStyle.setFont(headerFont);
            headerInputStyle.setFillForegroundColor(teal);
            headerInputStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerInputStyle.setAlignment(HorizontalAlignment.CENTER);
            headerInputStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerInputStyle.setWrapText(true);
            applyThinBorders(headerInputStyle, borderSlate);

            XSSFCellStyle sttStyle = workbook.createCellStyle();
            sttStyle.setFont(bodyFont);
            sttStyle.setFillForegroundColor(zebraBg);
            sttStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            sttStyle.setAlignment(HorizontalAlignment.CENTER);
            sttStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(sttStyle, borderSlate);

            XSSFCellStyle inputLeftStyle = workbook.createCellStyle();
            inputLeftStyle.setFont(bodyFont);
            inputLeftStyle.setFillForegroundColor(inputBg);
            inputLeftStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            inputLeftStyle.setAlignment(HorizontalAlignment.LEFT);
            inputLeftStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(inputLeftStyle, borderSlate);
            inputLeftStyle.setLeftBorderColor(teal);
            inputLeftStyle.setRightBorderColor(teal);

            XSSFCellStyle inputCenterBoldStyle = workbook.createCellStyle();
            inputCenterBoldStyle.setFont(bodyBoldFont);
            inputCenterBoldStyle.setFillForegroundColor(inputBg);
            inputCenterBoldStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            inputCenterBoldStyle.setAlignment(HorizontalAlignment.CENTER);
            inputCenterBoldStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(inputCenterBoldStyle, borderSlate);
            inputCenterBoldStyle.setLeftBorderColor(teal);
            inputCenterBoldStyle.setRightBorderColor(teal);

            // Sheet 1: Primary data sheet ("data") — exact 38-column S-Link Course Satisfaction schema
            XSSFSheet sheet = workbook.createSheet("data");
            sheet.setDisplayGridlines(true);
            sheet.createFreezePane(2, 4);

            String[] headers = {
                "Họ tên sinh viên",
                "Mã sinh viên",
                "Giới tính",
                "Dân tộc",
                "Lớp",
                "Khoá",
                "Ngành",
                "Trạng thái sinh viên",
                "Trạng thái",
                "Thời gian trả lời",
                "Tên lớp học phần",
                "Mã GV",
                "Họ tên GV",
                "1.1: Mục tiêu và Chuẩn đầu ra học phần - Mục tiêu học phần được công bố rõ ràng ngay từ đầu học kỳ",
                "1.1: Mục tiêu và Chuẩn đầu ra học phần - Chuẩn đầu ra học phần phù hợp với chuẩn đầu ra chương trình đào tạo",
                "1.1: Mục tiêu và Chuẩn đầu ra học phần - Chuẩn đầu ra học phần thể hiện đầy đủ kiến thức, kỹ năng và thái độ nghề nghiệp",
                "1.1: Mục tiêu và Chuẩn đầu ra học phần - Tôi hiểu rõ các năng lực cần đạt sau khi hoàn thành học phần",
                "1.2: Nội dung và cấu trúc học phần - Nội dung học phần được sắp xếp logic, có tính hệ thống",
                "1.2: Nội dung và cấu trúc học phần - Khối lượng kiến thức phù hợp với số tín chỉ và thời lượng học",
                "1.2: Nội dung và cấu trúc học phần - Nội dung học phần có tính cập nhật, gắn với thực tiễn ngành nghề",
                "1.2: Nội dung và cấu trúc học phần - Sự liên kết giữa lý thuyết và thực hành được thể hiện rõ ràng",
                "1.3: Phương pháp giảng dạy - Phương pháp giảng dạy khuyến khích sự tham gia chủ động của sinh viên",
                "1.3: Phương pháp giảng dạy - Giảng viên sử dụng đa dạng phương pháp dạy – học (thảo luận, bài tập, dự án…)",
                "1.3: Phương pháp giảng dạy - Phương pháp giảng dạy giúp tôi phát triển tư duy phản biện và tự học",
                "1.3: Phương pháp giảng dạy - Giảng viên truyền đạt rõ ràng, dễ hiểu các nội dung trọng tâm",
                "1.4: Phương pháp giảng dạy - Phương pháp đánh giá phù hợp với chuẩn đầu ra học phần",
                "1.4: Phương pháp giảng dạy - Tiêu chí và thang điểm đánh giá được công bố rõ ràng",
                "1.4: Phương pháp giảng dạy - Các hình thức đánh giá phản ánh đúng kết quả học tập của tôi",
                "1.4: Phương pháp giảng dạy - Tôi nhận được phản hồi kịp thời và có giá trị cải thiện việc học",
                "1.5: Điều kiện học tập và hỗ trợ sinh viên - Tài liệu học tập đáp ứng yêu cầu học phần",
                "1.5: Điều kiện học tập và hỗ trợ sinh viên - Hệ thống LMS / nền tảng số hỗ trợ hiệu quả cho việc học",
                "1.5: Điều kiện học tập và hỗ trợ sinh viên - Cơ sở vật chất, phòng học, thiết bị phục vụ học tập phù hợp",
                "1.5: Điều kiện học tập và hỗ trợ sinh viên - Tôi nhận được sự hỗ trợ kịp thời từ giảng viên và nhà trường",
                "1.6: Đánh giá tổng thể - Học phần này giúp tôi đạt được các năng lực cần thiết",
                "1.6: Đánh giá tổng thể - Tôi hài lòng với chất lượng tổ chức và giảng dạy học phần",
                "2.1: Những điểm mạnh nổi bật nhất của học phần:",
                "2.2: Những nội dung/hoạt động cần cải tiến:",
                "2.3: Đề xuất cụ thể để nâng cao chất lượng học phần:"
            };
            int lastColIdx = headers.length - 1; // 37 (Col AL)

            // Row 1: Institution name
            Row r0 = sheet.createRow(0);
            r0.setHeightInPoints(22);
            Cell orgCell = r0.createCell(0);
            orgCell.setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            orgCell.setCellStyle(orgStyle);
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, lastColIdx));

            // Row 2: Form title
            Row r1 = sheet.createRow(1);
            r1.setHeightInPoints(28);
            for (int c = 0; c <= lastColIdx; c++) {
                Cell cell = r1.createCell(c);
                cell.setCellStyle(titleStyle);
            }
            r1.getCell(0).setCellValue("Biểu mẫu nhập liệu KPI T1.07 — MỨC ĐỘ HÀI LÒNG SV VỀ CTĐT");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, lastColIdx));

            // Row 3: Blank spacer
            Row r2 = sheet.createRow(2);
            r2.setHeightInPoints(8);

            // Row 4: Table headers (Cols A-M metadata Navy, Cols N-AI 22 Likert criteria Teal, Cols AJ-AL open text Navy)
            Row headerRow = sheet.createRow(3);
            headerRow.setHeightInPoints(54);
            for (int i = 0; i < headers.length; i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(headers[i]);
                boolean isLikertCol = (i >= 13 && i <= 34);
                cell.setCellStyle(isLikertCol ? headerInputStyle : headerRefStyle);
            }

            // Sample rows (Rows 5..6) matching exact S-Link format
            String[][] sampleData = new String[2][headers.length];
            String[] metaRow1 = {"Nguyễn Văn An", "B25DCCN001", "Nam", "", "D25CQCN01-B", "D25CQ", "Công nghệ thông tin", "Đang học", "Đã thực hiện", "10:06 25/06/2026", "INT1339-20252-01", "KCN100001", "Trần Văn Minh"};
            String[] metaRow2 = {"Trần Thị Bình", "B25DCAT002", "Nữ", "", "D25CQAT01-B", "D25CQ", "An toàn thông tin", "Đang học", "Đã thực hiện", "10:15 25/06/2026", "BAS1107-20252-02", "KCB100002", "Lê Thị Lan"};
            System.arraycopy(metaRow1, 0, sampleData[0], 0, metaRow1.length);
            System.arraycopy(metaRow2, 0, sampleData[1], 0, metaRow2.length);
            for (int c = 13; c <= 34; c++) {
                sampleData[0][c] = "5 = Rất đồng ý";
                sampleData[1][c] = "4 = Đồng ý";
            }
            sampleData[0][35] = "Giảng dạy dễ hiểu, bài tập thực tế";
            sampleData[0][36] = "Không có";
            sampleData[0][37] = "Tăng thêm thời lượng thực hành";
            sampleData[1][35] = "Tài liệu học tập đầy đủ, rõ ràng";
            sampleData[1][36] = "Bổ sung thêm bài tập mẫu";
            sampleData[1][37] = "Cập nhật thêm ví dụ thực tế";

            for (int r = 0; r < sampleData.length; r++) {
                Row row = sheet.createRow(4 + r);
                row.setHeightInPoints(22);
                for (int c = 0; c < headers.length; c++) {
                    Cell cell = row.createCell(c);
                    cell.setCellValue(sampleData[r][c]);
                    if (c >= 13 && c <= 34) {
                        cell.setCellStyle(inputCenterBoldStyle);
                    } else if (c >= 35) {
                        cell.setCellStyle(inputLeftStyle);
                    } else {
                        cell.setCellStyle(sttStyle);
                    }
                }
            }

            // Optional Likert dropdown on N5:AI500 (showErrorBox=false so plain 1..5 is also accepted)
            DataValidationHelper dvHelper = sheet.getDataValidationHelper();
            DataValidationConstraint dvConstraint = dvHelper.createExplicitListConstraint(new String[]{
                "1 = Rất không đồng ý",
                "2 = Không đồng ý",
                "3 = Bình thường",
                "4 = Đồng ý",
                "5 = Rất đồng ý"
            });
            DataValidation dv = dvHelper.createValidation(dvConstraint, new CellRangeAddressList(4, 499, 13, 34));
            dv.setShowErrorBox(false);
            sheet.addValidationData(dv);

            int[] metaWidths = {22, 16, 10, 10, 16, 12, 32, 18, 16, 18, 22, 14, 22};
            for (int i = 0; i < headers.length; i++) {
                int w = i < metaWidths.length ? metaWidths[i] : (i <= 34 ? 26 : 34);
                sheet.setColumnWidth(i, w * 256);
            }

            // Sheet 2: Standardized Huongdan
            XSSFSheet guide = workbook.createSheet("Huongdan");
            guide.setDisplayGridlines(true);
            guide.setColumnWidth(0, 32 * 256);
            guide.setColumnWidth(1, 88 * 256);

            XSSFCellStyle guideTitleStyle = workbook.createCellStyle();
            guideTitleStyle.setFont(guideTitleFont);
            guideTitleStyle.setFillForegroundColor(navy);
            guideTitleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            guideTitleStyle.setAlignment(HorizontalAlignment.LEFT);
            guideTitleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideTitleStyle.setIndention((short) 1);

            XSSFCellStyle guideSectionStyle = workbook.createCellStyle();
            guideSectionStyle.setFont(guideSectionFont);
            guideSectionStyle.setFillForegroundColor(sectionBg);
            guideSectionStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            guideSectionStyle.setAlignment(HorizontalAlignment.LEFT);
            guideSectionStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideSectionStyle.setIndention((short) 1);
            applyThinBorders(guideSectionStyle, borderSlate);

            XSSFCellStyle guideLabelStyle = workbook.createCellStyle();
            guideLabelStyle.setFont(bodyBoldFont);
            guideLabelStyle.setAlignment(HorizontalAlignment.LEFT);
            guideLabelStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideLabelStyle.setWrapText(true);
            guideLabelStyle.setIndention((short) 1);
            applyThinBorders(guideLabelStyle, borderSlate);

            XSSFCellStyle guideBodyStyle = workbook.createCellStyle();
            guideBodyStyle.setFont(bodyFont);
            guideBodyStyle.setAlignment(HorizontalAlignment.LEFT);
            guideBodyStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideBodyStyle.setWrapText(true);
            applyThinBorders(guideBodyStyle, borderSlate);

            XSSFCellStyle guideNoteLabelStyle = workbook.createCellStyle();
            guideNoteLabelStyle.setFont(noteLabelFont);
            guideNoteLabelStyle.setFillForegroundColor(noteBg);
            guideNoteLabelStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            guideNoteLabelStyle.setAlignment(HorizontalAlignment.LEFT);
            guideNoteLabelStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideNoteLabelStyle.setWrapText(true);
            guideNoteLabelStyle.setIndention((short) 1);
            applyThinBorders(guideNoteLabelStyle, borderSlate);

            XSSFCellStyle guideNoteBodyStyle = workbook.createCellStyle();
            guideNoteBodyStyle.setFont(bodyFont);
            guideNoteBodyStyle.setFillForegroundColor(noteBg);
            guideNoteBodyStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            guideNoteBodyStyle.setAlignment(HorizontalAlignment.LEFT);
            guideNoteBodyStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideNoteBodyStyle.setWrapText(true);
            applyThinBorders(guideNoteBodyStyle, borderSlate);

            Row gr0 = guide.createRow(0);
            gr0.setHeightInPoints(22);
            Cell gOrg = gr0.createCell(0);
            gOrg.setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            gOrg.setCellStyle(orgStyle);
            guide.addMergedRegion(new CellRangeAddress(0, 0, 0, 1));

            Row gr1 = guide.createRow(1);
            gr1.setHeightInPoints(28);
            Cell gTitle0 = gr1.createCell(0);
            gTitle0.setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.07 — MỨC ĐỘ HÀI LÒNG SV VỀ CTĐT");
            gTitle0.setCellStyle(guideTitleStyle);
            gr1.createCell(1).setCellStyle(guideTitleStyle);
            guide.addMergedRegion(new CellRangeAddress(1, 1, 0, 1));

            guide.createRow(2).setHeightInPoints(8);

            String[][] guideEntries = {
                {"section", "1. THÔNG TIN CHUNG", ""},
                {"kv", "Tên chỉ số", "T1.07 — Mức độ hài lòng SV về CTĐT (Điểm, thang đo Likert 1–5)"},
                {"kv", "Công thức tính", "Trung bình cộng điểm đánh giá (1–5) trên 22 tiêu chí (nhóm 1.1 – 1.6) của các lượt phản hồi hợp lệ"},
                {"kv", "Đơn vị cung cấp dữ liệu", "Trung tâm KT&ĐBCLGD — Nguồn: Hệ thống khảo sát S-Link / QA"},
                {"kv", "Sheet dữ liệu", "data (giữ nguyên tên sheet và vị trí sheet đầu tiên; cấu trúc 38 cột khớp 100% file xuất S-Link)"},
                {"section", "2. CẤU TRÚC 38 CỘT TẠI SHEET \"data\" (CHUẨN S-LINK)", ""},
                {"kv", "Cột A–M (Thông tin chung)", "Họ tên SV, Mã SV, Giới tính, Dân tộc, Lớp, Khoá, Ngành, Trạng thái SV, Trạng thái, Thời gian trả lời, Tên lớp học phần, Mã GV, Họ tên GV."},
                {"kv", "Cột N–Q (Nhóm 1.1 — 4 tiêu chí)", "Mục tiêu và Chuẩn đầu ra học phần."},
                {"kv", "Cột R–U (Nhóm 1.2 — 4 tiêu chí)", "Nội dung và cấu trúc học phần."},
                {"kv", "Cột V–Y (Nhóm 1.3 — 4 tiêu chí)", "Phương pháp giảng dạy."},
                {"kv", "Cột Z–AC (Nhóm 1.4 — 4 tiêu chí)", "Phương pháp đánh giá & phản hồi học tập."},
                {"kv", "Cột AD–AG (Nhóm 1.5 — 4 tiêu chí)", "Điều kiện học tập và hỗ trợ sinh viên."},
                {"kv", "Cột AH–AI (Nhóm 1.6 — 2 tiêu chí)", "Đánh giá tổng thể."},
                {"kv", "Cột AJ–AL (Câu hỏi mở 2.1–2.3)", "Điểm mạnh nổi bật, nội dung cần cải tiến, đề xuất cụ thể (tùy chọn, không tính vào điểm trung bình)."},
                {"section", "3. QUY ƯỚC THANG ĐIỂM & LƯU Ý TẢI LÊN", ""},
                {"kv", "Thang đo Likert (Cột N–AI)", "Chọn từ danh sách: 1 = Rất không đồng ý | 2 = Không đồng ý | 3 = Bình thường | 4 = Đồng ý | 5 = Rất đồng ý (hoặc nhập trực tiếp số 1–5)."},
                {"note", "Tương thích xuất S-Link", "Hệ thống hỗ trợ tải lên trực tiếp tệp xuất nguyên gốc từ S-Link (tiêu đề ở dòng 1) hoặc tệp nhập theo biểu mẫu này (tiêu đề ở dòng 4). Các dòng \"Chưa thực hiện\" không có điểm sẽ tự động bỏ qua."},
                {"note", "Xóa dữ liệu mẫu", "Thay thế 2 dòng dữ liệu mẫu (dòng 5–6) bằng dữ liệu khảo sát thực tế trước khi tải lên màn hình nhập liệu KPI T1.07."}
            };

            int grIdx = 3;
            for (String[] entry : guideEntries) {
                Row gr = guide.createRow(grIdx);
                if ("section".equals(entry[0])) {
                    gr.setHeightInPoints(24);
                    Cell c0 = gr.createCell(0);
                    c0.setCellValue(entry[1]);
                    c0.setCellStyle(guideSectionStyle);
                    gr.createCell(1).setCellStyle(guideSectionStyle);
                    guide.addMergedRegion(new CellRangeAddress(grIdx, grIdx, 0, 1));
                } else {
                    boolean isNote = "note".equals(entry[0]);
                    Cell c0 = gr.createCell(0);
                    Cell c1 = gr.createCell(1);
                    c0.setCellValue(entry[1]);
                    c1.setCellValue(entry[2]);
                    c0.setCellStyle(isNote ? guideNoteLabelStyle : guideLabelStyle);
                    c1.setCellStyle(isNote ? guideNoteBodyStyle : guideBodyStyle);
                    int lines = Math.max(1, (int) Math.ceil(entry[2].length() / 86.0));
                    gr.setHeightInPoints(Math.max(22, lines * 17 + 6));
                }
                grIdx++;
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("Error generating T107 Excel template: ", e);
            return new byte[0];
        }
    }

    private ParsedWorkbook parseT107ExcelDOM(File tempFile, InputStream fallbackStream) {
        ParsedWorkbook res = new ParsedWorkbook();
        Workbook workbook = null;
        try {
            if (tempFile != null && tempFile.length() > 0) {
                workbook = WorkbookFactory.create(tempFile);
            } else {
                workbook = WorkbookFactory.create(fallbackStream);
            }

            Sheet sheet = selectTargetSheet(workbook);
            if (sheet == null) {
                res.errorCode = 400;
                res.errorMessage = "Không tìm thấy trang tính (worksheet) 'data' trong tệp Excel.";
                return res;
            }
            res.sheetName = sheet.getSheetName();

            RowAccumulator acc = new RowAccumulator(res);
            int firstRowNum = sheet.getFirstRowNum();
            int lastRowNum = sheet.getLastRowNum();

            for (int r = firstRowNum; r <= lastRowNum; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                Map<Integer, String> rowCells = new LinkedHashMap<>();
                Map<Integer, Double> preParsedNumeric = new HashMap<>();
                int lastCellNum = row.getLastCellNum();
                for (int c = 0; c < lastCellNum; c++) {
                    Cell cell = row.getCell(c);
                    if (cell == null) continue;
                    if (cell.getCellType() == CellType.NUMERIC) {
                        double d = cell.getNumericCellValue();
                        if (d >= 1.0 && d <= 5.0) {
                            preParsedNumeric.put(c, d);
                        }
                    }
                    String text = getCellStringValue(cell).trim();
                    if (!text.isEmpty()) {
                        rowCells.put(c, text);
                    }
                }
                acc.acceptRow(r, rowCells, preParsedNumeric);
            }

            if (res.validResponsesCount == 0) {
                res.errorCode = 400;
                res.errorMessage = "Không tìm thấy dữ liệu điểm khảo sát (thang điểm 1–5) hợp lệ trong trang tính '" + res.sheetName + "'.";
                return res;
            }

            res.overallAvg = acc.totalRatingSum / res.validResponsesCount;
            res.success = true;
            return res;
        } catch (Exception e) {
            log.error("Error parsing T1.07 Excel file via DOM fallback: ", e);
            res.errorCode = 500;
            res.errorMessage = "Lỗi đọc tệp Excel: " + e.getMessage();
            return res;
        } finally {
            if (workbook != null) {
                try { workbook.close(); } catch (Exception ignored) {}
            }
        }
    }

    private Sheet selectTargetSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            String name = workbook.getSheetName(i);
            if (name != null && name.trim().equalsIgnoreCase("data")) {
                return workbook.getSheetAt(i);
            }
        }
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            String name = workbook.getSheetName(i);
            if (name != null) {
                String clean = name.trim().toLowerCase(Locale.ROOT);
                if (clean.contains("data") || clean.contains("sinh") || clean.contains("sheet")) {
                    return workbook.getSheetAt(i);
                }
            }
        }
        return workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
    }

    private ParsedWorkbook parseT107ExcelSAX(File tempFile) {
        ParsedWorkbook res = new ParsedWorkbook();
        OPCPackage pkg = null;
        try {
            pkg = OPCPackage.open(tempFile, PackageAccess.READ);
            ReadOnlySharedStringsTable strings = new ReadOnlySharedStringsTable(pkg);
            XSSFReader xssfReader = new XSSFReader(pkg);
            StylesTable styles = xssfReader.getStylesTable();

            InputStream sheetInputStream = null;
            String targetSheetName = "data";

            XSSFReader.SheetIterator iter = (XSSFReader.SheetIterator) xssfReader.getSheetsData();
            while (iter.hasNext()) {
                InputStream stream = iter.next();
                String name = iter.getSheetName();
                if (name != null && name.trim().equalsIgnoreCase("data")) {
                    sheetInputStream = stream;
                    targetSheetName = name;
                    break;
                }
                stream.close();
            }

            if (sheetInputStream == null) {
                iter = (XSSFReader.SheetIterator) xssfReader.getSheetsData();
                while (iter.hasNext()) {
                    InputStream stream = iter.next();
                    String name = iter.getSheetName();
                    if (name != null) {
                        String clean = name.trim().toLowerCase(Locale.ROOT);
                        if (clean.contains("data") || clean.contains("sinh") || clean.contains("sheet")) {
                            sheetInputStream = stream;
                            targetSheetName = name;
                            break;
                        }
                    }
                    stream.close();
                }
            }

            if (sheetInputStream == null) {
                iter = (XSSFReader.SheetIterator) xssfReader.getSheetsData();
                if (iter.hasNext()) {
                    sheetInputStream = iter.next();
                    targetSheetName = iter.getSheetName();
                }
            }

            if (sheetInputStream == null) {
                res.errorMessage = "Không tìm thấy trang tính (worksheet) 'data' trong tệp Excel.";
                return res;
            }

            res.sheetName = targetSheetName;
            RowAccumulator acc = new RowAccumulator(res);

            SAXParserFactory saxFactory = SAXParserFactory.newInstance();
            saxFactory.setNamespaceAware(true);
            XMLReader parser = saxFactory.newSAXParser().getXMLReader();

            ContentHandler handler = new XSSFSheetXMLHandler(
                styles, strings, new T107SheetHandler(acc), false
            );
            parser.setContentHandler(handler);
            parser.parse(new InputSource(sheetInputStream));
            sheetInputStream.close();

            if (res.validResponsesCount > 0) {
                res.overallAvg = acc.totalRatingSum / res.validResponsesCount;
                res.success = true;
            } else {
                res.errorMessage = "Không tìm thấy dữ liệu điểm khảo sát (thang điểm 1–5) hợp lệ trong trang tính '" + targetSheetName + "'.";
            }
        } catch (Exception e) {
            log.warn("SAX streaming parser failed, falling back to DOM: {}", e.getMessage());
            res.success = false;
            res.errorMessage = e.getMessage();
        } finally {
            if (pkg != null) {
                try { pkg.close(); } catch (Exception ignored) {}
            }
        }
        return res;
    }

    private static class T107SheetHandler implements XSSFSheetXMLHandler.SheetContentsHandler {
        private final RowAccumulator acc;
        private final Map<Integer, String> rowCells = new LinkedHashMap<>();
        private int fallbackColIdx = 0;

        T107SheetHandler(RowAccumulator acc) {
            this.acc = acc;
        }

        @Override
        public void startRow(int rowNum) {
            rowCells.clear();
            fallbackColIdx = 0;
        }

        @Override
        public void endRow(int rowNum) {
            acc.acceptRow(rowNum, rowCells, Collections.emptyMap());
        }

        @Override
        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
            int colIdx = fallbackColIdx++;
            if (cellReference != null && !cellReference.isEmpty()) {
                try {
                    colIdx = new CellReference(cellReference).getCol();
                    fallbackColIdx = colIdx + 1;
                } catch (Exception ignored) {}
            }
            if (formattedValue == null) return;
            String val = formattedValue.trim();
            if (!val.isEmpty()) {
                rowCells.put(colIdx, val);
            }
        }
    }

    private static class RowAccumulator {
        final ParsedWorkbook workbook;
        boolean headerChecked = false;
        boolean headerlessMode = false;
        final Map<Integer, ColumnSpec> columnSpecs = new HashMap<>();
        double totalRatingSum = 0.0;

        RowAccumulator(ParsedWorkbook workbook) {
            this.workbook = workbook;
        }

        void acceptRow(int rowNum, Map<Integer, String> rowCells, Map<Integer, Double> preParsedNumeric) {
            if (rowCells.isEmpty()) return;

            if (!headerChecked && !headerlessMode) {
                if (looksLikeHeaderRow(rowCells)) {
                    headerChecked = true;
                    buildSchemaFromHeaders(rowCells);
                    return;
                }
                // Ignore merged title banner rows above the real header row (e.g. Row 1 Org + Row 2 KPI Title)
                if (rowCells.size() == 1 && rowNum <= 4) {
                    return;
                }
                headerChecked = true;
                headerlessMode = true;
            }

            String studentCode = null;
            String studentName = null;
            String programName = null;

            int gridSlotCount = workbook.surveySchema.totalGridSlots;
            double[] gridScores = gridSlotCount > 0 ? new double[gridSlotCount] : null;
            if (gridScores != null) {
                Arrays.fill(gridScores, Double.NaN);
            }

            List<Double> rowRatings = new ArrayList<>();

            for (Map.Entry<Integer, String> entry : rowCells.entrySet()) {
                int colIdx = entry.getKey();
                String cellText = entry.getValue();
                ColumnSpec spec = columnSpecs.get(colIdx);

                if (spec != null) {
                    switch (spec.role) {
                        case STUDENT_CODE:
                            if (studentCode == null) studentCode = cellText;
                            break;
                        case STUDENT_NAME:
                            if (studentName == null) studentName = cellText;
                            break;
                        case PROGRAM:
                            if (programName == null) programName = cellText;
                            break;
                        case METADATA_SKIP:
                        case OPEN_TEXT:
                            break;
                        case RATING:
                            Double score = preParsedNumeric.containsKey(colIdx)
                                ? preParsedNumeric.get(colIdx)
                                : StudentSurveyKpiSupport.parseLikertScore(cellText, null, null);
                            if (score != null && score >= 1.0 && score <= 5.0) {
                                rowRatings.add(score);
                                if (gridScores != null && spec.gridScoreSlot >= 0) {
                                    gridScores[spec.gridScoreSlot] = score;
                                }
                            }
                            break;
                    }
                } else {
                    Double score = preParsedNumeric.containsKey(colIdx)
                        ? preParsedNumeric.get(colIdx)
                        : StudentSurveyKpiSupport.parseLikertScore(cellText, null, null);
                    if (score != null && score >= 1.0 && score <= 5.0) {
                        rowRatings.add(score);
                    } else if (studentCode == null && cellText.matches("(?i)^[A-Z0-9]{5,15}$")) {
                        studentCode = cellText;
                    } else if (studentName == null && cellText.matches("(?i)^[\\p{L}\\s]{4,50}$")
                        && !cellText.equalsIgnoreCase("Sinh viên")
                        && !cellText.equalsIgnoreCase("Mức độ hài lòng")) {
                        studentName = cellText;
                    }
                }
            }

            if (rowRatings.isEmpty()) return;

            double sum = 0.0;
            for (Double d : rowRatings) sum += d;
            double rowAvg = sum / rowRatings.size();
            if (rowAvg < 1.0 || rowAvg > 5.0) return;

            workbook.validResponsesCount++;
            totalRatingSum += rowAvg;

            ParsedRow pr = new ParsedRow();
            pr.studentCode = studentCode != null ? studentCode : "";
            pr.studentName = studentName != null ? studentName : "";
            pr.programName = programName != null ? programName : "";
            pr.roundedAverage = BigDecimal.valueOf(rowAvg).setScale(2, RoundingMode.HALF_UP).doubleValue();
            pr.gridScores = gridScores;
            workbook.rows.add(pr);
        }

        private boolean looksLikeHeaderRow(Map<Integer, String> rowCells) {
            if (rowCells.size() < 2) return false;
            int headerCueCount = 0;
            boolean hasSectionColon = false;
            for (String v : rowCells.values()) {
                if (NUMERIC_SECTION_PATTERN.matcher(v).find()) {
                    hasSectionColon = true;
                    break;
                }
                String lower = v.toLowerCase(Locale.ROOT);
                if (lower.equals("stt") || lower.contains("mã sinh viên") || lower.contains("mã sv") || lower.equals("mssv")
                    || lower.contains("họ và tên") || lower.contains("họ tên")
                    || lower.contains("mức độ hài lòng") || lower.contains("chương trình đào tạo")
                    || lower.contains("ghi chú") || lower.contains("ý kiến") || lower.contains("đề xuất")) {
                    headerCueCount++;
                }
            }
            return hasSectionColon || headerCueCount >= 2;
        }

        private void buildSchemaFromHeaders(Map<Integer, String> headerCells) {
            for (Map.Entry<Integer, String> e : headerCells.entrySet()) {
                ColumnSpec spec = classifyHeaderColumn(e.getKey(), e.getValue());
                if (spec.role == ColumnRole.RATING && spec.rowTitle != null) {
                    GridQuestionSpec qSpec = workbook.surveySchema.getOrCreateQuestion(spec.questionTitle);
                    GridRowSpec rSpec = qSpec.getOrCreateRow(spec.rowTitle, workbook.surveySchema);
                    spec.gridScoreSlot = rSpec.scoreSlot;
                }
                columnSpecs.put(e.getKey(), spec);
            }
        }
    }

    static ColumnSpec classifyHeaderColumn(int colIndex, String rawHeader) {
        String raw = rawHeader != null ? rawHeader.trim() : "";
        String lower = raw.toLowerCase(Locale.ROOT);

        Matcher secMatcher = SECTION_PREFIX_PATTERN.matcher(raw);
        if (secMatcher.matches()) {
            String body = secMatcher.group(1).trim();
            int dashIdx = body.indexOf(" - ");
            if (dashIdx > 0) {
                String qTitle = body.substring(0, dashIdx).trim();
                String rTitle = body.substring(dashIdx + 3).trim();
                return ColumnSpec.rating(colIndex, qTitle, rTitle);
            }
            String bodyLower = body.toLowerCase(Locale.ROOT);
            if (!bodyLower.contains("hài lòng")
                && (bodyLower.contains("đề xuất") || bodyLower.contains("góp ý")
                    || bodyLower.contains("ý kiến") || bodyLower.contains("nhận xét")
                    || bodyLower.contains("điểm mạnh") || bodyLower.contains("cải tiến")
                    || bodyLower.contains("ghi chú"))) {
                return new ColumnSpec(colIndex, ColumnRole.OPEN_TEXT, body, null);
            }
            return ColumnSpec.rating(colIndex, body, null);
        }

        if (lower.contains("mã gv") || lower.contains("họ tên gv") || lower.contains("giảng viên")
            || lower.equals("giới tính") || lower.equals("dân tộc")
            || lower.equals("trạng thái") || lower.contains("trạng thái sinh viên")
            || lower.contains("tên lớp học phần") || lower.equals("lớp")
            || lower.equals("stt") || lower.equals("email") || lower.contains("thời gian") || lower.contains("timestamp")
            || lower.equals("khóa") || lower.equals("khoá") || lower.startsWith("khóa ") || lower.startsWith("khoá ")
            || lower.contains("năm thứ")) {
            return new ColumnSpec(colIndex, ColumnRole.METADATA_SKIP, raw, null);
        }
        if (lower.contains("mã sinh viên") || lower.contains("mã sv") || lower.equals("mssv") || lower.contains("student code")) {
            return new ColumnSpec(colIndex, ColumnRole.STUDENT_CODE, raw, null);
        }
        if (lower.contains("họ và tên") || lower.contains("họ tên") || lower.contains("student name")) {
            return new ColumnSpec(colIndex, ColumnRole.STUDENT_NAME, raw, null);
        }
        if (!lower.contains("hài lòng") && raw.length() <= 60
            && (lower.equals("chương trình đào tạo") || lower.equals("ngành") || lower.equals("ngành đào tạo")
                || lower.equals("khoa"))) {
            return new ColumnSpec(colIndex, ColumnRole.PROGRAM, raw, null);
        }
        if (!lower.contains("hài lòng")
            && (lower.contains("ghi chú") || lower.contains("ý kiến") || lower.contains("đề xuất") || lower.contains("góp ý"))) {
            return new ColumnSpec(colIndex, ColumnRole.OPEN_TEXT, raw, null);
        }

        int dashIdx = raw.indexOf(" - ");
        if (dashIdx > 0 && !lower.startsWith("stt")) {
            return ColumnSpec.rating(colIndex, raw.substring(0, dashIdx).trim(), raw.substring(dashIdx + 3).trim());
        }
        return ColumnSpec.rating(colIndex, raw, null);
    }

    private static String shortDeterministicId(String prefix, String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(prefix.length() + 18);
            hex.append(prefix);
            for (int i = 0; i < 9; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            String fallback = prefix + Integer.toHexString(key.hashCode());
            return fallback.length() > 24 ? fallback.substring(0, 24) : fallback;
        }
    }

    enum ColumnRole {
        STUDENT_CODE, STUDENT_NAME, PROGRAM, METADATA_SKIP, OPEN_TEXT, RATING
    }

    static class ColumnSpec {
        final int colIndex;
        final ColumnRole role;
        final String questionTitle;
        final String rowTitle;
        int gridScoreSlot = -1;

        ColumnSpec(int colIndex, ColumnRole role, String questionTitle, String rowTitle) {
            this.colIndex = colIndex;
            this.role = role;
            this.questionTitle = questionTitle;
            this.rowTitle = rowTitle;
        }

        static ColumnSpec rating(int colIndex, String questionTitle, String rowTitle) {
            return new ColumnSpec(colIndex, ColumnRole.RATING, questionTitle, rowTitle);
        }
    }

    private static class GridRowSpec {
        final String rowId;
        final String rowTitle;
        final int scoreSlot;

        GridRowSpec(String rowId, String rowTitle, int scoreSlot) {
            this.rowId = rowId;
            this.rowTitle = rowTitle;
            this.scoreSlot = scoreSlot;
        }
    }

    private static class GridQuestionSpec {
        final String questionId;
        final String title;
        final Map<String, GridRowSpec> rows = new LinkedHashMap<>();
        final Map<Integer, String> colIdsByScore = new LinkedHashMap<>();

        GridQuestionSpec(String questionId, String title) {
            this.questionId = questionId;
            this.title = title;
            for (int s = 1; s <= 5; s++) {
                colIdsByScore.put(s, shortDeterministicId("T107C_", questionId + "||" + s));
            }
        }

        GridRowSpec getOrCreateRow(String rowTitle, SurveySchema schema) {
            String rowId = shortDeterministicId("T107R_", title + "||" + rowTitle);
            return rows.computeIfAbsent(rowId, k -> new GridRowSpec(rowId, rowTitle, schema.allocateSlot()));
        }
    }

    private static class SurveySchema {
        final Map<String, GridQuestionSpec> gridQuestions = new LinkedHashMap<>();
        int totalGridSlots = 0;

        GridQuestionSpec getOrCreateQuestion(String title) {
            String qId = shortDeterministicId("T107Q_", title);
            return gridQuestions.computeIfAbsent(qId, k -> new GridQuestionSpec(qId, title));
        }

        int allocateSlot() {
            return totalGridSlots++;
        }

        boolean hasGridQuestions() {
            return !gridQuestions.isEmpty();
        }
    }

    private static class ParsedRow {
        String respId;
        String studentCode;
        String studentName;
        String programName;
        double roundedAverage;
        double[] gridScores;
    }

    private static class ParsedWorkbook {
        boolean success = false;
        int errorCode = 0;
        String errorMessage = null;
        String sheetName = "data";
        double overallAvg = 0.0;
        int validResponsesCount = 0;
        final SurveySchema surveySchema = new SurveySchema();
        final List<ParsedRow> rows = new ArrayList<>();
    }

    private static class AnswerInsertItem {
        final String responseId;
        final String questionId;
        final String choicesJson;

        AnswerInsertItem(String responseId, String questionId, String choicesJson) {
            this.responseId = responseId;
            this.questionId = questionId;
            this.choicesJson = choicesJson;
        }
    }

    private static class PeriodContext {
        final Integer periodId;
        final String periodCode;

        PeriodContext(Integer periodId, String periodCode) {
            this.periodId = periodId;
            this.periodCode = periodCode;
        }
    }
}
